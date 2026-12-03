//! İki düğümü aynı süreçte ayağa kaldırıp eşleşme, aktarım ve keşfi gerçekten çalıştırır.

use ekosistem_core::client::OutgoingFile;
use ekosistem_core::protocol::UdpHello;
use ekosistem_core::transfer::{receive_file, ReceivedFile};
use ekosistem_core::*;
use futures_util::future::BoxFuture;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

/// Test arayüzü: PIN'leri ve bildirimleri kaydeder; kabul kararını önceden belirler.
#[derive(Default)]
struct TestUi {
    pins: Mutex<Vec<(String, String)>>,
    accept: AtomicBool,
    received: Mutex<Vec<(String, Vec<ReceivedFile>)>>,
}

impl UiHooks for TestUi {
    fn on_pair_request(&self, peer_name: &str, pin: &str) {
        self.pins
            .lock()
            .unwrap()
            .push((peer_name.to_string(), pin.to_string()));
    }

    fn ask_accept<'a>(&'a self, _peer: &'a str, _files: &'a [FileDesc]) -> BoxFuture<'a, bool> {
        Box::pin(async move { self.accept.load(Ordering::Relaxed) })
    }

    fn on_received(&self, peer_name: &str, files: &[ReceivedFile]) {
        self.received
            .lock()
            .unwrap()
            .push((peer_name.to_string(), files.to_vec()));
    }
}

struct Node {
    core: Arc<Core>,
    port: u16,
    downloads: PathBuf,
    ui: Arc<TestUi>,
    _shutdown: tokio::sync::oneshot::Sender<()>,
    _tmp: tempfile::TempDir,
}

async fn start_node(tag: &str, ask_before_accept: bool) -> Node {
    let tmp = tempfile::tempdir().unwrap();
    let data = tmp.path().join(tag);
    let downloads = tmp.path().join(format!("{tag}-downloads"));
    std::fs::create_dir_all(&data).unwrap();
    let identity = Identity::load_or_create(&data, &format!("Node-{tag}")).unwrap();
    let peers = PeerStore::load(&data).unwrap();
    let settings = Settings::load(&data, &downloads).unwrap();
    if ask_before_accept {
        settings.update(|s| s.ask_before_accept = true).unwrap();
    }
    let ui = Arc::new(TestUi::default());
    let core = Arc::new(Core::new(identity, peers, settings, ui.clone()));
    let (listener, port) = bind_listener(0, false).await.unwrap();
    let (tx, rx) = tokio::sync::oneshot::channel::<()>();
    let core_clone = core.clone();
    tokio::spawn(async move {
        let _ = serve(core_clone, listener, async {
            let _ = rx.await;
        })
        .await;
    });
    Node {
        core,
        port,
        downloads,
        ui,
        _shutdown: tx,
        _tmp: tmp,
    }
}

fn localhost() -> IpAddr {
    IpAddr::V4(Ipv4Addr::LOCALHOST)
}

async fn write_files(dir: &Path) -> Vec<PathBuf> {
    std::fs::create_dir_all(dir).unwrap();
    let small = dir.join("notlar.txt");
    std::fs::write(&small, "merhaba dünya\n").unwrap();
    let big = dir.join("buyuk.bin");
    let mut data = Vec::with_capacity(3 * 1024 * 1024 + 17);
    for i in 0..3 * 1024 * 1024 + 17u32 {
        data.push((i.wrapping_mul(2654435761) >> 13) as u8);
    }
    std::fs::write(&big, &data).unwrap();
    let empty = dir.join("bos.txt");
    std::fs::write(&empty, b"").unwrap();
    let weird = dir.join("ad: ile?.jpg");
    std::fs::write(&weird, b"\xff\xd8\xff\xe0jpeg").unwrap();
    vec![small, big, empty, weird]
}

async fn pair(a: &Node, b: &Node) -> Peer {
    let initiator = Client::unpinned(localhost(), b.port).unwrap();
    initiator.pair_start(&a.core.identity).await.unwrap();
    let pins = b.ui.pins.lock().unwrap().clone();
    assert_eq!(pins.len(), 1, "karşı taraf bir PIN göstermiş olmalı");
    assert_eq!(pins[0].0, a.core.identity.name);
    let resp = initiator.pair(&a.core.identity, &pins[0].1).await.unwrap();
    assert_eq!(resp.id, b.core.identity.id);
    assert_eq!(resp.cert_fp, b.core.identity.fingerprint);
    resp.to_peer()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn pair_and_transfer_roundtrip() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;

    // Eşleşme öncesi: info açık, korunan uç noktalar kapalı.
    let probe = Client::unpinned(localhost(), b.port).unwrap();
    let info = probe.info(&a.core.identity.id).await.unwrap();
    assert!(!info.paired);
    assert_eq!(info.id, b.core.identity.id);
    assert_eq!(info.version, PROTOCOL_VERSION);
    assert!(probe.health().await.is_err(), "Bearer olmadan reddedilmeli");
    let bad = probe
        .send_files(&[OutgoingFile::new(Path::new("yok.txt"))], |_| {})
        .await;
    assert!(bad.is_err());

    // Yanlış PIN reddedilir, doğru PIN eşleşir ve tek kullanımlıktır.
    probe.pair_start(&a.core.identity).await.unwrap();
    let pin = b.ui.pins.lock().unwrap().last().unwrap().1.clone();
    let wrong = if pin == "000000" { "111111" } else { "000000" };
    assert!(probe.pair(&a.core.identity, wrong).await.is_err());
    let resp = probe.pair(&a.core.identity, &pin).await.unwrap();
    assert!(probe.pair(&a.core.identity, &pin).await.is_err(), "PIN tek kullanımlık");
    assert!(b.core.peers.get(&a.core.identity.id).is_some(), "alan taraf kaydetmeli");
    assert_eq!(resp.secret.len(), 64);

    // Sabitlemeli istemci ile gerçek aktarım.
    let peer_b = resp.to_peer();
    let client = Client::pinned(&peer_b, localhost(), b.port).unwrap();
    assert!(client.info(&a.core.identity.id).await.unwrap().paired);
    client.health().await.unwrap();

    let src = a._tmp.path().join("src");
    let paths = write_files(&src).await;
    let files: Vec<OutgoingFile> = paths.iter().map(|p| OutgoingFile::new(p)).collect();
    let events = Arc::new(std::sync::atomic::AtomicUsize::new(0));
    let events_cb = events.clone();
    let summary = client
        .send_files(&files, move |p| {
            events_cb.fetch_add(1, Ordering::Relaxed);
            assert!(p.file_sent <= p.file_size);
            assert!(p.total_sent <= p.total_size);
        })
        .await
        .unwrap();
    assert_eq!(summary.files.len(), 4);
    assert_eq!(
        summary.total_bytes,
        paths.iter().map(|p| std::fs::metadata(p).unwrap().len()).sum::<u64>()
    );
    assert!(events.load(Ordering::Relaxed) > 0, "ilerleme bildirilmeli");

    // Dosyalar bayt bayt aynı inmiş olmalı; geçersiz adlı dosya temizlenmiş olmalı.
    for p in &paths {
        let expected_name = match p.file_name().unwrap().to_str().unwrap() {
            "ad: ile?.jpg" => "ad_ ile_.jpg",
            other => other,
        };
        let got = tokio::fs::read(b.downloads.join(expected_name))
            .await
            .unwrap_or_else(|e| panic!("{expected_name} inmedi: {e}"));
        assert_eq!(got, tokio::fs::read(p).await.unwrap(), "{expected_name}");
    }
    let mut entries = Vec::new();
    let mut rd = tokio::fs::read_dir(&b.downloads).await.unwrap();
    while let Some(e) = rd.next_entry().await.unwrap() {
        entries.push(e);
    }
    assert_eq!(entries.len(), 4, ".part dosyası kalmamalı");
    assert!(entries
        .iter()
        .all(|e| !e.path().to_string_lossy().ends_with(".part")));

    // Alan taraf bildirimi tam dosya listesiyle gelir.
    let received = b.ui.received.lock().unwrap().clone();
    assert_eq!(received.len(), 1);
    assert_eq!(received[0].0, a.core.identity.name);
    assert_eq!(received[0].1.len(), 4);
    assert!(received[0].1.iter().all(|f| f.sha256.len() == 64));

    // Aynı dosyalar tekrar gönderilirse yeniden adlandırılır (üzerine yazmaz).
    client.send_files(&files, |_| {}).await.unwrap();
    assert!(b.downloads.join("notlar (2).txt").exists());
    assert!(b.downloads.join("notlar.txt").exists());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn transfer_is_declined_when_user_rejects() {
    let a = start_node("a", false).await;
    let b = start_node("b", true).await;
    let peer_b = pair(&a, &b).await;
    let client = Client::pinned(&peer_b, localhost(), b.port).unwrap();

    b.ui.accept.store(false, Ordering::Relaxed);
    let src = a._tmp.path().join("src");
    let paths = write_files(&src).await;
    let files: Vec<OutgoingFile> = paths.iter().map(|p| OutgoingFile::new(p)).collect();
    let err = client.send_files(&files, |_| {}).await.unwrap_err();
    assert!(err.downcast_ref::<Declined>().is_some(), "red yanıtı geldi: {err}");
    assert!(!b.downloads.exists() || tokio::fs::read_dir(&b.downloads).await.unwrap().next_entry().await.unwrap().is_none());

    // Kullanıcı kabul ederse aynı aktarım geçer.
    b.ui.accept.store(true, Ordering::Relaxed);
    let summary = client.send_files(&files, |_| {}).await.unwrap();
    assert_eq!(summary.files.len(), 4);
}

/// Kullanıcı gönderimi iptal ederse akış kesilir; karşı taraftan da aktarım silinir.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn cancelled_transfer_leaves_no_file() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    let peer_b = pair(&a, &b).await;
    let client = Client::pinned(&peer_b, localhost(), b.port).unwrap();

    let src = a._tmp.path().join("src");
    let paths = write_files(&src).await;
    let files: Vec<OutgoingFile> = paths.iter().map(|p| OutgoingFile::new(p)).collect();
    let cancel = CancelFlag::default();
    let flag = cancel.clone();
    let err = client
        .send_files_cancellable(&files, cancel, move |p| {
            // İlk dosya okunur okunmaz iptal edilir; sonraki dosyaya geçilmez.
            if p.file_index == 0 && p.file_sent > 0 {
                flag.cancel();
            }
        })
        .await
        .unwrap_err();
    assert!(err.downcast_ref::<Cancelled>().is_some(), "iptal hatası gelmeli: {err:#}");
    assert!(b.ui.received.lock().unwrap().is_empty(), "tamamlanma bildirimi gelmemeli");
    assert!(
        b.core.transfers.lock().unwrap().is_empty(),
        "aktarım karşı tarafta kapanmalı"
    );
    let mut left = Vec::new();
    if let Ok(mut rd) = tokio::fs::read_dir(&b.downloads).await {
        while let Some(e) = rd.next_entry().await.unwrap() {
            left.push(e.file_name().to_string_lossy().to_string());
        }
    }
    assert!(left.is_empty(), "iptal edilen dosyalar karşı tarafta kalmamalı: {left:?}");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn wrong_certificate_fingerprint_is_rejected() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    let mut peer_b = pair(&a, &b).await;
    peer_b.fingerprint = "00".repeat(32);
    let client = Client::pinned(&peer_b, localhost(), b.port).unwrap();
    assert!(client.health().await.is_err(), "başka sertififikaya bağlanmamalı");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn size_mismatch_leaves_no_file() {
    let dir = tempfile::tempdir().unwrap();
    let desc = FileDesc {
        id: "f0".into(),
        name: "az.txt".into(),
        size: 10,
        mime: "text/plain".into(),
    };
    let chunks = vec![
        Ok(bytes::Bytes::from_static(b"bes")),
        Ok(bytes::Bytes::from_static(b"bes")),
    ];
    let stream = futures_util::stream::iter(chunks);
    let err = receive_file(stream, dir.path(), &desc, None).await;
    assert!(err.is_err());
    assert_eq!(std::fs::read_dir(dir.path()).unwrap().count(), 0);

    // Doğru boyutta dosya yazılır ve özeti doğrudur.
    let desc_ok = FileDesc {
        size: 6,
        ..desc
    };
    let stream = futures_util::stream::iter(vec![Ok(bytes::Bytes::from_static(b"besbes"))]);
    let got = receive_file(stream, dir.path(), &desc_ok, None).await.unwrap();
    assert_eq!(got.sha256, ekosistem_core::util::sha256_hex(b"besbes"));
    assert_eq!(got.path, dir.path().join("az.txt"));
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn peers_persist_and_can_be_removed() {
    let tmp = tempfile::tempdir().unwrap();
    let store = PeerStore::load(tmp.path()).unwrap();
    store
        .add(Peer {
            id: "p1".into(),
            name: "Telefon".into(),
            platform: "android".into(),
            fingerprint: "ab".into(),
            secret: "s".into(),
            paired_at: 1,
            alias: None,
        })
        .unwrap();
    assert_eq!(store.by_secret("s").unwrap().id, "p1");
    let again = PeerStore::load(tmp.path()).unwrap();
    assert_eq!(again.list().len(), 1);
    again.remove("p1").unwrap();
    assert!(PeerStore::load(tmp.path()).unwrap().list().is_empty());
}

#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn discovery_finds_other_node_over_udp_and_mdns() {
    let tmp_a = tempfile::tempdir().unwrap();
    let tmp_b = tempfile::tempdir().unwrap();
    let id_a = Identity::load_or_create(tmp_a.path(), "A").unwrap();
    let id_b = Identity::load_or_create(tmp_b.path(), "B").unwrap();
    let (disc_a, mut rx_a) = Discovery::start(&id_a, &id_a.name, 43110, 43111).unwrap();
    let (disc_b, mut rx_b) = Discovery::start(&id_b, &id_b.name, 43111, 43111).unwrap();
    disc_a.set_announce(true);
    disc_b.set_announce(true);

    let deadline = tokio::time::Instant::now() + Duration::from_secs(15);
    let (mut saw_a, mut saw_b) = (false, false);
    while !(saw_a && saw_b) && tokio::time::Instant::now() < deadline {
        tokio::select! {
            ev = rx_a.recv() => {
                // Ağdaki başka Ekosistem cihazları yok sayılır; burada yalnız B aranır.
                if let Some(DiscoveryEvent::Found(d)) = ev {
                    if d.id == id_b.id {
                        assert_eq!(d.port, 43111);
                        saw_a = true;
                    }
                }
            }
            ev = rx_b.recv() => {
                if let Some(DiscoveryEvent::Found(d)) = ev {
                    if d.id == id_a.id {
                        assert_eq!(d.port, 43110);
                        saw_b = true;
                    }
                }
            }
            _ = tokio::time::sleep(Duration::from_millis(100)) => {}
        }
    }
    assert!(saw_a, "A, B'yi keşfetmeli");
    assert!(saw_b, "B, A'yı keşfetmeli");
}

/// Regresyon: UDP okuması tokio'nun olay döngüsündeyken, yoğun yayın trafiği altında
/// Windows'ta kilitleniyordu. Okuma artık engellenen ayrı bir iş parçacığında; bu deneme
/// trafiğin ortasında art arda açılıp kapanmayı ve her turda keşif yapmayı doğrular.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn discovery_restarts_repeatedly_under_broadcast_traffic() {
    // Diğer keşif testinin yuvalarına (43111) ulaşmayan bir kapı kullanılır.
    const PORT: u16 = 43991;
    let tmp = tempfile::tempdir().unwrap();
    let id = Identity::load_or_create(tmp.path(), "Yük").unwrap();
    let noise = std::net::UdpSocket::bind("0.0.0.0:0").unwrap();
    noise.set_broadcast(true).unwrap();
    let hello = serde_json::to_vec(&UdpHello::new(
        "00000000-0000-0000-0000-000000000000",
        "Gürültü",
        "android",
        43110,
        false,
    ))
    .unwrap();
    let target = SocketAddr::from((Ipv4Addr::BROADCAST, PORT));
    let jam = tokio::spawn(async move {
        for _ in 0..600 {
            let _ = noise.send_to(&hello, target);
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    });

    let mut rounds_with_event = 0;
    for _ in 0..12 {
        let (disc, mut rx) = Discovery::start(&id, &id.name, 43110, PORT).unwrap();
        disc.set_announce(true);
        let deadline = tokio::time::Instant::now() + Duration::from_secs(3);
        while tokio::time::Instant::now() < deadline {
            tokio::select! {
                ev = rx.recv() => {
                    if ev.is_some() {
                        rounds_with_event += 1;
                        break;
                    }
                }
                _ = tokio::time::sleep(Duration::from_millis(50)) => {}
            }
        }
        drop(disc);
    }
    jam.await.unwrap();
    assert!(
        rounds_with_event >= 10,
        "türlerin çoğunda keşif çalışmalı: {rounds_with_event}/12"
    );
}
