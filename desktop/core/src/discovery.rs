//! Cihaz keşfi: mDNS/DNS-SD (birincil) ve UDP yayın duyurusu (yedek).

use crate::protocol::{UdpHello, MDNS_SERVICE, PROTOCOL_VERSION};
use crate::Identity;
use if_addrs::{get_if_addrs, IfAddr};
use mdns_sd::{ServiceDaemon, ServiceEvent, ServiceInfo};
use socket2::{Domain, Protocol, Socket, Type};
use std::collections::HashMap;
use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, UdpSocket};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc as std_mpsc, Arc};
use std::time::Duration;
use tokio::sync::{mpsc, Notify, watch};

/// Keşfedilen cihaz.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Device {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub addrs: Vec<IpAddr>,
    pub port: u16,
    pub via_mdns: bool,
}

#[derive(Debug)]
pub enum DiscoveryEvent {
    Found(Device),
    /// Cihaz mDNS üzerinden kayboldu (kimliği ile).
    Lost(String),
}

/// UDP okuyucu iş parçacığına verilen gönderme emri.
enum UdpCmd {
    Send(Vec<u8>, SocketAddr),
}

pub struct Discovery {
    udp: Arc<UdpSocket>,
    /// Okuyucu iş parçacığının engellenen okumasından çıkması için kendine gönderilecek adres.
    wake_addr: SocketAddr,
    cmd_tx: std_mpsc::Sender<UdpCmd>,
    stop: Arc<AtomicBool>,
    me_id: String,
    me_name: String,
    https_port: u16,
    udp_port: u16,
    announcing: Arc<AtomicBool>,
    wake: Arc<Notify>,
    /// Canlı tutulduğunda mDNS kaydı sürer.
    daemon: ServiceDaemon,
    /// Bırakıldığında arka plan görevlerini durdurur.
    shutdown_tx: watch::Sender<bool>,
}

impl Drop for Discovery {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
        // Okuyucu çoğu zaman engellenen `recv_from` içindedir; tek baytlık uyandırma paketi onu döndürür.
        let _ = self.udp.send_to(&[0], self.wake_addr);
        let _ = self.shutdown_tx.send(true);
        // Kaydı "görüşürüz" iletisiyle geri çeker ve mDNS arka plan iş parçacığını durdurur.
        let _ = self.daemon.shutdown();
    }
}

/// UDP yuvası engellenen kipte açılır: alıcı iş parçacığı çekirdekte bekler,
/// boştayken hiçbir yoklama yapılmaz.
fn bind_udp(port: u16) -> io::Result<UdpSocket> {
    let socket = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))?;
    socket.set_reuse_address(true)?;
    socket.set_broadcast(true)?;
    socket.bind(&SocketAddr::from(([0, 0, 0, 0], port)).into())?;
    socket.set_nonblocking(false)?;
    Ok(socket.into())
}

/// Yuva tüm arabirimlere bağlıysa uyandırma paketi geri dönüş adresine gönderilir.
fn wake_addr(sock: &UdpSocket) -> SocketAddr {
    let addr = sock
        .local_addr()
        .unwrap_or(SocketAddr::from(([127, 0, 0, 1], 0)));
    let ip = match addr.ip() {
        IpAddr::V4(Ipv4Addr::UNSPECIFIED) => IpAddr::V4(Ipv4Addr::LOCALHOST),
        IpAddr::V6(Ipv6Addr::UNSPECIFIED) => IpAddr::V6(Ipv6Addr::LOCALHOST),
        ip => ip,
    };
    SocketAddr::new(ip, addr.port())
}

/// Hedef adresler: sınırlı yayın ve her arabirimin yayın adresi.
fn broadcast_targets(port: u16) -> Vec<SocketAddr> {
    let mut targets = vec![SocketAddr::from((
        Ipv4Addr::new(255, 255, 255, 255),
        port,
    ))];
    if let Ok(interfaces) = get_if_addrs() {
        for ifa in interfaces {
            if let IfAddr::V4(ref a) = ifa.addr {
                if a.ip.is_loopback() {
                    continue;
                }
                if let Some(b) = a.broadcast {
                    targets.push(SocketAddr::from((b, port)));
                }
            }
        }
    }
    targets.sort();
    targets.dedup();
    targets
}

fn hello_body(hello: &UdpHello) -> Vec<u8> {
    serde_json::to_vec(hello).unwrap_or_default()
}

/// Duyurulardaki cihaz adı en fazla bu kadar karakter; uzun değerler arayüze olduğu gibi girmesin.
const MAX_NAME_CHARS: usize = 32;

/// Duyurudaki platform alanı yalnız bilinen iki değerdir. Alan ağdaki herkes tarafından
/// değiştirilebilir; arayüzde ham metin olarak kullanılmasın.
fn known_platform(raw: &str) -> String {
    match raw {
        "android" => "android",
        "windows" => "windows",
        _ => "unknown",
    }
    .to_string()
}

fn bounded_name(raw: &str) -> String {
    raw.chars().take(MAX_NAME_CHARS).collect()
}

/// UDP alıcısı ve göndericisi.
///
/// Windows'ta tokio/mio ile engellenmesiz UDP okuması, "veri yok" sonucunda olay döngüsüyle
/// paylaşılan kilitleri yeniden tutar; yoğun yayın trafiğinde bu kilitlenmeye yol açabiliyor.
/// Bu yüzden yuva burada, engellenen tek bir okuma ile beklenir ve hiçbir zaman olay döngüsüne
/// girmez. Göndermeler de bu iş parçacığından yapılır; diğer taraflar yalnızca emir kuyruklar.
fn udp_reader(
    sock: UdpSocket,
    cmds: std_mpsc::Receiver<UdpCmd>,
    stop: Arc<AtomicBool>,
    tx: mpsc::Sender<DiscoveryEvent>,
    me: String,
    me_name: String,
    https_port: u16,
) {
    let mut buf = [0u8; 2048];
    while !stop.load(Ordering::Acquire) {
        let received = sock.recv_from(&mut buf);
        // Okuma döndü (uyandırma dahil): bekleyen gönderme emirlerini uygula.
        while let Ok(UdpCmd::Send(body, target)) = cmds.try_recv() {
            let _ = sock.send_to(&body, target);
        }
        if stop.load(Ordering::Acquire) {
            break;
        }
        let (n, src) = match received {
            Ok(v) => v,
            // Windows, kapalı bir kapıya yapılan gönderimden sonra WSAECONNRESET dönebilir.
            Err(_) => {
                std::thread::sleep(Duration::from_millis(50));
                continue;
            }
        };
        let Ok(parsed) = serde_json::from_slice::<UdpHello>(&buf[..n]) else {
            continue;
        };
        if parsed.t != "hello" || parsed.id == me || parsed.v != PROTOCOL_VERSION {
            continue;
        }
        let found = tx
            .blocking_send(DiscoveryEvent::Found(Device {
                id: parsed.id.clone(),
                name: bounded_name(&parsed.name),
                platform: known_platform(&parsed.platform),
                addrs: vec![src.ip()],
                port: parsed.port,
                via_mdns: false,
            }))
            .is_ok();
        if !found {
            break; // Dinleyen kalmadı.
        }
        if !parsed.reply {
            let reply = UdpHello::new(&me, &me_name, crate::PLATFORM, https_port, true);
            let _ = sock.send_to(&hello_body(&reply), src);
        }
    }
}

fn sanitize_instance(name: &str) -> String {
    let s: String = name
        .chars()
        .map(|c| if c.is_alphanumeric() { c } else { '-' })
        .collect();
    let s = s.trim_matches('-').to_string();
    if s.is_empty() {
        "Ekosistem".to_string()
    } else {
        s.chars().take(32).collect()
    }
}

impl Discovery {
    /// Keşfi başlatır. Bir tokio çalışma zamanı içinden çağrılmalıdır.
    /// `display_name` mDNS kaydında ve UDP duyurularında kullanılan görünen addır.
    pub fn start(
        identity: &Identity,
        display_name: &str,
        https_port: u16,
        udp_port: u16,
    ) -> anyhow::Result<(Arc<Self>, mpsc::Receiver<DiscoveryEvent>)> {
        let (tx, rx) = mpsc::channel::<DiscoveryEvent>(64);
        let (shutdown_tx, shutdown_rx) = watch::channel(false);
        let short = &identity.id[..8.min(identity.id.len())];
        let me_name = display_name.trim();
        let me_name = if me_name.is_empty() { "Ekosistem" } else { me_name };

        // --- mDNS kaydı ve taraması ---
        let daemon = ServiceDaemon::new()?;
        let version = PROTOCOL_VERSION.to_string();
        let props: &[(&str, &str)] = &[
            ("id", identity.id.as_str()),
            ("name", me_name),
            ("platform", crate::PLATFORM),
            ("version", version.as_str()),
        ];
        let instance = format!("{}-{}", sanitize_instance(me_name), short);
        let host = format!("{short}.local.");
        let info = ServiceInfo::new(MDNS_SERVICE, &instance, &host, (), https_port, props)?
            .enable_addr_auto();
        daemon.register(info)?;
        log::info!("mDNS kaydı: {instance}");

        let browse_rx = daemon.browse(MDNS_SERVICE)?;
        let me_id = identity.id.clone();
        let me_id_mdns = me_id.clone();
        let tx_mdns = tx.clone();
        let mut shut = shutdown_rx.clone();
        tokio::spawn(async move {
            let mut by_instance: HashMap<String, String> = HashMap::new();
            loop {
                let ev = tokio::select! {
                    _ = shut.changed() => break,
                    ev = browse_rx.recv_async() => match ev { Ok(e) => e, Err(_) => break },
                };
                match ev {
                    ServiceEvent::ServiceResolved(info) => {
                        let (Some(id), Some(name)) = (
                            info.get_property_val_str("id"),
                            info.get_property_val_str("name"),
                        ) else {
                            continue;
                        };
                        if id == me_id_mdns {
                            continue;
                        }
                        let platform = known_platform(info.get_property_val_str("platform").unwrap_or(""));
                        let addrs: Vec<IpAddr> = info.get_addresses().iter().copied().collect();
                        by_instance.insert(info.get_fullname().to_string(), id.to_string());
                        let _ = tx_mdns
                            .send(DiscoveryEvent::Found(Device {
                                id: id.to_string(),
                                name: bounded_name(name),
                                platform,
                                addrs,
                                port: info.get_port(),
                                via_mdns: true,
                            }))
                            .await;
                    }
                    ServiceEvent::ServiceRemoved(_, fullname) => {
                        // Cihazın adı değişince eski kayıt "gitti", yenisi "geldi" olur; aynı
                        // cihazın başka canlı kaydı varken cihaz listeden düşmemeli.
                        if let Some(id) = by_instance.remove(&fullname) {
                            if !by_instance.values().any(|v| *v == id) {
                                let _ = tx_mdns.send(DiscoveryEvent::Lost(id)).await;
                            }
                        }
                    }
                    _ => {}
                }
            }
        });

        // --- UDP alıcısı: engellenen okuma yapan ayrı bir iş parçacığı ---
        let udp = Arc::new(match bind_udp(udp_port) {
            Ok(s) => s,
            Err(e) => {
                log::warn!("UDP {udp_port} bağlanamadı ({e}); rastgele kapı kullanılıyor");
                bind_udp(0)?
            }
        });
        let bound_udp_port = udp.local_addr()?.port();
        let wake_addr = wake_addr(&udp);
        let (cmd_tx, cmd_rx) = std_mpsc::channel::<UdpCmd>();
        let stop = Arc::new(AtomicBool::new(false));
        let reader = udp.try_clone()?;
        let reader_tx = tx.clone();
        let (reader_id, reader_name, reader_stop) =
            (me_id.clone(), me_name.to_string(), stop.clone());
        std::thread::Builder::new()
            .name("ekosistem-udp".into())
            .spawn(move || {
                udp_reader(
                    reader,
                    cmd_rx,
                    reader_stop,
                    reader_tx,
                    reader_id,
                    reader_name,
                    https_port,
                )
            })?;

        // --- Duyuru döngüsü: yalnızca seçici ekran açıkken çalışır ---
        let announcing = Arc::new(AtomicBool::new(false));
        let wake = Arc::new(Notify::new());
        let (cmd_tx_ann, flag, wake_rx, me_tx, me_name_tx, port_tx) = (
            cmd_tx.clone(),
            announcing.clone(),
            wake.clone(),
            me_id.clone(),
            me_name.to_string(),
            https_port,
        );
        let (udp_tx, wake_to) = (udp.clone(), wake_addr);
        let mut shut = shutdown_rx;
        tokio::spawn(async move {
            loop {
                if !flag.load(Ordering::Relaxed) {
                    tokio::select! {
                        _ = shut.changed() => break,
                        _ = wake_rx.notified() => continue,
                    }
                }
                let hello = UdpHello::new(&me_tx, &me_name_tx, crate::PLATFORM, port_tx, false);
                // Her turda yeniden hesaplanır: Wi-Fi değişince yayın adresi de değişir.
                let targets = broadcast_targets(bound_udp_port);
                dispatch(&cmd_tx_ann, &udp_tx, wake_to, &targets, hello_body(&hello));
                tokio::select! {
                    _ = shut.changed() => break,
                    _ = tokio::time::sleep(Duration::from_secs(2)) => {}
                }
            }
        });

        let discovery = Arc::new(Self {
            udp,
            wake_addr,
            cmd_tx,
            stop,
            me_id,
            me_name: me_name.to_string(),
            https_port,
            udp_port: bound_udp_port,
            announcing,
            wake,
            daemon,
            shutdown_tx,
        });
        Ok((discovery, rx))
    }

    /// Seçici ekran açıkken duyurmayı açar/kapatır.
    pub fn set_announce(&self, on: bool) {
        self.announcing.store(on, Ordering::Relaxed);
        if on {
            self.wake.notify_one();
        }
    }

    pub fn is_announcing(&self) -> bool {
        self.announcing.load(Ordering::Relaxed)
    }

    /// Tek seferlik yayın duyurusu.
    pub async fn announce_now(&self) {
        let hello = UdpHello::new(&self.me_id, &self.me_name, crate::PLATFORM, self.https_port, false);
        self.send(&broadcast_targets(self.udp_port), hello_body(&hello));
    }

    fn send(&self, targets: &[SocketAddr], body: Vec<u8>) {
        dispatch(&self.cmd_tx, &self.udp, self.wake_addr, targets, body);
    }

    pub fn udp_port(&self) -> u16 {
        self.udp_port
    }
}

/// Gönderme emirlerini okuyucunun kuyruğuna ekler, sonra okuyucuyu uyandırır.
///
/// Uyandırma paketi emirden sonra gönderildiği için okuyucu, engellenen okumadan
/// bu emir kuyruktayken döner ve hemen uygular. Hiçbir zaman beklemez.
fn dispatch(
    cmds: &std_mpsc::Sender<UdpCmd>,
    udp: &UdpSocket,
    wake_addr: SocketAddr,
    targets: &[SocketAddr],
    body: Vec<u8>,
) {
    for target in targets {
        let _ = cmds.send(UdpCmd::Send(body.clone(), *target));
    }
    let _ = udp.send_to(&[0], wake_addr);
}
