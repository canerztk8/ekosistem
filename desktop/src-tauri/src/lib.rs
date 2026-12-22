//! Ekosistem tepsi uygulaması: sunucuyu ve keşfi başlatır, tepsi menüsünü ve pencereleri yönetir.
//!
//! Kullanıcıya gösterilen metinler İngilizce (varsayılan) ya da Türkçe; seçim ayarlarda saklanır.

use ekosistem_core::client::OutgoingFile;
use ekosistem_core::{
    bind_listener, locate, locate_paired, pairing_lost, serve, CancelFlag, Cancelled, Client,
    Core, Device, DeviceTable, Discovery, DiscoveryEvent, Endpoint, FileDesc, Identity, Located,
    Pairing, Peer, PeerStore, ReceivedFile, Settings, UiHooks,
};
use futures_util::future::BoxFuture;
use serde::Serialize;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::ffi::OsStr;
use std::net::IpAddr;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Emitter, Manager};
use tauri_plugin_updater::UpdaterExt;
use tokio::sync::oneshot;

mod band;
mod i18n;
mod windows;
#[cfg(windows)]
mod explorer;
use i18n::{localize_error, tr};
use windows::{fit_band, next_band, show_band, show_main};

/// Başlatılmış eşleşme: karşı cihazın adresi ve PIN girildikten sonra doğrulanacak anahtarlar.
/// Adres baştan sabit tutulur; adımlar arasında yeniden arama yapılmaz.
pub struct PairAttempt {
    at: Endpoint,
    step: PairStep,
}

enum PairStep {
    /// Karşı cihaz PIN gösteriyor.
    Pin,
    /// PIN doğru; iki ekranda gösterilecek kod hesaplandı.
    Verify(Pairing),
    /// Karşı taraf onayladı; bu ekrandaki kullanıcının onayı bekleniyor.
    Accepted(Peer),
}

pub struct AppState {
    pub data_dir: PathBuf,
    pub core: Arc<Core>,
    /// HTTPS sunucusunun gerçek kapısı.
    pub port: u16,
    pub discovery: RwLock<Arc<Discovery>>,
    /// Seçici ekran açıkken duyurma açık olur; keşif yeniden başlarken korunur.
    pub announcing: AtomicBool,
    /// Eşleşmiş cihazların hemen yoklanmasını ister (pencere açılınca).
    pub monitor_wake: tokio::sync::Notify,
    pub devices: Mutex<DeviceTable>,
    pub pending_accepts: Mutex<HashMap<String, oneshot::Sender<bool>>>,
    /// Bu bilgisayardan başlatılmış, tamamlanmamış eşleşmeler (cihaz kimliğine göre).
    pub pending_pairings: Mutex<HashMap<String, PairAttempt>>,
    pub band: Mutex<band::BandQueue>,
    pub pending_tab: Mutex<Option<String>>,
    pub shutdown_tx: Mutex<Option<oneshot::Sender<()>>>,
    pub exiting: AtomicBool,
    /// Sürmekte olan gönderim; iptal düğmesi bu bayrağı kaldırır.
    pub current_send: Mutex<Option<CancelFlag>>,
    /// Sürmekte olan gönderimin son ilerlemesi; pencere kapatılıp açılınca gösterge sürer.
    pub send_view: Mutex<Option<Value>>,
    /// Ana pencere hazır olana dek bekletilen paylaşım dosyaları (sağ tık menüsü, "Gönder"
    /// kısayolu, komut satırı); pencere açılınca `take_initial_paths` ile alınır.
    pub pending_paths: Mutex<Vec<String>>,
    /// Ana pencere sayfası `share-paths` olayını dinliyor mu. Pencere kapanınca sıfırlanır.
    pub main_ready: AtomicBool,
}

impl AppState {
    pub fn discovery(&self) -> Arc<Discovery> {
        self.discovery.read().unwrap().clone()
    }

    /// Cihazın bağlanma adayları: keşfedilen adresler ve elle eklenenler.
    fn candidates(&self, device_id: &str) -> Vec<Endpoint> {
        let statics: Vec<Endpoint> = self
            .core
            .settings
            .get()
            .static_addresses
            .iter()
            .filter_map(|s| parse_addr(s))
            .collect();
        self.devices.lock().unwrap().candidates(device_id, &statics)
    }

    pub fn language(&self) -> &'static str {
        self.core.settings.get().language()
    }
}

/// Çekirdek sunucunun arayüze bağlandığı yer.
struct UiBridge {
    app: AppHandle,
}

/// Kullanıcıya sorulan bir soru. Yanıt gelmeden bırakılırsa (süre doldu, karşı taraf bağlantıyı
/// kapattı) soru ekrandan da kaldırılır.
struct Question {
    app: AppHandle,
    id: String,
}

impl Question {
    /// Soruyu bandda gösterir ve yanıtı bekler; yanıt gelmezse çağıranın zaman aşımı işler.
    async fn ask(app: &AppHandle, mut payload: Value) -> bool {
        let (tx, rx) = oneshot::channel();
        let question = Self {
            app: app.clone(),
            id: uuid::Uuid::new_v4().simple().to_string(),
        };
        app.state::<AppState>()
            .pending_accepts
            .lock()
            .unwrap()
            .insert(question.id.clone(), tx);
        payload["requestId"] = json!(question.id);
        show_band(app, payload);
        rx.await.unwrap_or(false)
    }
}

impl Drop for Question {
    fn drop(&mut self) {
        let state = self.app.state::<AppState>();
        state.pending_accepts.lock().unwrap().remove(&self.id);
        let next = state.band.lock().unwrap().retract(&self.id);
        next_band(&self.app, next);
    }
}

impl UiHooks for UiBridge {
    fn on_pair_request(&self, peer_name: &str, pin: &str) {
        show_band(
            &self.app,
            json!({ "mode": "pairShow", "peerName": peer_name, "pin": pin }),
        );
    }

    /// Eşleşme doğrulama kodu banda yazılır; kullanıcı Evet/Hayır ile yanıt verir.
    fn confirm_pair<'a>(&'a self, peer_name: &'a str, code: &'a str) -> BoxFuture<'a, bool> {
        let payload = json!({ "mode": "pairVerify", "peerName": peer_name, "code": code });
        Box::pin(async move { Question::ask(&self.app, payload).await })
    }

    fn ask_accept<'a>(&'a self, peer_name: &'a str, files: &'a [FileDesc]) -> BoxFuture<'a, bool> {
        let list: Vec<Value> = files
            .iter()
            .map(|f| json!({ "name": f.name, "size": f.size }))
            .collect();
        let payload = json!({ "mode": "accept", "peerName": peer_name, "files": list });
        Box::pin(async move { Question::ask(&self.app, payload).await })
    }

    fn on_received(&self, peer_name: &str, files: &[ReceivedFile]) {
        let dir = files
            .first()
            .and_then(|f| f.path.parent().map(|p| p.to_string_lossy().to_string()))
            .unwrap_or_default();
        let names: Vec<String> = files.iter().map(|f| f.name.clone()).collect();
        show_band(
            &self.app,
            json!({
                "mode": "received",
                "peerName": peer_name,
                "count": files.len(),
                "names": names,
                "dir": dir,
            }),
        );
    }

    fn on_paired(&self, _peer: &Peer) {
        let _ = self.app.emit("devices-changed", ());
    }

    fn on_unpaired(&self, _peer: &Peer) {
        let _ = self.app.emit("devices-changed", ());
    }

    fn on_peers_changed(&self) {
        let _ = self.app.emit("devices-changed", ());
    }

    fn on_clipboard(&self, peer_name: &str, text: &str) {
        use tauri_plugin_clipboard_manager::ClipboardExt;
        // Banda metnin kendisi değil, kısa bir önizleme ve varsa açılabilecek bağlantı gider.
        let payload = json!({
            "mode": "clipboard",
            "peerName": peer_name,
            "text": clipboard_preview(text),
            "link": first_link(text),
        });
        let app = self.app.clone();
        let text = text.to_string();
        tauri::async_runtime::spawn(async move {
            if let Err(e) = app.clipboard().write_text(text) {
                log::warn!("pano yazılamadı: {e}");
            }
        });
        show_band(&self.app, payload);
    }
}

/// Arayüzden gönderilebilecek ya da panodan alınıp kutuya konabilecek en uzun metin.
const MAX_INPUT_CHARS: usize = 20_000;

/// Alıcıların kabul ettiği en uzun metin; çekirdek sunucudaki `MAX_TEXT_CHARS` ile aynıdır.
const MAX_SEND_CHARS: usize = 100_000;

/// Metni tek satıra indirir ve ilk 120 karakterle sınırlar; bildirim bandında gösterilir.
fn clipboard_preview(text: &str) -> String {
    let flat: String = text.split_whitespace().collect::<Vec<_>>().join(" ");
    let mut out: String = flat.chars().take(120).collect();
    if out.len() < flat.len() {
        out.push('…');
    }
    out
}

/// Metindeki ilk web bağlantısı. Yalnızca `http(s)://` ile başlayan adresler sayılır; cümle
/// içine yazılmış bağlantının başındaki parantez ve sonundaki noktalama ayıklanır. Android'deki
/// `Util.firstLink` ile aynı kuraldadır.
fn first_link(text: &str) -> Option<&str> {
    text.split_whitespace()
        .map(|raw| {
            let start = raw.trim_start_matches(['(', '<']);
            start.trim_end_matches(|c: char| {
                ".,;:!?\"'>]".contains(c) || (c == ')' && !raw.contains('('))
            })
        })
        .find(|token| is_http_link(token))
}

fn is_http_link(s: &str) -> bool {
    let lower = s.to_ascii_lowercase();
    let rest = lower
        .strip_prefix("https://")
        .or_else(|| lower.strip_prefix("http://"));
    rest.is_some_and(|rest| {
        !rest.is_empty()
            && !rest.starts_with('/')
            && s.len() <= 2048
            && !s
                .chars()
                .any(|c| c.is_control() || c == '"' || c == '<' || c == '>' || c == '`' || c == '\\')
    })
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceView {
    pub id: String,
    /// Arayüzde gösterilecek ad (varsa kullanıcının verdiği takma ad).
    pub name: String,
    /// Cihazın kendi bildirdiği ad.
    pub reported_name: String,
    pub platform: String,
    pub paired: bool,
    /// Kayıt duruyor ama karşı cihaz eşleşmeyi artık tanımıyor.
    pub needs_pairing: bool,
    pub online: bool,
    pub addr: Option<String>,
    pub port: Option<u16>,
    pub via_mdns: bool,
}

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct SettingsView {
    device_name: String,
    download_dir: String,
    autostart: bool,
    ask_before_accept: bool,
    explorer_menu: bool,
    static_addresses: Vec<String>,
    data_dir: String,
    version: &'static str,
    language: &'static str,
}

fn default_name() -> String {
    std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Computer".to_string())
}

fn settings_view(state: &AppState) -> SettingsView {
    let s = state.core.settings.get();
    let language = s.language();
    SettingsView {
        device_name: state.core.display_name(),
        download_dir: s.download_dir,
        autostart: s.autostart,
        ask_before_accept: s.ask_before_accept,
        explorer_menu: s.explorer_menu,
        static_addresses: s.static_addresses.clone(),
        data_dir: state.data_dir.to_string_lossy().to_string(),
        version: env!("CARGO_PKG_VERSION"),
        language,
    }
}

/// `ip` ya da `ip:port` ayrıştırır.
fn parse_addr(s: &str) -> Option<(IpAddr, u16)> {
    let s = s.trim();
    if let Ok(ip) = s.parse::<IpAddr>() {
        return Some((ip, ekosistem_core::protocol::DEFAULT_PORT));
    }
    // `[ipv6]:port` biçimi.
    if let Some(rest) = s.strip_prefix('[') {
        let (ip, port) = rest.split_once(']')?;
        return Some((ip.parse().ok()?, port.strip_prefix(':')?.parse().ok()?));
    }
    let (ip, port) = s.rsplit_once(':')?;
    Some((ip.parse().ok()?, port.parse().ok()?))
}

/// Eşleşmiş cihaza ulaşılabilen adresi bulur ve sonucu cihaz tablosuna işler. Karşı taraf
/// eşleşmeyi tanımıyorsa cihaz "yeniden eşleş" olarak işaretlenir.
async fn find_peer(app: &AppHandle, peer: &Peer) -> Located {
    let state = app.state::<AppState>();
    let me = state.core.identity.id.clone();
    let candidates = state.candidates(&peer.id);
    let located = locate_paired(peer, &me, &candidates).await;
    let changed = {
        let mut devices = state.devices.lock().unwrap();
        match located {
            Located::Ready(at) => devices.reached(peer, at),
            Located::NotFound => devices.unreachable(&peer.id),
            Located::PairingLost(_) => false,
        }
    };
    match located {
        Located::Ready(_) => state.core.set_needs_pairing(&peer.id, false),
        Located::PairingLost(_) => state.core.set_needs_pairing(&peer.id, true),
        Located::NotFound => {}
    }
    if changed {
        let _ = app.emit("devices-changed", ());
    }
    located
}

/// Gönderim için cihaza bağlanan istemci ya da kullanıcıya gösterilecek hata.
async fn connect(app: &AppHandle, peer: &Peer) -> Result<Client, String> {
    let lang = app.state::<AppState>().language();
    match find_peer(app, peer).await {
        Located::Ready((ip, port)) => {
            Client::pinned(peer, ip, port).map_err(|e| localize_error(lang, &e.to_string()))
        }
        Located::PairingLost(lost) => Err(localize_error(lang, &lost.to_string())),
        Located::NotFound => Err(tr(
            lang,
            "Device not found. Make sure the app is open on the other device and both are on the same Wi-Fi.",
            "Cihaz bulunamadı. Uygulamanın karşı cihazda açık ve iki cihazın aynı Wi-Fi'te olduğundan emin olun.",
        )
        .to_string()),
    }
}

/// Ana pencere açıkken eşleşmiş cihazları düzenli yoklar: çevrimiçi durumu gerçeği gösterir ve
/// karşı tarafta silinmiş bir eşleşme, kullanıcı göndermeyi denemeden önce fark edilir.
fn spawn_monitor(app: AppHandle) {
    tauri::async_runtime::spawn(async move {
        loop {
            let state = app.state::<AppState>();
            if state.announcing.load(Ordering::Relaxed) {
                probe_static_addresses(&state).await;
                let peers = state.core.peers.list();
                futures_util::future::join_all(peers.iter().map(|p| find_peer(&app, p))).await;
                // Duyurusu kesilen cihazlar da listeden düşsün.
                let _ = app.emit("devices-changed", ());
            }
            tokio::select! {
                _ = tokio::time::sleep(Duration::from_secs(25)) => {}
                _ = state.monitor_wake.notified() => {}
            }
        }
    });
}

/// Elle eklenen adresleri yoklar; yanıt verenler cihaz tablosuna girer.
async fn probe_static_addresses(state: &AppState) {
    let me = state.core.identity.id.clone();
    let statics = state.core.settings.get().static_addresses;
    let probes = statics.iter().filter_map(|s| parse_addr(s)).map(|(ip, port)| {
        let me = me.clone();
        async move {
            let client = Client::unpinned(ip, port).ok()?;
            let info = tokio::time::timeout(Duration::from_millis(2500), client.info(&me))
                .await
                .ok()?
                .ok()?;
            Some(Device {
                id: info.id,
                name: info.name.chars().take(32).collect(),
                platform: info.platform,
                addrs: vec![ip],
                port,
                via_mdns: false,
            })
        }
    });
    let found = futures_util::future::join_all(probes).await;
    let mut devices = state.devices.lock().unwrap();
    for d in found.into_iter().flatten().filter(|d| d.id != me) {
        devices.seen(&d);
    }
}

fn device_view(state: &AppState, peer: &Peer) -> DeviceView {
    let devices = state.devices.lock().unwrap();
    let entry = devices.get(&peer.id);
    let at = entry.and_then(|e| e.preferred());
    DeviceView {
        id: peer.id.clone(),
        name: peer.display_name().to_string(),
        reported_name: entry.map(|e| e.name.clone()).unwrap_or_else(|| peer.name.clone()),
        platform: peer.platform.clone(),
        paired: true,
        needs_pairing: state.core.needs_pairing(&peer.id),
        online: entry.is_some_and(|e| e.is_online()),
        addr: at.map(|(ip, _)| ip.to_string()),
        port: at.map(|(_, port)| port),
        via_mdns: entry.is_some_and(|e| e.via_mdns),
    }
}

/// Keşif olaylarını cihaz tablosuna işler ve arayüze haber verir.
fn spawn_discovery_loop(app: AppHandle, mut rx: tokio::sync::mpsc::Receiver<DiscoveryEvent>) {
    tauri::async_runtime::spawn(async move {
        while let Some(event) = rx.recv().await {
            let state = app.state::<AppState>();
            let changed = {
                let mut devices = state.devices.lock().unwrap();
                match event {
                    DiscoveryEvent::Found(device) => devices.seen(&device),
                    DiscoveryEvent::Lost(id) => devices.lost(&id),
                }
            };
            if changed {
                let _ = app.emit("devices-changed", ());
            }
        }
        log::debug!("keşif kanalı kapandı");
    });
}

/// Görünen ad değişince mDNS kaydını yeni adla yeniden kurar.
async fn restart_discovery(app: &AppHandle) {
    let state = app.state::<AppState>();
    let core = state.core.clone();
    let was_announcing = state.announcing.load(Ordering::Relaxed);
    match Discovery::start(
        &core.identity,
        &core.display_name(),
        state.port,
        ekosistem_core::protocol::DEFAULT_UDP_PORT,
    ) {
        Ok((discovery, rx)) => {
            discovery.set_announce(was_announcing);
            *state.discovery.write().unwrap() = discovery;
            drop(state);
            spawn_discovery_loop(app.clone(), rx);
        }
        Err(e) => log::error!("keşif yeniden başlatılamadı: {e:#}"),
    }
}

fn init_logging(data_dir: &Path) {
    let level = if cfg!(debug_assertions) {
        simplelog::LevelFilter::Debug
    } else {
        simplelog::LevelFilter::Info
    };
    let mut builder = simplelog::ConfigBuilder::new();
    // Yerel saat dilimi belirlenemezse (çok iş parçacıklı başlangıç) UTC ile devam edilir.
    let _ = builder.set_time_offset_to_local();
    let config = builder.build();
    let file = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(data_dir.join("ekosistem.log"));
    match file {
        Ok(f) => {
            let _ = simplelog::WriteLogger::init(level, config, f);
        }
        Err(e) => log::warn!("günlük dosyası açılamadı: {e}"),
    }
}

fn exit_app(app: &AppHandle) {
    let state = app.state::<AppState>();
    state.exiting.store(true, Ordering::Relaxed);
    if let Some(tx) = state.shutdown_tx.lock().unwrap().take() {
        let _ = tx.send(());
    }
    app.exit(0);
}

fn open_download_dir(app: &AppHandle) {
    let state = app.state::<AppState>();
    let dir = state.core.download_dir();
    let _ = std::fs::create_dir_all(&dir);
    use tauri_plugin_opener::OpenerExt;
    if let Err(e) = app.opener().open_path(dir.to_string_lossy(), None::<&str>) {
        log::warn!("klasör açılamadı: {e}");
    }
}

/// Komut satırındaki gönderim isteğini okur: `--send` bayrağı ve var olan dosya yolları
/// (göreli yollar `cwd`'ye göre çözülür). Diğer bağımsız değişkenler yoksayılır. İlk bağımsız
/// değişken (programın kendi adı) çağıran tarafından atlanmalıdır; o da var olan bir dosyadır.
fn parse_share_args<I, S>(args: I, cwd: &Path) -> (bool, Vec<String>)
where
    I: IntoIterator<Item = S>,
    S: AsRef<OsStr>,
{
    let mut send = false;
    let mut paths = Vec::new();
    for arg in args {
        let arg = arg.as_ref();
        if arg == "--send" {
            send = true;
            continue;
        }
        let path = Path::new(arg);
        let path = if path.is_absolute() { path.to_path_buf() } else { cwd.join(path) };
        // Klasör gönderilemez; yalnızca dosyalar seçime eklenir.
        if path.is_file() {
            paths.push(path.to_string_lossy().into_owned());
        }
    }
    (send, paths)
}

/// Gezgin'den (sağ tık menüsü, "Gönder" kısayolu) ya da tepsi menüsünden gelen dosyaları
/// gönderme ekranına koyar ve pencereyi öne getirir. Pencere henüz hazır değilse yollar
/// bekletilir; sayfa açılınca `take_initial_paths` ile alır. Hazırsa `share-paths` olayı ile
/// gönderilir. Aynı dosya iki yoldan da gelirse arayüz tekrarı atar.
fn share_paths(app: &AppHandle, paths: Vec<String>) {
    {
        let state = app.state::<AppState>();
        if !paths.is_empty() && !state.main_ready.load(Ordering::Relaxed) {
            state.pending_paths.lock().unwrap().extend(paths.iter().cloned());
        }
        if let Some(w) = app.get_webview_window("main") {
            let _ = w.emit("share-paths", json!(paths));
        }
    }
    show_main(app, "send");
}

/// Tepsi menüsü "Dosya gönder…": dosya seçici açılır, seçilenler gönderme ekranına konur.
fn pick_and_share(app: &AppHandle) {
    use tauri_plugin_dialog::DialogExt;
    let handle = app.clone();
    app.dialog().file().pick_files(move |picked| {
        let Some(picked) = picked else { return };
        let paths: Vec<String> = picked
            .into_iter()
            .filter_map(|p| p.into_path().ok())
            .filter(|p| p.is_file())
            .map(|p| p.to_string_lossy().to_string())
            .collect();
        share_paths(&handle, paths);
    });
}

/// Gezgin entegrasyonunu (sağ tık fiili ve "Gönder" kısayolu) arka planda günceller; kısayol
/// için PowerShell başlatılır, bu yüzden açılışı yavaşlatmamalı.
#[cfg(windows)]
fn apply_explorer_menu(app: &AppHandle) {
    let state = app.state::<AppState>();
    let enabled = state.core.settings.get().explorer_menu;
    let lang = state.language();
    let exe = match std::env::current_exe() {
        Ok(exe) => exe,
        Err(e) => {
            log::warn!("program yolu okunamadı: {e}");
            return;
        }
    };
    tauri::async_runtime::spawn_blocking(move || {
        if let Err(e) = explorer::apply(enabled, lang, &exe) {
            log::warn!("Dosya Gezgini menüsü kaydedilemedi: {e}");
        }
    });
}

fn build_tray(app: &impl Manager<tauri::Wry>) -> tauri::Result<()> {
    let lang = app.state::<AppState>().language();
    let open = MenuItem::with_id(app, "open", tr(lang, "Open Ekosistem", "Ekosistem'i aç"), true, None::<&str>)?;
    let send = MenuItem::with_id(
        app,
        "send",
        tr(lang, "Send files…", "Dosya gönder…"),
        true,
        None::<&str>,
    )?;
    let received = MenuItem::with_id(
        app,
        "received",
        tr(lang, "Received files", "Alınan dosyalar"),
        true,
        None::<&str>,
    )?;
    let quit = MenuItem::with_id(app, "quit", tr(lang, "Quit", "Çıkış"), true, None::<&str>)?;
    let menu = Menu::with_items(
        app,
        &[
            &open,
            &PredefinedMenuItem::separator(app)?,
            &send,
            &received,
            &PredefinedMenuItem::separator(app)?,
            &quit,
        ],
    )?;
    let icon_bytes = include_bytes!("../icons/32x32.png");
    let icon = tauri::image::Image::from_bytes(icon_bytes)?;
    TrayIconBuilder::with_id("main")
        .icon(icon)
        .tooltip("Ekosistem")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_menu_event(|app, event| match event.id().as_ref() {
            "open" => show_main(app, "send"),
            "send" => pick_and_share(app),
            "received" => open_download_dir(app),
            "quit" => exit_app(app),
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                show_main(tray.app_handle(), "send");
            }
        })
        .build(app)?;
    Ok(())
}

/// Dil değişince menü yeni dille kurulur.
fn rebuild_tray(app: &AppHandle) {
    app.remove_tray_by_id("main");
    if let Err(e) = build_tray(app) {
        log::error!("tepsi menüsü yenilenemedi: {e}");
    }
}

// ---------- Arayüzden çağrılan komutlar ----------

#[tauri::command]
fn get_settings(state: tauri::State<'_, AppState>) -> SettingsView {
    settings_view(&state)
}

#[tauri::command]
async fn set_settings(
    app: AppHandle,
    state: tauri::State<'_, AppState>,
    device_name: Option<String>,
    download_dir: Option<String>,
    autostart: Option<bool>,
    ask_before_accept: Option<bool>,
    explorer_menu: Option<bool>,
    language: Option<String>,
) -> Result<SettingsView, String> {
    let lang = state.language();
    let name_changed = device_name
        .as_deref()
        .map(|n| n.trim() != state.core.display_name())
        .unwrap_or(false);
    if let Some(n) = device_name.as_deref().map(str::trim) {
        if n.chars().count() > 32 {
            return Err(tr(lang, "Name must be at most 32 characters", "Ad en fazla 32 karakter olmalı").into());
        }
    }
    let language = language.filter(|l| ekosistem_core::LANGUAGES.contains(&l.as_str()));
    let language_changed = language
        .as_deref()
        .map(|l| l != state.core.settings.get().language())
        .unwrap_or(false);
    state
        .core
        .settings
        .update(|s| {
            if let Some(n) = device_name.as_deref().map(str::trim) {
                if !n.is_empty() && n.chars().count() <= 32 {
                    s.device_name = Some(n.to_string());
                }
            }
            if let Some(d) = download_dir.as_deref().filter(|d| !d.trim().is_empty()) {
                s.download_dir = d.trim().to_string();
            }
            if let Some(a) = autostart {
                s.autostart = a;
            }
            if let Some(a) = ask_before_accept {
                s.ask_before_accept = a;
            }
            if let Some(e) = explorer_menu {
                s.explorer_menu = e;
            }
            if let Some(l) = language.as_deref() {
                s.language = l.to_string();
            }
        })
        .map_err(|e| e.to_string())?;
    // Gezgin menüsündeki ad dile bağlıdır; dil ya da tercih değişince kayıt yenilenir.
    #[cfg(windows)]
    if explorer_menu.is_some() || language_changed {
        apply_explorer_menu(&app);
    }
    if let Some(a) = autostart {
        use tauri_plugin_autostart::ManagerExt;
        let result = if a {
            app.autolaunch().enable()
        } else {
            app.autolaunch().disable()
        };
        if let Err(e) = result {
            log::warn!("otomatik başlangıç ayarlanamadı: {e}");
        }
    }
    if name_changed {
        restart_discovery(&app).await;
    }
    if language_changed {
        rebuild_tray(&app);
        // Band penceresi açık metinleri yeni dille yeniden çizer.
        let _ = app.emit("language-changed", json!({ "language": state.language() }));
    }
    let _ = std::fs::create_dir_all(&state.core.download_dir());
    Ok(settings_view(&state))
}

#[tauri::command]
async fn rename_peer(
    state: tauri::State<'_, AppState>,
    device_id: String,
    name: String,
) -> Result<DeviceView, String> {
    state
        .core
        .peers
        .rename(&device_id, &name)
        .map_err(|e| localize_error(state.language(), &format!("{e:#}")))?;
    let peer = state
        .core
        .peers
        .get(&device_id)
        .ok_or_else(|| tr(state.language(), "Device is not paired", "Cihaz eşleşmemiş").to_string())?;
    Ok(device_view(&state, &peer))
}

/// Sürmekte olan gönderimi iptal eder; gönderim yoksa false döner. Bayrak yerinde kalır:
/// gönderim gerçekten bitene dek yenisi başlatılamaz.
#[tauri::command]
fn cancel_send(state: tauri::State<'_, AppState>) -> bool {
    match state.current_send.lock().unwrap().as_ref() {
        Some(flag) => {
            flag.cancel();
            true
        }
        None => false,
    }
}

/// Sürmekte olan gönderim (varsa); yeniden açılan pencere göstergeyi buradan kurar.
#[tauri::command]
fn current_send(state: tauri::State<'_, AppState>) -> Option<Value> {
    state.send_view.lock().unwrap().clone()
}

#[tauri::command]
async fn list_devices(state: tauri::State<'_, AppState>) -> Result<Vec<DeviceView>, String> {
    let peers = state.core.peers.list();
    let others: Vec<DeviceView> = {
        let devices = state.devices.lock().unwrap();
        devices
            .online()
            .filter(|e| !peers.iter().any(|p| p.id == e.id))
            .map(|e| DeviceView {
                id: e.id.clone(),
                name: e.name.clone(),
                reported_name: e.name.clone(),
                platform: e.platform.clone(),
                paired: false,
                needs_pairing: false,
                online: true,
                addr: e.preferred().map(|(ip, _)| ip.to_string()),
                port: e.preferred().map(|(_, port)| port),
                via_mdns: e.via_mdns,
            })
            .collect()
    };
    let mut views: Vec<DeviceView> = peers.iter().map(|p| device_view(&state, p)).collect();
    views.extend(others);
    views.sort_by(|a, b| {
        b.online
            .cmp(&a.online)
            .then(b.paired.cmp(&a.paired))
            .then(a.name.cmp(&b.name))
    });
    Ok(views)
}

fn pairing_client(state: &AppState, at: Endpoint) -> Result<Client, String> {
    Client::unpinned(at.0, at.1)
        .map(|c| c.named(state.core.display_name()))
        .map_err(|e| localize_error(state.language(), &e.to_string()))
}

/// Eşleşmeyi başlatır. Daha önce eşleşmiş cihaz için de sertifika sabitlemesi yapılmaz: yeniden
/// eşleşmenin nedeni çoğu zaman karşı tarafın sertifikasının değişmesidir.
#[tauri::command]
async fn start_pair(state: tauri::State<'_, AppState>, device_id: String) -> Result<(), String> {
    let lang = state.language();
    let candidates = state.candidates(&device_id);
    let at = locate(&device_id, &state.core.identity.id, &candidates)
        .await
        .ok_or(tr(lang, "Device not found. Make sure it is on and on the same Wi-Fi.", "Cihaz bulunamadı. Aynı Wi-Fi'te ve açık olduğundan emin olun."))?;
    let client = pairing_client(&state, at)?;
    client
        .pair_start(&state.core.identity)
        .await
        .map_err(|e| localize_error(lang, &format!("{e:#}")))?;
    state
        .pending_pairings
        .lock()
        .unwrap()
        .insert(device_id, PairAttempt { at, step: PairStep::Pin });
    Ok(())
}

/// PIN gönderilir; iki ekranda da aynı olması gereken doğrulama kodu döner. Eşleşme,
/// [`confirm_pair`] ve [`finish_pair`] ile tamamlanır. Hatalı PIN'den sonra aynı
/// deneme yeni bir PIN ile sürdürülebilir.
#[tauri::command]
async fn complete_pair(
    state: tauri::State<'_, AppState>,
    device_id: String,
    pin: String,
) -> Result<String, String> {
    let lang = state.language();
    let at = state
        .pending_pairings
        .lock()
        .unwrap()
        .get(&device_id)
        .map(|p| p.at)
        .ok_or_else(|| localize_error(lang, "pairing was not started"))?;
    let client = pairing_client(&state, at)?;
    let mut pairing = Pairing::generate().map_err(|e| localize_error(lang, &format!("{e:#}")))?;
    let code = client
        .pair(&state.core.identity, &pin, &mut pairing)
        .await
        .map_err(|e| localize_error(lang, &format!("{e:#}")))?;
    state
        .pending_pairings
        .lock()
        .unwrap()
        .insert(device_id, PairAttempt { at, step: PairStep::Verify(pairing) });
    Ok(code)
}

/// Karşı cihazdan kodu göstermesini ister ve oradaki onayı bekler. Kod bu sırada iki ekranda da
/// görünür. Kayıt burada yapılmaz: araya giren biri "onaylandı" diyebilir; son sözü
/// [`finish_pair`] ile bu ekrandaki kullanıcı söyler.
#[tauri::command]
async fn confirm_pair(state: tauri::State<'_, AppState>, device_id: String) -> Result<(), String> {
    let lang = state.language();
    let attempt = state.pending_pairings.lock().unwrap().remove(&device_id);
    let Some(PairAttempt { at, step: PairStep::Verify(pairing) }) = attempt else {
        return Err(localize_error(lang, "pairing was not started"));
    };
    let peer = pairing_client(&state, at)?
        .confirm_pair(&state.core.identity, pairing)
        .await
        .map_err(|e| localize_error(lang, &format!("{e:#}")))?;
    state
        .pending_pairings
        .lock()
        .unwrap()
        .insert(device_id, PairAttempt { at, step: PairStep::Accepted(peer) });
    Ok(())
}

/// Kullanıcı iki koda baktı: aynıysa eşleşme kaydedilir, değilse karşı tarafın kaydı da sildirilir.
#[tauri::command]
async fn finish_pair(
    state: tauri::State<'_, AppState>,
    device_id: String,
    same_code: bool,
) -> Result<(), String> {
    let lang = state.language();
    let attempt = state.pending_pairings.lock().unwrap().remove(&device_id);
    let Some(PairAttempt { at, step: PairStep::Accepted(peer) }) = attempt else {
        return Err(localize_error(lang, "pairing was not started"));
    };
    if !same_code {
        log::warn!("{}: kodlar farklı, eşleşme kaydedilmedi", peer.name);
        if let Ok(client) = Client::pinned(&peer, at.0, at.1) {
            let _ = tokio::time::timeout(Duration::from_secs(5), client.unpair()).await;
        }
        return Ok(());
    }
    state.devices.lock().unwrap().reached(&peer, at);
    state.core.save_peer(peer).map_err(|e| e.to_string())
}

/// Eşleşmeyi kaldırır ve karşı cihaza da bildirir; yoksa orada "Eşleşmiş" görünmeye devam eder
/// ama gönderim çalışmaz. Cihaz o an kapalıysa karşı taraf bunu ilk bağlantıda fark eder.
#[tauri::command]
async fn unpair(state: tauri::State<'_, AppState>, device_id: String) -> Result<(), String> {
    let candidates = state.candidates(&device_id);
    let me = state.core.identity.id.clone();
    let Some(peer) = state.core.remove_peer(&device_id).map_err(|e| e.to_string())? else {
        return Ok(());
    };
    tauri::async_runtime::spawn(async move {
        if let Located::Ready((ip, port)) = locate_paired(&peer, &me, &candidates).await {
            if let Ok(client) = Client::pinned(&peer, ip, port) {
                if let Err(e) = client.unpair().await {
                    log::info!("{} eşleşmenin kaldırıldığını öğrenemedi: {e:#}", peer.name);
                }
            }
        }
    });
    Ok(())
}

#[tauri::command]
async fn add_static_address(
    state: tauri::State<'_, AppState>,
    address: String,
) -> Result<SettingsView, String> {
    let address = address.trim().to_string();
    parse_addr(&address).ok_or_else(|| {
        tr(state.language(), "Address format: 192.168.1.20 or 192.168.1.20:43110", "Adres biçimi: 192.168.1.20 ya da 192.168.1.20:43110").to_string()
    })?;
    state
        .core
        .settings
        .update(|s| {
            if !s.static_addresses.iter().any(|a| a == &address) {
                s.static_addresses.push(address.clone());
            }
        })
        .map_err(|e| e.to_string())?;
    state.monitor_wake.notify_one();
    Ok(settings_view(&state))
}

#[tauri::command]
async fn remove_static_address(
    state: tauri::State<'_, AppState>,
    address: String,
) -> Result<SettingsView, String> {
    state
        .core
        .settings
        .update(|s| s.static_addresses.retain(|a| a != &address))
        .map_err(|e| e.to_string())?;
    Ok(settings_view(&state))
}

/// Tek gönderim hakkı. Düşünce (hata ya da bitiş) yeni gönderim başlatılabilir.
struct SendSlot {
    app: AppHandle,
    cancel: CancelFlag,
}

impl SendSlot {
    fn claim(app: &AppHandle, view: Value) -> Option<Self> {
        let state = app.state::<AppState>();
        let mut current = state.current_send.lock().unwrap();
        if current.is_some() {
            return None;
        }
        let cancel = CancelFlag::default();
        *current = Some(cancel.clone());
        *state.send_view.lock().unwrap() = Some(view);
        Some(Self { app: app.clone(), cancel })
    }
}

impl Drop for SendSlot {
    fn drop(&mut self) {
        let state = self.app.state::<AppState>();
        *state.send_view.lock().unwrap() = None;
        *state.current_send.lock().unwrap() = None;
    }
}

/// Gönderimi başlatır ve hemen döner; sonuç `send-done` olayıyla bildirilir.
#[tauri::command]
async fn send_files(
    app: AppHandle,
    state: tauri::State<'_, AppState>,
    device_id: String,
    paths: Vec<String>,
) -> Result<(), String> {
    let lang = state.language();
    let peer = state
        .core
        .peers
        .get(&device_id)
        .ok_or_else(|| tr(lang, "Pair with this device first", "Önce bu cihazla eşleşin").to_string())?;
    let peer_name = peer.display_name().to_string();
    let target = json!({ "deviceId": device_id, "name": peer_name });
    let slot = SendSlot::claim(&app, target.clone())
        .ok_or_else(|| tr(lang, "A transfer is already in progress", "Devam eden bir gönderim var").to_string())?;
    let outgoing: Vec<OutgoingFile> = paths
        .iter()
        .map(|p| OutgoingFile::new(Path::new(p)))
        .collect();

    tauri::async_runtime::spawn(async move {
        let result = run_send(&app, &peer, &outgoing, &slot.cancel, target).await;
        // Hak, olaydan önce bırakılır: arayüz olayı alınca hemen yeni gönderim başlatabilir.
        drop(slot);
        let done = match result {
            Ok(count) => {
                show_band(&app, json!({ "mode": "sent", "peerName": peer_name, "count": count }));
                json!({ "deviceId": device_id, "ok": true, "paths": paths })
            }
            Err(e) => {
                let lang = app.state::<AppState>().language();
                // İptal bir hata sayılmaz; yalnızca ana pencere durumu gösterir.
                let cancelled = e.downcast_ref::<Cancelled>().is_some();
                let message = localize_error(lang, &format!("{e:#}"));
                if !cancelled {
                    log::warn!("gönderme başarısız: {e:#}");
                    show_band(&app, json!({ "mode": "error", "message": message }));
                }
                json!({
                    "deviceId": device_id,
                    "ok": false,
                    "cancelled": cancelled,
                    "needsPairing": pairing_lost(&e).is_some(),
                    "message": message,
                })
            }
        };
        let _ = app.emit("send-done", done);
    });
    Ok(())
}

async fn run_send(
    app: &AppHandle,
    peer: &Peer,
    files: &[OutgoingFile],
    cancel: &CancelFlag,
    target: Value,
) -> anyhow::Result<usize> {
    let located = tokio::select! {
        _ = cancel.cancelled() => return Err(anyhow::Error::new(Cancelled)),
        l = find_peer(app, peer) => l,
    };
    let (ip, port) = match located {
        Located::Ready(at) => at,
        Located::PairingLost(lost) => return Err(anyhow::Error::new(lost)),
        Located::NotFound => anyhow::bail!("the device was not found"),
    };
    let client = Client::pinned(peer, ip, port)?;
    let emitter = app.clone();
    let mut last_emit = Instant::now() - Duration::from_secs(1);
    let result = client
        .send_files_cancellable(files, cancel.clone(), move |p| {
            // Binlerce küçük dosyada da saniyede en fazla beş olay; son bayt her zaman bildirilir.
            if last_emit.elapsed() < Duration::from_millis(200) && p.total_sent < p.total_size {
                return;
            }
            last_emit = Instant::now();
            let mut view = target.clone();
            for (key, value) in [
                ("fileName", json!(p.file_name)),
                ("fileIndex", json!(p.file_index)),
                ("fileCount", json!(p.file_count)),
                ("fileSent", json!(p.file_sent)),
                ("fileSize", json!(p.file_size)),
                ("totalSent", json!(p.total_sent)),
                ("totalSize", json!(p.total_size)),
            ] {
                view[key] = value;
            }
            *emitter.state::<AppState>().send_view.lock().unwrap() = Some(view.clone());
            let _ = emitter.emit("send-progress", view);
        })
        .await;
    if result.as_ref().is_err_and(|e| pairing_lost(e).is_some()) {
        app.state::<AppState>().core.set_needs_pairing(&peer.id, true);
    }
    Ok(result?.files.len())
}

#[tauri::command]
async fn send_clipboard(
    app: AppHandle,
    state: tauri::State<'_, AppState>,
    device_id: String,
    text: String,
) -> Result<(), String> {
    let lang = state.language();
    let text = text.trim();
    if text.is_empty() {
        return Err(tr(lang, "Nothing to send", "Gönderilecek metin yok").to_string());
    }
    if text.chars().count() > MAX_SEND_CHARS {
        return Err(tr(lang, "The text is too long", "Metin çok uzun").to_string());
    }
    let peer = state
        .core
        .peers
        .get(&device_id)
        .ok_or_else(|| tr(lang, "Device is not paired", "Cihaz eşleşmemiş").to_string())?;
    connect(&app, &peer)
        .await?
        .send_clipboard(text)
        .await
        .map_err(|e| localize_error(lang, &format!("{e:#}")))
}

/// Panodaki metni döndürür; arayüzdeki "Yapıştır" düğmesi içindir. Boş ya da okunamıyorsa None.
#[tauri::command]
fn read_clipboard(app: AppHandle) -> Option<String> {
    use tauri_plugin_clipboard_manager::ClipboardExt;
    let text = app.clipboard().read_text().ok()?;
    if text.trim().is_empty() {
        return None;
    }
    Some(text.chars().take(MAX_INPUT_CHARS).collect())
}

#[tauri::command]
async fn choose_files(app: AppHandle) -> Option<Vec<String>> {
    use tauri_plugin_dialog::DialogExt;
    let (tx, rx) = oneshot::channel();
    app.dialog().file().pick_files(move |paths| {
        let _ = tx.send(paths);
    });
    let picked = rx.await.ok().flatten()?;
    Some(
        picked
            .into_iter()
            .filter_map(|p| p.into_path().ok())
            .map(|p| p.to_string_lossy().to_string())
            .collect(),
    )
}

/// Sürüklenen yollardan yalnız dosyaları bırakır; klasör gönderilemez.
#[tauri::command]
async fn only_files(paths: Vec<String>) -> Vec<String> {
    paths.into_iter().filter(|p| Path::new(p).is_file()).collect()
}

#[tauri::command]
async fn choose_download_dir(app: AppHandle) -> Option<String> {
    use tauri_plugin_dialog::DialogExt;
    let (tx, rx) = oneshot::channel();
    app.dialog().file().pick_folder(move |path| {
        let _ = tx.send(path);
    });
    rx.await
        .ok()
        .flatten()
        .and_then(|p| p.into_path().ok())
        .map(|p| p.to_string_lossy().to_string())
}

#[tauri::command]
async fn open_download_dir_cmd(app: AppHandle) -> Result<(), String> {
    open_download_dir(&app);
    Ok(())
}

/// Yalnızca indirme klasörü ve onun alt klasörleri açılabilir; arayüzden gelen başka bir yol
/// (betik enjeksiyonuyla örneğin `C:\Windows`) reddedilir.
#[tauri::command]
async fn open_path(app: AppHandle, path: String) -> Result<(), String> {
    use tauri_plugin_opener::OpenerExt;
    let state = app.state::<AppState>();
    let lang = state.language();
    let refused = || {
        tr(
            lang,
            "Only folders inside the download folder can be opened",
            "Yalnızca indirme klasörünün içindeki klasörler açılabilir",
        )
        .to_string()
    };
    let download_dir = state.core.settings.get().download_dir;
    let base = std::fs::canonicalize(&download_dir).map_err(|_| refused())?;
    let target = std::fs::canonicalize(&path).map_err(|_| refused())?;
    if !target.starts_with(&base) {
        return Err(refused());
    }
    // `canonicalize` Windows'ta `\\?\` öneki ekler; kabuk bu biçimi her zaman açmaz.
    let target = target.to_string_lossy();
    let target = target.strip_prefix(r"\\?\").unwrap_or(&target).to_string();
    app.opener()
        .open_path(target, None::<&str>)
        .map_err(|e| e.to_string())
}

/// Web adresini varsayılan tarayıcıda açar. Yalnızca bildirim bandına sunulan biçimdeki
/// `http(s)` adresleri kabul edilir; `file:` ya da `javascript:` gibi şemalar reddedilir.
#[tauri::command]
async fn open_url(app: AppHandle, url: String) -> Result<(), String> {
    use tauri_plugin_opener::OpenerExt;
    if first_link(&url) != Some(url.as_str()) {
        return Err(tr(
            app.state::<AppState>().language(),
            "This is not a web link",
            "Bu bir web bağlantısı değil",
        )
        .to_string());
    }
    app.opener()
        .open_url(url, None::<&str>)
        .map_err(|e| e.to_string())
}

#[tauri::command]
async fn set_announce(state: tauri::State<'_, AppState>, on: bool) -> Result<(), String> {
    state.announcing.store(on, Ordering::Relaxed);
    let discovery = state.discovery();
    discovery.set_announce(on);
    if on {
        discovery.announce_now().await;
        state.monitor_wake.notify_one();
    }
    Ok(())
}

#[tauri::command]
fn take_initial_tab(state: tauri::State<'_, AppState>) -> Option<String> {
    state.pending_tab.lock().unwrap().take()
}

#[tauri::command]
fn band_ready(state: tauri::State<'_, AppState>) -> Option<Value> {
    state.band.lock().unwrap().current().cloned()
}

#[tauri::command]
async fn band_result(
    state: tauri::State<'_, AppState>,
    request_id: String,
    value: bool,
) -> Result<(), String> {
    if let Some(tx) = state.pending_accepts.lock().unwrap().remove(&request_id) {
        let _ = tx.send(value);
        Ok(())
    } else {
        Err(tr(state.language(), "The request timed out", "İstek zaman aşımına uğradı").into())
    }
}

/// `seq` numaralı band kapandı: sırada bekleyen varsa gösterilir, yoksa pencere kapatılır
/// (gizli kalan pencere WebView sürecini tepside çalıştırmaya devam ettirir).
#[tauri::command]
async fn hide_band(app: AppHandle, seq: u64) {
    let next = app.state::<AppState>().band.lock().unwrap().close(seq);
    next_band(&app, next);
}

/// Bandın yüksekliğini içeriğine uydurur; uzun metinlerde düğmeler kesilmesin.
#[tauri::command]
async fn band_fit(app: AppHandle, height: f64) {
    fit_band(&app, height);
}

#[tauri::command]
async fn quit_app(app: AppHandle) {
    exit_app(&app);
}

// ---------- Windows Güvenlik Duvarı ----------
//
// Telefonun bilgisayara bağlanabilmesi için bu programa gelen bağlantı izni gerekir.
// Windows ilk açılışta sorar; kullanıcı "İptal" derse telefon bilgisayarı göremez.
// Burada durum okunur ve tek tıkla (yönetici onayıyla) izin eklenebilir.

#[derive(serde::Deserialize)]
struct FirewallProbe {
    allowed: bool,
    rules: u32,
    networks: String,
    /// Bağlı ağlardan biri "Ortak ağ" (Public): uygulama bilinçli olarak orada dinlemez.
    #[serde(default)]
    public: bool,
}

#[derive(Serialize, Clone)]
#[serde(rename_all = "camelCase")]
pub struct FirewallView {
    pub allowed: bool,
    pub detail: String,
    pub public_network: bool,
}

const CREATE_NO_WINDOW: u32 = 0x0800_0000;

/// Listeme değerleri (Inbound/Allow/Enabled) dil bağımsız olduğu için metin etiketlerine güvenilmez.
/// Engelleme kuralı izin kuralından üstündür; Windows'un sorusuna "İptal" denince böyle bir kural oluşur.
const FIREWALL_PROBE: &str = r#"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8;
$exe = {exe};
$on = @(Get-NetFirewallProfile -ErrorAction SilentlyContinue | Where-Object { "$($_.Enabled)" -eq 'True' });
$cats = @(Get-NetConnectionProfile -ErrorAction SilentlyContinue | ForEach-Object { "$($_.NetworkCategory)" } | Select-Object -Unique);
$rules = @(Get-NetFirewallApplicationFilter -Program $exe -ErrorAction SilentlyContinue | Get-NetFirewallRule -ErrorAction SilentlyContinue | Where-Object { "$($_.Direction)" -eq 'Inbound' -and "$($_.Action)" -eq 'Allow' -and "$($_.Enabled)" -eq 'True' });
$profiles = @($rules | ForEach-Object { "$($_.Profile)" } | Select-Object -Unique);
$missing = @($cats | Where-Object { $c = $_; -not ($profiles | Where-Object { $_ -match 'Any' -or $_ -match $c }) });
$blocks = @(Get-NetFirewallApplicationFilter -Program $exe -ErrorAction SilentlyContinue | Get-NetFirewallRule -ErrorAction SilentlyContinue | Where-Object { "$($_.Direction)" -eq 'Inbound' -and "$($_.Action)" -eq 'Block' -and "$($_.Enabled)" -eq 'True' } | ForEach-Object { "$($_.Profile)" });
$blocked = @($cats | Where-Object { $c = $_; $blocks | Where-Object { $_ -match 'Any' -or $_ -match $c } });
$ok = ($on.Count -eq 0) -or ($rules.Count -gt 0 -and $missing.Count -eq 0 -and $blocked.Count -eq 0);
$public = [bool](@($cats | Where-Object { $_ -match 'Public' }).Count -gt 0);
[pscustomobject]@{ allowed = [bool]$ok; rules = $rules.Count; networks = ($cats -join ', '); public = $public } | ConvertTo-Json -Compress
"#;

/// Yönetici onayı (UAC) ile "Ekosistem" adında gelen bağlantı izni ekler. Kural yalnızca
/// Özel (Private) ve Etki Alanı (Domain) ağlarına açılır: kafe/havaalanı gibi Ortak (Public)
/// ağlarda uygulama dışarıdan erişilemez. Bu programı o ağlarda engelleyen kurallar izni
/// etkisiz bırakacağı için kaldırılır; başka hiçbir kurala dokunulmaz.
const FIREWALL_FIX: &str = r#"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8;
$exe = {exe};
try {
  $inner = '$exe = ''' + $exe.Replace("'", "''") + '''
Get-NetFirewallApplicationFilter -Program $exe -ErrorAction SilentlyContinue | Get-NetFirewallRule -ErrorAction SilentlyContinue | Where-Object { "$($_.Direction)" -eq "Inbound" -and "$($_.Action)" -eq "Block" -and "$($_.Profile)" -ne "Public" } | Remove-NetFirewallRule -ErrorAction SilentlyContinue
New-NetFirewallRule -DisplayName "Ekosistem" -Direction Inbound -Action Allow -Program $exe -Profile Private,Domain -ErrorAction Stop | Out-Null';
  $encoded = [Convert]::ToBase64String([System.Text.Encoding]::Unicode.GetBytes($inner));
  $p = Start-Process -FilePath 'powershell.exe' -ArgumentList @('-NoProfile', '-NonInteractive', '-ExecutionPolicy', 'Bypass', '-EncodedCommand', $encoded) -Verb RunAs -Wait -PassThru -WindowStyle Hidden -ErrorAction Stop
  exit $p.ExitCode
} catch { [Console]::Error.WriteLine($_.Exception.Message); exit 1 }
"#;

fn run_powershell(script: &str) -> std::io::Result<std::process::Output> {
    use std::os::windows::process::CommandExt;
    std::process::Command::new("powershell.exe")
        .args([
            "-NoProfile",
            "-NonInteractive",
            "-ExecutionPolicy",
            "Bypass",
            "-EncodedCommand",
            &encode_command(script),
        ])
        .creation_flags(CREATE_NO_WINDOW)
        .output()
}

/// Sayfa açılışında bekletilen paylaşım dosyalarını verir ve `share-paths` olayının dinlendiğini
/// işaretler. Olay dinleyicisi kaydedildikten sonra çağrılmalıdır; aradaki dosyalar iki yoldan da
/// gelirse arayüz tekrarı atar.
#[tauri::command]
fn take_initial_paths(state: tauri::State<'_, AppState>) -> Vec<String> {
    state.main_ready.store(true, Ordering::Relaxed);
    std::mem::take(&mut *state.pending_paths.lock().unwrap())
}

/// PowerShell `-EncodedCommand` beklediği UTF-16LE + Base64 biçimi (tırnak sorunlarını ortadan kaldırır).
fn encode_command(script: &str) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let bytes: Vec<u8> = script.encode_utf16().flat_map(|u| u.to_le_bytes()).collect();
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for chunk in bytes.chunks(3) {
        let b = [chunk[0], *chunk.get(1).unwrap_or(&0), *chunk.get(2).unwrap_or(&0)];
        let n = ((b[0] as u32) << 16) | ((b[1] as u32) << 8) | b[2] as u32;
        out.push(TABLE[(n >> 18) as usize & 63] as char);
        out.push(TABLE[(n >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 { TABLE[(n >> 6) as usize & 63] as char } else { '=' });
        out.push(if chunk.len() > 2 { TABLE[n as usize & 63] as char } else { '=' });
    }
    out
}

fn firewall_script(template: &str) -> Result<String, String> {
    let exe = std::env::current_exe().map_err(|e| format!("could not read the program path: {e}"))?;
    let quoted = format!("'{}'", exe.to_string_lossy().replace('\'', "''"));
    Ok(template.replace("{exe}", &quoted))
}

#[tauri::command]
async fn firewall_status(state: tauri::State<'_, AppState>) -> Result<FirewallView, String> {
    let lang = state.language();
    let script = firewall_script(FIREWALL_PROBE)?;
    let out = tauri::async_runtime::spawn_blocking(move || run_powershell(&script))
        .await
        .map_err(|e| e.to_string())?
        .map_err(|e| e.to_string())?;
    let probe: FirewallProbe = serde_json::from_slice(&out.stdout).map_err(|_| {
        format!(
            "{}: {}", tr(lang, "Could not read the firewall response", "Güvenlik duvarı yanıtı okunamadı"),
            String::from_utf8_lossy(&out.stderr).trim()
        )
    })?;
    Ok(FirewallView {
        allowed: probe.allowed,
        detail: tr(
            lang,
            "{rules} firewall rules · network: {network}",
            "{rules} izin kuralı · ağ: {network}",
        )
        .replace("{rules}", &probe.rules.to_string())
        .replace(
            "{network}",
            if probe.networks.is_empty() { tr(lang, "unknown", "bilinmiyor") } else { &probe.networks },
        ),
        public_network: probe.public,
    })
}

#[tauri::command]
async fn firewall_fix(state: tauri::State<'_, AppState>) -> Result<FirewallView, String> {
    let script = firewall_script(FIREWALL_FIX)?;
    let out = tauri::async_runtime::spawn_blocking(move || run_powershell(&script))
        .await
        .map_err(|e| e.to_string())?
        .map_err(|e| e.to_string())?;
    if !out.status.success() {
        let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
        let lang = state.language();
        return Err(if err.is_empty() {
            tr(lang, "Could not add the permission (administrator approval was not given).", "İzin eklenemedi (yönetici onayı verilmedi).").to_string()
        } else {
            format!("{}: {err}", tr(lang, "Could not add the permission", "İzin eklenemedi"))
        });
    }
    firewall_status(state).await
}

#[cfg(test)]
mod tests {
    use std::path::Path;

    #[test]
    fn encoded_command_is_utf16le_base64() {
        // Her karakter iki bayt (düşük anlamlı önce): "a" = 61 00.
        assert_eq!(super::encode_command("a"), "YQA=");
        assert_eq!(super::encode_command("ab"), "YQBiAA==");
        assert_eq!(super::encode_command("abc"), "YQBiAGMA");
    }

    #[test]
    fn share_args_take_the_flag_and_existing_files_only() {
        let exe = std::env::current_exe().unwrap();
        let exe = exe.to_string_lossy().into_owned();
        // Göreli yol `cwd`'ye göre çözülür: programın kendi adı geçerli bir dosyadır.
        let dir = Path::new(&exe).parent().unwrap();
        let name = Path::new(&exe).file_name().unwrap().to_string_lossy().into_owned();
        let dir = dir.to_string_lossy().into_owned();

        let (send, paths) = super::parse_share_args(["--send", exe.as_str()], Path::new(&dir));
        assert!(send);
        assert_eq!(paths, vec![exe.clone()]);

        // "Gönder" kısayolu bayraksız, yalnızca yolları verir; bilinmeyen bağımsız değişkenler
        // ve klasörler yoksayılır.
        let (send, paths) = super::parse_share_args([exe.as_str(), name.as_str(), "--autostart", dir.as_str()], Path::new(&dir));
        assert!(!send);
        assert_eq!(paths, vec![exe.clone(), exe.clone()]);

        let (send, paths) = super::parse_share_args(["--autostart"], Path::new(&dir));
        assert!(!send);
        assert!(paths.is_empty());
    }

    #[test]
    fn finds_the_first_web_link_and_strips_sentence_punctuation() {
        assert_eq!(super::first_link("https://example.com/a?b=1"), Some("https://example.com/a?b=1"));
        assert_eq!(super::first_link("Read this: https://example.com/page."), Some("https://example.com/page"));
        assert_eq!(super::first_link("Title\nhttps://example.com/x)"), Some("https://example.com/x"));
        assert_eq!(super::first_link("(see <https://a.b/c>)"), Some("https://a.b/c"));
        // Açılış parantezi varsa kapanış parantezi adresin parçasıdır (Vikipedi'de olduğu gibi).
        assert_eq!(
            super::first_link("https://en.wikipedia.org/wiki/A_(b)"),
            Some("https://en.wikipedia.org/wiki/A_(b)")
        );
        assert_eq!(super::first_link("first http://a.b then https://c.d"), Some("http://a.b"));
        assert_eq!(super::first_link("HTTPS://EXAMPLE.COM/Path"), Some("HTTPS://EXAMPLE.COM/Path"));
    }

    #[test]
    fn ignores_everything_that_is_not_a_web_link() {
        for text in [
            "",
            "   ",
            "javascript:alert(1)",
            "file:///C:/Windows",
            "www.example.com",
            "http://",
            "https:///path",
            "see ftp://a.b/x",
        ] {
            assert_eq!(super::first_link(text), None, "{text:?}");
        }
        let long = format!("https://example.com/{}", "a".repeat(2100));
        assert_eq!(super::first_link(&long), None);
    }

    #[test]
    fn clipboard_preview_is_one_short_line() {
        assert_eq!(super::clipboard_preview("  hello\n\nworld  "), "hello world");
        assert_eq!(super::clipboard_preview("").chars().count(), 0);
        let long = super::clipboard_preview(&"a b ".repeat(200));
        assert!(long.ends_with('…'));
        assert!(long.chars().count() <= 121);
    }
}

// ---- güncelleme (tauri-plugin-updater: GitHub Releases'teki latest.json'i imzayla doğrular) ----

#[derive(serde::Serialize)]
pub struct UpdateInfo {
    pub version: String,
    pub notes: String,
}

/// Yeni sürüm varsa sürüm ve notlarını döner; yoksa null.
#[tauri::command]
async fn check_update(app: AppHandle, state: tauri::State<'_, AppState>) -> Result<Option<UpdateInfo>, String> {
    let lang = state.language();
    let update = app
        .updater_builder()
        .build()
        .map_err(|e| localize_error(lang, &e.to_string()))?
        .check()
        .await
        .map_err(|e| localize_error(lang, &e.to_string()))?;
    Ok(update.map(|u| UpdateInfo {
        version: u.version.clone(),
        notes: u.body.clone().unwrap_or_default(),
    }))
}

/// İndirir ve kurar; ilerleme `update-progress` olayıyla arayüze akar. Windows'ta kurulum
/// bittiğinde kurulum dosyası uygulamayı yeniden başlatır; bu komut geri dönmeyebilir.
#[tauri::command]
async fn install_update(app: AppHandle, state: tauri::State<'_, AppState>) -> Result<(), String> {
    let lang = state.language();
    let update = app
        .updater_builder()
        .build()
        .map_err(|e| localize_error(lang, &e.to_string()))?
        .check()
        .await
        .map_err(|e| localize_error(lang, &e.to_string()))?
        .ok_or_else(|| tr(lang, "No update available", "Yüklenecek güncelleme yok").to_string())?;
    let downloaded = Arc::new(AtomicU64::new(0));
    let emitter = app.clone();
    let finisher = app.clone();
    update
        .download_and_install(
            move |chunk, total| {
                let done = downloaded.fetch_add(chunk as u64, Ordering::SeqCst) + chunk as u64;
                if let Some(total) = total.filter(|t| *t > 0) {
                    let _ = emitter.emit("update-progress", done as f64 / total as f64);
                }
            },
            move || {
                let _ = finisher.emit("update-progress", 1.0);
            },
        )
        .await
        .map_err(|e| localize_error(lang, &e.to_string()))?;
    Ok(())
}

pub fn run() {
    let app = tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, args, cwd| {
            // Çalışan örnek Gezgin'den açılmış olabilir: `args` programın kendi adıyla başlar.
            let (send, paths) = parse_share_args(args.iter().skip(1), Path::new(&cwd));
            if send || !paths.is_empty() {
                share_paths(app, paths);
            } else {
                show_main(app, "send");
            }
        }))
        .plugin(tauri_plugin_autostart::init(
            tauri_plugin_autostart::MacosLauncher::LaunchAgent,
            Some(vec!["--autostart"]),
        ))
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_clipboard_manager::init())
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_updater::Builder::new().build())
        .invoke_handler(tauri::generate_handler![
            check_update,
            install_update,
            get_settings,
            set_settings,
            list_devices,
            start_pair,
            complete_pair,
            confirm_pair,
            finish_pair,
            unpair,
            rename_peer,
            add_static_address,
            remove_static_address,
            send_files,
            cancel_send,
            send_clipboard,
            choose_files,
            only_files,
            choose_download_dir,
            open_download_dir_cmd,
            open_path,
            open_url,
            read_clipboard,
            set_announce,
            take_initial_tab,
            take_initial_paths,
            band_ready,
            band_fit,
            current_send,
            band_result,
            hide_band,
            quit_app,
            firewall_status,
            firewall_fix,
        ])
        .setup(|app| {
            let handle = app.handle().clone();
            let data_dir = app.path().app_data_dir()?;
            std::fs::create_dir_all(&data_dir)?;
            init_logging(&data_dir);
            log::info!("Ekosistem {} başlıyor", env!("CARGO_PKG_VERSION"));

            let default_downloads = dirs::download_dir()
                .unwrap_or_else(|| data_dir.clone())
                .join("Ekosistem");
            let identity = Identity::load_or_create(&data_dir, &default_name())?;
            let certificate_renewed = identity.regenerated;
            let peers = PeerStore::load(&data_dir)?;
            let settings = Settings::load(&data_dir, &default_downloads)?;
            let autostart = settings.get().autostart;
            let language = settings.get().language();
            let bridge = Arc::new(UiBridge {
                app: handle.clone(),
            });
            let core = Arc::new(Core::new(identity, peers, settings, bridge));
            let (listener, port) = tauri::async_runtime::block_on(bind_listener(
                ekosistem_core::protocol::DEFAULT_PORT,
                true,
            ))?;
            log::info!("HTTPS sunucusu {port} kapısında");

            let (shutdown_tx, shutdown_rx) = oneshot::channel::<()>();
            {
                let core = core.clone();
                tauri::async_runtime::spawn(async move {
                    let _ = core.cleanup_part_files().await;
                    if let Err(e) = serve(core, listener, async move {
                        let _ = shutdown_rx.await;
                    })
                    .await
                    {
                        log::error!("sunucu durdu: {e:#}");
                    }
                });
            }

            let (discovery, rx) = tauri::async_runtime::block_on(async {
                Discovery::start(
                    &core.identity,
                    &core.display_name(),
                    port,
                    ekosistem_core::protocol::DEFAULT_UDP_PORT,
                )
            })?;
            app.manage(AppState {
                data_dir,
                port,
                core,
                discovery: RwLock::new(discovery),
                announcing: AtomicBool::new(false),
                devices: Mutex::new(DeviceTable::default()),
                monitor_wake: tokio::sync::Notify::new(),
                pending_accepts: Mutex::new(HashMap::new()),
                pending_pairings: Mutex::new(HashMap::new()),
                band: Mutex::new(band::BandQueue::default()),
                pending_tab: Mutex::new(None),
                shutdown_tx: Mutex::new(Some(shutdown_tx)),
                exiting: AtomicBool::new(false),
                current_send: Mutex::new(None),
                send_view: Mutex::new(None),
                pending_paths: Mutex::new(Vec::new()),
                main_ready: AtomicBool::new(false),
            });
            spawn_discovery_loop(handle.clone(), rx);
            spawn_monitor(handle.clone());
            if certificate_renewed {
                // Eski parmak izi geçersiz: bütün eşleşmeler karşı tarafta reddedilir.
                show_band(
                    &handle,
                    json!({
                        "mode": "error",
                        "message": tr(
                            language,
                            "The device certificate was renewed; pair your devices again.",
                            "Cihaz sertifikası yenilendi; cihazlarınızı yeniden eşleştirin."
                        ),
                    }),
                );
            }
            build_tray(app)?;
            #[cfg(windows)]
            apply_explorer_menu(&handle);

            use tauri_plugin_autostart::ManagerExt;
            if autostart {
                if let Err(e) = handle.autolaunch().enable() {
                    log::warn!("otomatik başlangıç etkinleştirilemedi: {e}");
                }
            }

            // Gezgin'den "Ekosistem ile gönder" / "Gönder" ile açıldıysa dosyalar gönderme ekranına
            // konur; oturum açılışında sessizce başlatıldıysa pencere açılmaz.
            let started_by_login = std::env::args().any(|a| a == "--autostart");
            let cwd = std::env::current_dir().unwrap_or_else(|_| PathBuf::from("."));
            let (send, paths) = parse_share_args(std::env::args_os().skip(1), &cwd);
            if send || !paths.is_empty() {
                share_paths(&handle, paths);
            } else if !started_by_login {
                show_main(&handle, "send");
            }
            Ok(())
        })
        .build(tauri::generate_context!())
        .expect("Ekosistem başlatılamadı");
    app.run(|app, event| match event {
        tauri::RunEvent::ExitRequested { api, code, .. } => {
            let state = app.state::<AppState>();
            if code.is_none() && !state.exiting.load(Ordering::Relaxed) {
                api.prevent_exit();
            }
        }
        tauri::RunEvent::WindowEvent { label, event, .. } => {
            if label == "band" {
                windows::on_band_event(app, &event);
            }
            if label == "main" {
                if let tauri::WindowEvent::Destroyed = event {
                    let state = app.state::<AppState>();
                    state.announcing.store(false, Ordering::Relaxed);
                    state.discovery().set_announce(false);
                    // Yeni pencere açılınca sayfa yeniden dinlemeye başlayana dek beklet.
                    state.main_ready.store(false, Ordering::Relaxed);
                }
            }
        }
        _ => {}
    });
}
