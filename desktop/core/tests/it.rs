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

/// Test arayüzü: PIN'leri, doğrulama kodlarını ve bildirimleri kaydeder; kabul ve kod
/// onayı kararları önceden belirlenir.
#[derive(Default)]
struct TestUi {
    pins: Mutex<Vec<(String, String)>>,
    accept: AtomicBool,
    /// Varsayılan: kullanıcı iki ekrandaki kodun aynı olduğunu onaylar.
    confirm: AtomicBool,
    codes: Mutex<Vec<(String, String)>>,
    paired: Mutex<Vec<Peer>>,
    received: Mutex<Vec<(String, Vec<ReceivedFile>)>>,
    unpaired: Mutex<Vec<String>>,
    /// "Kabul ediyor musunuz?" sorusu yanıtsız kalır.
    never_answer: AtomicBool,
    asked: AtomicBool,
}

impl TestUi {
    fn new() -> Self {
        Self {
            confirm: AtomicBool::new(true),
            ..Self::default()
        }
    }
}

impl UiHooks for TestUi {
    fn on_pair_request(&self, peer_name: &str, pin: &str) {
        self.pins
            .lock()
            .unwrap()
            .push((peer_name.to_string(), pin.to_string()));
    }

    fn confirm_pair<'a>(&'a self, peer_name: &'a str, code: &'a str) -> BoxFuture<'a, bool> {
        self.codes
            .lock()
            .unwrap()
            .push((peer_name.to_string(), code.to_string()));
        Box::pin(async move { self.confirm.load(Ordering::Relaxed) })
    }

    fn ask_accept<'a>(&'a self, _peer: &'a str, _files: &'a [FileDesc]) -> BoxFuture<'a, bool> {
        Box::pin(async move {
            self.asked.store(true, Ordering::Relaxed);
            if self.never_answer.load(Ordering::Relaxed) {
                std::future::pending::<()>().await;
            }
            self.accept.load(Ordering::Relaxed)
        })
    }

    fn on_paired(&self, peer: &Peer) {
        self.paired.lock().unwrap().push(peer.clone());
    }

    fn on_unpaired(&self, peer: &Peer) {
        self.unpaired.lock().unwrap().push(peer.id.clone());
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
    settings.update(|s| s.ask_before_accept = ask_before_accept).unwrap();
    let ui = Arc::new(TestUi::new());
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

/// Tam eşleşme: PIN, taahhüt, kod onayı. Dönen: başlatanın gördüğü kod ve eşleşmiş kayıt.
async fn pair_with_code(a: &Node, b: &Node) -> (Peer, String) {
    let initiator = Client::unpinned(localhost(), b.port).unwrap();
    initiator.pair_start(&a.core.identity).await.unwrap();
    let pins = b.ui.pins.lock().unwrap().clone();
    assert_eq!(pins.len(), 1, "karşı taraf bir PIN göstermiş olmalı");
    assert_eq!(pins[0].0, a.core.identity.name);
    let mut pairing = Pairing::generate().unwrap();
    let code = initiator
        .pair(&a.core.identity, &pins[0].1, &mut pairing)
        .await
        .unwrap();
    let peer = initiator
        .confirm_pair(&a.core.identity, pairing)
        .await
        .unwrap();
    assert_eq!(peer.id, b.core.identity.id);
    assert_eq!(peer.fingerprint, b.core.identity.fingerprint);
    assert_eq!(peer.secret.len(), 64);
    (peer, code)
}

async fn pair(a: &Node, b: &Node) -> Peer {
    pair_with_code(a, b).await.0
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

    // Yanlış PIN reddedilir, doğru PIN tek kullanımlıktır ve eşleşme yalnızca kod onayıyla tamamlanır.
    probe.pair_start(&a.core.identity).await.unwrap();
    let pin = b.ui.pins.lock().unwrap().last().unwrap().1.clone();
    let wrong = if pin == "000000" { "111111" } else { "000000" };
    let mut p1 = Pairing::generate().unwrap();
    assert!(probe.pair(&a.core.identity, wrong, &mut p1).await.is_err());
    let mut p2 = Pairing::generate().unwrap();
    let code = probe.pair(&a.core.identity, &pin, &mut p2).await.unwrap();
    assert_eq!(code.len(), 6);
    assert!(
        b.core.peers.get(&a.core.identity.id).is_none(),
        "kod onaylanmadan eşleşme kaydedilmemeli"
    );
    assert!(
        probe.pair(&a.core.identity, &pin, &mut Pairing::generate().unwrap()).await.is_err(),
        "PIN tek kullanımlık"
    );
    let peer_b = probe.confirm_pair(&a.core.identity, p2).await.unwrap();
    let stored = b.core.peers.get(&a.core.identity.id).expect("alan taraf kaydetmeli");
    assert_eq!(stored.secret, peer_b.secret, "iki taraf aynı sırrı türetmeli");
    assert_eq!(stored.secret.len(), 64);
    assert_eq!(stored.fingerprint, a.core.identity.fingerprint);
    // Alan tarafın ekranında başlatanın gördüğü kod görünmeli.
    let codes = b.ui.codes.lock().unwrap().clone();
    assert_eq!(codes.last().unwrap().1, code);
    assert_eq!(codes.last().unwrap().0, a.core.identity.name);

    // Sabitlemeli istemci ile gerçek aktarım.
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
    assert_eq!(entries.len(), 4, "yarım dosya kalmamalı");
    assert!(entries
        .iter()
        .all(|e| !e.path().to_string_lossy().ends_with(PART_EXT)));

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

// ---------- Eşleşme v2, gövde sınırı, boyut denetimi, dayanıklılık ----------

/// Eski istemciler (taahhütsüz) ve geçersiz parmak iziyle eşleşme kurulmaz; güvenli olmayan
/// akışa düşülmez (aşağı-çekme saldırısı).
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn pairing_requires_commit_and_valid_fingerprint() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    let initiator = Client::unpinned(localhost(), b.port).unwrap();

    initiator.pair_start(&a.core.identity).await.unwrap();
    let pin = b.ui.pins.lock().unwrap().last().unwrap().1.clone();
    let legacy = initiator
        .call_json(
            reqwest::Method::POST,
            "/v1/pair",
            Some(&serde_json::json!({
                "id": a.core.identity.id, "name": "A", "platform": "windows",
                "pin": pin, "certFp": a.core.identity.fingerprint,
            })),
        )
        .await
        .unwrap_err();
    assert!(
        format!("{legacy:#}").contains("update"),
        "eski istemci güncellemeye yönlendirilmeli: {legacy:#}"
    );

    initiator.pair_start(&a.core.identity).await.unwrap();
    let pin = b.ui.pins.lock().unwrap().last().unwrap().1.clone();
    let bad_fp = initiator
        .call_json(
            reqwest::Method::POST,
            "/v1/pair",
            Some(&serde_json::json!({
                "id": a.core.identity.id, "name": "A", "platform": "windows",
                "pin": pin, "certFp": "not-a-fingerprint", "commit": "00".repeat(32),
            })),
        )
        .await
        .unwrap_err();
    assert!(
        format!("{bad_fp:#}").contains("400"),
        "geçersiz parmak izi reddedilmeli: {bad_fp:#}"
    );
    assert!(b.core.peers.list().is_empty());
}

/// Kullanıcı kabul eden ekranda "kod aynı" demezse eşleşme yapılmaz; iki tarafta da kayıt kalmaz.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn pairing_fails_when_user_rejects_code() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    b.ui.confirm.store(false, Ordering::Relaxed);
    let initiator = Client::unpinned(localhost(), b.port).unwrap();
    initiator.pair_start(&a.core.identity).await.unwrap();
    let pin = b.ui.pins.lock().unwrap().last().unwrap().1.clone();
    let mut pairing = Pairing::generate().unwrap();
    let code = initiator.pair(&a.core.identity, &pin, &mut pairing).await.unwrap();
    assert!(b.ui.codes.lock().unwrap().is_empty(), "verify gelmeden kod hesaplanmaz");
    let err = initiator
        .confirm_pair(&a.core.identity, pairing)
        .await
        .unwrap_err();
    assert!(
        format!("{err:#}").contains("the other device declined the pairing"),
        "ret yanıtı açıkça bildirilmeli: {err:#}"
    );
    assert_eq!(b.ui.codes.lock().unwrap().last().unwrap().1, code);
    assert!(b.core.peers.list().is_empty());
}

/// Taahhütten farklı bir genel anahtarla doğrulama yapılamaz: ortadaki adam, başlatanın
/// taahhüdünü kendi anahtarıyla tamamlayamaz.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn verify_rejects_key_that_breaks_commitment() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    let initiator = Client::unpinned(localhost(), b.port).unwrap();
    initiator.pair_start(&a.core.identity).await.unwrap();
    let pin = b.ui.pins.lock().unwrap().last().unwrap().1.clone();
    let mut pairing = Pairing::generate().unwrap();
    initiator.pair(&a.core.identity, &pin, &mut pairing).await.unwrap();
    // Saldırganın anahtarı: taahhüdü başlatanınkidir ama anahtar kendi.
    let attacker = Ephemeral::generate().unwrap();
    let err = initiator
        .call_json(
            reqwest::Method::POST,
            "/v1/pair/verify",
            Some(&serde_json::json!({
                "id": a.core.identity.id,
                "commit": pairing.commit(),
                "publicKey": hex::encode(attacker.public_key()),
                "nonce": hex::encode(attacker.nonce()),
            })),
        )
        .await
        .unwrap_err();
    assert!(
        format!("{err:#}").contains("400"),
        "taahhüt uyuşmazlığı reddedilmeli: {err:#}"
    );
    assert!(b.core.peers.list().is_empty());
    assert!(b.ui.codes.lock().unwrap().is_empty(), "kod gösterilmeden reddedilmeli");
}

/// Bir IP 10 dakikada en fazla `MAX_PAIR_STARTS_PER_IP` eşleşme başlatabilir; eşleşmeler tamamlansa bile sayılır.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn pair_start_is_rate_limited_per_ip() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    for _ in 0..MAX_PAIR_STARTS_PER_IP {
        let initiator = Client::unpinned(localhost(), b.port).unwrap();
        initiator.pair_start(&a.core.identity).await.unwrap();
        let pin = b.ui.pins.lock().unwrap().last().unwrap().1.clone();
        let mut pairing = Pairing::generate().unwrap();
        initiator.pair(&a.core.identity, &pin, &mut pairing).await.unwrap();
        initiator.confirm_pair(&a.core.identity, pairing).await.unwrap();
    }
    let again = Client::unpinned(localhost(), b.port).unwrap();
    let err = again.pair_start(&a.core.identity).await.unwrap_err();
    assert!(
        format!("{err:#}").contains("too many pairing attempts"),
        "sınır aşılınca başlatma reddedilmeli: {err:#}"
    );
}

/// Kimlik doğrulamasız uç noktaya büyük gövde belleğe alınmadan reddedilir (413). Gövde sınırın
/// hemen üstünde tutulur: sunucu gövdenin tamamı okunmadan yanıtı yazar, istemci 413'ü görür.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn unauthenticated_json_body_is_limited() {
    let a = start_node("a", false).await;
    let big = serde_json::json!({
        "id": "x", "name": "n".repeat(MAX_JSON_BODY_BYTES + 64 * 1024), "platform": "windows"
    });
    let err = Client::unpinned(localhost(), a.port)
        .unwrap()
        .call_json(reqwest::Method::POST, "/v1/pair/start", Some(&big))
        .await
        .unwrap_err();
    assert!(
        format!("{err:#}").contains("413"),
        "gövde sınırı 413 ile reddetmeli: {err:#}"
    );
    assert!(a.ui.pins.lock().unwrap().is_empty());
}

/// Eşleşmiş cihaz bile prepare'da bildirilenden büyük gövde gönderemez.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn put_rejects_content_length_mismatch() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    let peer = pair(&a, &b).await;
    let client = Client::pinned(&peer, localhost(), b.port).unwrap();
    let prep = client
        .call_json(
            reqwest::Method::POST,
            "/v1/transfer/prepare",
            Some(&serde_json::json!({ "files": [{
                "id": "f0", "name": "az.txt", "size": 10, "mime": "text/plain" }] })),
        )
        .await
        .unwrap();
    let tid = prep["transferId"].as_str().unwrap().to_string();
    let err = client
        .put_raw(&format!("/v1/transfer/{tid}/files/f0"), b"01234567890".to_vec())
        .await
        .unwrap_err();
    assert!(
        format!("{err:#}").contains("400"),
        "boyut uyuşmazlığı reddedilmeli: {err:#}"
    );
    assert!(
        tokio::fs::read_dir(&b.downloads).await.unwrap().next_entry().await.unwrap().is_none(),
        "reddedilen gövdeden dosya kalmamalı"
    );
}

/// Aşırı uzun dosya adı reddedilir; diskte yer yoksa aktarım başlamadan 507 döner.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn prepare_rejects_bad_file_desc_and_checks_free_space() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    let peer = pair(&a, &b).await;
    let client = Client::pinned(&peer, localhost(), b.port).unwrap();
    let bad = client
        .call_json(
            reqwest::Method::POST,
            "/v1/transfer/prepare",
            Some(&serde_json::json!({ "files": [{
                "id": "f0", "name": "x".repeat(MAX_FILE_NAME_CHARS + 1), "size": 1, "mime": "x" }] })),
        )
        .await
        .unwrap_err();
    assert!(format!("{bad:#}").contains("400"), "uzun ad reddedilmeli: {bad:#}");
    #[cfg(windows)]
    {
        let huge = client
            .call_json(
                reqwest::Method::POST,
                "/v1/transfer/prepare",
                Some(&serde_json::json!({ "files": [{
                    "id": "f0", "name": "dev.bin", "size": u64::MAX, "mime": "x" }] })),
            )
            .await
            .unwrap_err();
        assert!(
            format!("{huge:#}").contains("not enough free space"),
            "yer yoksa açık bir hata verilmeli: {huge:#}"
        );
    }
}

/// Ağ hatasında (kullanıcı iptali değil) tamamlanan dosyalar karşı tarafta kalır ve bildirilir.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn network_error_keeps_completed_files() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    let peer = pair(&a, &b).await;
    let client = Client::pinned(&peer, localhost(), b.port).unwrap();
    let src = a._tmp.path().join("src");
    std::fs::create_dir_all(&src).unwrap();
    let first = src.join("a.txt");
    let second = src.join("b.txt");
    std::fs::write(&first, "birinci").unwrap();
    std::fs::write(&second, "ikinci").unwrap();
    let files = vec![OutgoingFile::new(&first), OutgoingFile::new(&second)];
    // İlk dosya okunurken ikincisi kaybolur: ikinci PUT okuma hatası verir, aktarım "done" ile kapanır.
    let err = client
        .send_files(&files, move |p| {
            if p.file_index == 0 && p.file_sent > 0 {
                let _ = std::fs::remove_file(&second);
            }
        })
        .await
        .unwrap_err();
    assert!(
        format!("{err:#}").contains("b.txt"),
        "ikinci dosyanın hatası adıyla bildirilmeli: {err:#}"
    );
    let received = b.ui.received.lock().unwrap().clone();
    assert_eq!(received.len(), 1, "tamamlanan dosya alıcıya bildirilmeli");
    assert_eq!(received[0].1.len(), 1);
    assert_eq!(received[0].1[0].name, "a.txt");
    assert!(b.downloads.join("a.txt").exists());
    assert!(b.core.transfers.lock().unwrap().is_empty(), "aktarım karşı tarafta kapanmalı");
}

/// Bozuk `peers.json` uygulamanın açılmasını engellemez: dosya kenara alınır, liste boş başlar.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn corrupt_peers_file_is_quarantined() {
    let tmp = tempfile::tempdir().unwrap();
    std::fs::write(tmp.path().join("peers.json"), "{ not json").unwrap();
    let store = PeerStore::load(tmp.path()).unwrap();
    assert!(store.list().is_empty());
    let quarantined: Vec<_> = std::fs::read_dir(tmp.path())
        .unwrap()
        .map(|e| e.unwrap().file_name().to_string_lossy().to_string())
        .filter(|n| n.contains(".corrupt-"))
        .collect();
    assert_eq!(quarantined.len(), 1, "bozuk dosya kenara alınmalı: {quarantined:?}");
}

/// Temizlik yalnız uygulamanın kendi uzantısına dokunur; tarayıcıların `.part` dosyaları kalır.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn cleanup_only_touches_own_part_files() {
    let a = start_node("a", false).await;
    let dir = a.core.download_dir();
    std::fs::create_dir_all(&dir).unwrap();
    let own = dir.join(format!("eski.{PART_EXT}"));
    let browser = dir.join("film.part");
    std::fs::write(&own, b"yarim").unwrap();
    std::fs::write(&browser, b"tarayici").unwrap();
    let two_hours_ago = std::time::SystemTime::now() - Duration::from_secs(2 * 3600);
    for p in [&own, &browser] {
        let f = std::fs::File::options().write(true).open(p).unwrap();
        f.set_modified(two_hours_ago).unwrap();
    }
    a.core.cleanup_part_files().await;
    assert!(!own.exists(), "uygulamanın eski yarım dosyası silinmeli");
    assert!(browser.exists(), "başka programın .part dosyasına dokunulmamalı");
}

// ---------- Tek taraflı eşleşme: "eşleşmiş görünüyor ama göndermiyor" ----------

/// Bir taraf eşleşmeyi kaldırınca diğerinin kaydı da silinir.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn unpairing_removes_the_record_on_both_sides() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    let peer_b = pair(&a, &b).await;
    let client = Client::pinned(&peer_b, localhost(), b.port).unwrap();
    client.unpair().await.unwrap();
    assert!(b.core.peers.list().is_empty());
    assert_eq!(*b.ui.unpaired.lock().unwrap(), vec![a.core.identity.id.clone()]);
    // Sır artık geçersiz: aynı istek yeniden eşleşmeyi gerektirir.
    let err = client.unpair().await.unwrap_err();
    assert_eq!(pairing_lost(&err), Some(PairingLost::Forgotten));
}

/// Karşı taraf kaydı silmişse bu taraf bunu gönderimden önce fark eder; yeniden eşleşince düzelir.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn one_sided_pairing_is_detected_and_repaired() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    let me = a.core.identity.id.clone();
    let peer_b = pair(&a, &b).await;
    a.core.save_peer(peer_b.clone()).unwrap();
    a.core.peers.rename(&peer_b.id, "Salon").unwrap();
    let at = [(localhost(), b.port)];
    assert_eq!(locate_paired(&peer_b, &me, &at).await, Located::Ready(at[0]));

    b.core.remove_peer(&me).unwrap();
    assert_eq!(
        locate_paired(&peer_b, &me, &at).await,
        Located::PairingLost(PairingLost::Forgotten)
    );
    let src = a._tmp.path().join("src");
    let files: Vec<OutgoingFile> = write_files(&src).await.iter().map(|p| OutgoingFile::new(p)).collect();
    let err = Client::pinned(&peer_b, localhost(), b.port)
        .unwrap()
        .send_files(&files, |_| {})
        .await
        .unwrap_err();
    assert_eq!(pairing_lost(&err), Some(PairingLost::Forgotten));
    a.core.set_needs_pairing(&peer_b.id, true);
    assert!(a.core.needs_pairing(&peer_b.id));

    b.ui.pins.lock().unwrap().clear();
    let again = pair(&a, &b).await;
    a.core.save_peer(again.clone()).unwrap();
    assert!(!a.core.needs_pairing(&again.id));
    assert_eq!(a.core.peers.get(&again.id).unwrap().display_name(), "Salon", "takma ad korunmalı");
    assert_eq!(locate_paired(&again, &me, &at).await, Located::Ready(at[0]));
}

/// Kimliği aynı kalıp sertifikası değişen cihaz "yeniden eşleş" ister; aynı adresteki başka bir
/// cihaz ise yalnızca "bulunamadı" sayılır.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn changed_certificate_is_told_apart_from_another_device() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    let me = a.core.identity.id.clone();
    let mut peer_b = pair(&a, &b).await;
    peer_b.fingerprint = "00".repeat(32);
    let at = [(localhost(), b.port)];
    assert_eq!(
        locate_paired(&peer_b, &me, &at).await,
        Located::PairingLost(PairingLost::CertificateChanged)
    );
    peer_b.id = "baska-cihaz".into();
    assert_eq!(locate_paired(&peer_b, &me, &at).await, Located::NotFound);
    assert_eq!(locate(&b.core.identity.id, &me, &at).await, Some(at[0]));
}

/// Hatalı PIN anlaşılır bir hata verir (ham HTTP kodu değil).
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn wrong_pin_has_a_readable_error() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    let initiator = Client::unpinned(localhost(), b.port).unwrap();
    initiator.pair_start(&a.core.identity).await.unwrap();
    let pin = b.ui.pins.lock().unwrap().last().unwrap().1.clone();
    let wrong = if pin == "000000" { "111111" } else { "000000" };
    let err = initiator
        .pair(&a.core.identity, wrong, &mut Pairing::generate().unwrap())
        .await
        .unwrap_err();
    assert_eq!(format!("{err:#}"), "wrong or expired pairing code");
}

/// Kullanıcı, karşı taraf soruyu yanıtlamadan da gönderimi iptal edebilir.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn cancel_works_while_the_other_side_is_being_asked() {
    let a = start_node("a", false).await;
    let b = start_node("b", true).await;
    let peer_b = pair(&a, &b).await;
    b.ui.never_answer.store(true, Ordering::Relaxed);
    let client = Client::pinned(&peer_b, localhost(), b.port).unwrap();
    let src = a._tmp.path().join("src");
    let files: Vec<OutgoingFile> = write_files(&src).await.iter().map(|p| OutgoingFile::new(p)).collect();
    let cancel = CancelFlag::default();
    let flag = cancel.clone();
    let ui = b.ui.clone();
    tokio::spawn(async move {
        while !ui.asked.load(Ordering::Relaxed) {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        flag.cancel();
    });
    let result = tokio::time::timeout(
        Duration::from_secs(10),
        client.send_files_cancellable(&files, cancel, |_| {}),
    )
    .await
    .expect("iptal yanıtı beklememeli");
    assert!(result.unwrap_err().downcast_ref::<Cancelled>().is_some());
}

/// Eşleşmiş bir cihaz başka bir cihazın aktarımına dokunamaz.
#[tokio::test(flavor = "multi_thread", worker_threads = 4)]
async fn transfers_belong_to_the_device_that_started_them() {
    let a = start_node("a", false).await;
    let b = start_node("b", false).await;
    let c = start_node("c", false).await;
    let from_a = Client::pinned(&pair(&a, &b).await, localhost(), b.port).unwrap();
    b.ui.pins.lock().unwrap().clear();
    let from_c = Client::pinned(&pair(&c, &b).await, localhost(), b.port).unwrap();
    let prep = from_a
        .call_json(
            reqwest::Method::POST,
            "/v1/transfer/prepare",
            Some(&serde_json::json!({ "files": [{
                "id": "f0", "name": "a.txt", "size": 3, "mime": "text/plain" }] })),
        )
        .await
        .unwrap();
    let tid = prep["transferId"].as_str().unwrap().to_string();
    let file = format!("/v1/transfer/{tid}/files/f0");
    assert!(from_c.put_raw(&file, b"abc".to_vec()).await.is_err());
    assert!(from_c.cancel(&tid).await.is_err());
    from_a.put_raw(&file, b"abc".to_vec()).await.unwrap();
    from_a
        .call_json(reqwest::Method::POST, &format!("/v1/transfer/{tid}/done"), None)
        .await
        .unwrap();
    assert_eq!(b.ui.received.lock().unwrap().len(), 1);
}
