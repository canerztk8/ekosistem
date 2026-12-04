//! Ekosistem tepsi uygulaması: sunucuyu ve keşfi başlatır, tepsi menüsünü ve pencereleri yönetir.
//!
//! Kullanıcıya gösterilen metinler İngilizce (varsayılan) ya da Türkçe; seçim ayarlarda saklanır.

use ekosistem_core::client::OutgoingFile;
use ekosistem_core::{
    bind_listener, serve, CancelFlag, Cancelled, Client, Core, Device, Discovery,
    DiscoveryEvent, FileDesc, Identity, Pairing, Peer, PeerStore, ReceivedFile, Settings,
    UiHooks,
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

mod i18n;
mod windows;
#[cfg(windows)]
mod explorer;
use i18n::{localize_error, tr};
use windows::{show_band, show_main};

/// Keşfedilen bir cihazın son bilinen durumu.
#[derive(Clone, Debug)]
pub struct DeviceEntry {
    pub device: Device,
    pub last_seen: Instant,
}

pub struct AppState {
    pub data_dir: PathBuf,
    pub core: Arc<Core>,
    /// HTTPS sunucusunun gerçek kapısı.
    pub port: u16,
    pub discovery: RwLock<Arc<Discovery>>,
    /// Seçici ekran açıkken duyurma açık olur; keşif yeniden başlarken korunur.
    pub announcing: AtomicBool,
    pub devices: Mutex<HashMap<String, DeviceEntry>>,
    pub pending_accepts: Mutex<HashMap<String, oneshot::Sender<bool>>>,
    /// Doğrulama kodu gösterilmiş, kullanıcı onayı beklenen eşleşmeler (cihaz kimliğine göre).
    pub pending_pairings: Mutex<HashMap<String, Pairing>>,
    pub last_band: Mutex<Option<Value>>,
    pub pending_tab: Mutex<Option<String>>,
    pub shutdown_tx: Mutex<Option<oneshot::Sender<()>>>,
    pub exiting: AtomicBool,
    /// Sürmekte olan gönderim; iptal düğmesi bu bayrağı kaldırır.
    pub current_send: Mutex<Option<CancelFlag>>,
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

    pub fn language(&self) -> &'static str {
        self.core.settings.get().language()
    }
}

/// Çekirdek sunucunun arayüze bağlandığı yer.
struct UiBridge {
    app: AppHandle,
}

impl UiHooks for UiBridge {
    fn on_pair_request(&self, peer_name: &str, pin: &str) {
        show_band(
            &self.app,
            json!({ "mode": "pairShow", "peerName": peer_name, "pin": pin }),
        );
    }

    /// Eşleşme doğrulama kodu banda yazılır; kullanıcı Evet/Hayır ile yanıt verir. Sunucu
    /// tarafı 20 saniyede vazgeçer; burada da cevap gelmezse bekleyen kayıt temizlenir.
    fn confirm_pair<'a>(&'a self, peer_name: &'a str, code: &'a str) -> BoxFuture<'a, bool> {
        Box::pin(async move {
            let (tx, rx) = oneshot::channel();
            let state = self.app.state::<AppState>();
            let request_id = uuid::Uuid::new_v4().simple().to_string();
            state
                .pending_accepts
                .lock()
                .unwrap()
                .insert(request_id.clone(), tx);
            show_band(
                &self.app,
                json!({ "mode": "pairVerify", "requestId": request_id, "peerName": peer_name, "code": code }),
            );
            let answered = tokio::time::timeout(Duration::from_secs(25), rx).await;
            if answered.is_err() {
                state.pending_accepts.lock().unwrap().remove(&request_id);
            }
            answered.ok().and_then(|r| r.ok()).unwrap_or(false)
        })
    }

    fn ask_accept<'a>(&'a self, peer_name: &'a str, files: &'a [FileDesc]) -> BoxFuture<'a, bool> {
        Box::pin(async move {
            let (tx, rx) = oneshot::channel();
            let request_id = uuid::Uuid::new_v4().simple().to_string();
            self.app
                .state::<AppState>()
                .pending_accepts
                .lock()
                .unwrap()
                .insert(request_id.clone(), tx);
            let list: Vec<Value> = files
                .iter()
                .map(|f| json!({ "name": f.name, "size": f.size }))
                .collect();
            show_band(
                &self.app,
                json!({
                    "mode": "accept",
                    "requestId": request_id,
                    "peerName": peer_name,
                    "files": list,
                }),
            );
            rx.await.unwrap_or(false)
        })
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

const ONLINE_WINDOW: Duration = Duration::from_secs(90);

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

/// Bağlantı için adresların tercih sırası: IPv4, sonra bağlantı yerel olmayan IPv6, en son
/// `fe80::` (bölge kimliği istediği için çoğu zaman ulaşılamaz).
fn addr_rank(a: &IpAddr) -> u8 {
    match a {
        IpAddr::V4(v4) if !v4.is_loopback() => 0,
        IpAddr::V6(v6) if !v6.is_loopback() && !v6.is_unicast_link_local() => 1,
        IpAddr::V6(_) => 2,
        _ => 3,
    }
}

/// Cihazın bağlanma adayları, en güvenilirinden başlayarak: önce güncel keşif kaydındaki
/// adresler, sonra elle eklenen adresler. mDNS bir cihazı birden fazla adresle bildirebilir
/// ve küme sırası rastgeledir; bu yüzden tek adres yerine sıralı liste döner.
fn candidates(state: &AppState, device_id: &str) -> Vec<(IpAddr, u16)> {
    let mut out: Vec<(IpAddr, u16)> = Vec::new();
    if let Some(entry) = state.devices.lock().unwrap().get(device_id) {
        if entry.last_seen.elapsed() < ONLINE_WINDOW {
            let mut addrs = entry.device.addrs.clone();
            addrs.sort_by_key(addr_rank);
            out.extend(addrs.into_iter().map(|a| (a, entry.device.port)));
        }
    }
    let statics = state.core.settings.get().static_addresses;
    out.extend(statics.iter().filter_map(|s| parse_addr(s)));
    out.dedup();
    out
}

/// Adayları sırayla dener; kimliği eşleşen ve yanıt veren ilk adresi döndürür.
async fn locate(state: &AppState, device_id: &str) -> Option<(IpAddr, u16)> {
    let me = state.core.identity.id.clone();
    let peer = state.core.peers.get(device_id);
    for (ip, port) in candidates(state, device_id) {
        let probe = match &peer {
            // Eşleşmiş cihazın sertifikası da doğrulanır; değişmişse bu adres kullanılmaz.
            Some(peer) => Client::pinned(peer, ip, port).ok(),
            None => Client::unpinned(ip, port).ok(),
        };
        let Some(probe) = probe else { continue };
        let answered = tokio::time::timeout(Duration::from_millis(2500), probe.info(&me))
            .await
            .ok()
            .and_then(|r| r.ok())
            .map(|info| info.id == device_id)
            .unwrap_or(false);
        if answered {
            return Some((ip, port));
        }
    }
    None
}

/// Arayüzde gösterilecek adres (aynı tercih sırasıyla).
fn preferred_addr(addrs: &[IpAddr]) -> Option<IpAddr> {
    addrs.iter().min_by_key(|a| addr_rank(a)).copied()
}

fn device_view(state: &AppState, peer: &Peer) -> DeviceView {
    let entry = state.devices.lock().unwrap().get(&peer.id).cloned();
    let online = entry
        .as_ref()
        .map(|e| e.last_seen.elapsed() < ONLINE_WINDOW)
        .unwrap_or(false);
    DeviceView {
        id: peer.id.clone(),
        name: peer.display_name().to_string(),
        reported_name: peer.name.clone(),
        platform: peer.platform.clone(),
        paired: true,
        online,
        addr: entry
            .as_ref()
            .and_then(|e| preferred_addr(&e.device.addrs))
            .map(|a| a.to_string()),
        port: entry.as_ref().map(|e| e.device.port),
        via_mdns: entry.as_ref().map(|e| e.device.via_mdns).unwrap_or(false),
    }
}

fn view_of(_state: &AppState, device: &Device, paired: bool) -> DeviceView {
    DeviceView {
        id: device.id.clone(),
        name: device.name.clone(),
        reported_name: device.name.clone(),
        platform: device.platform.clone(),
        paired,
        online: true,
        addr: preferred_addr(&device.addrs).map(|a| a.to_string()),
        port: Some(device.port),
        via_mdns: device.via_mdns,
    }
}

/// Keşif olaylarını cihaz tablosuna işler ve arayüze haber verir.
fn spawn_discovery_loop(app: AppHandle, mut rx: tokio::sync::mpsc::Receiver<DiscoveryEvent>) {
    tauri::async_runtime::spawn(async move {
        let mut last_emit = Instant::now() - Duration::from_secs(10);
        while let Some(event) = rx.recv().await {
            let state = app.state::<AppState>();
            match event {
                DiscoveryEvent::Found(device) => {
                    let known = {
                        let devices = state.devices.lock().unwrap();
                        devices
                            .get(&device.id)
                            .map(|e| e.device == device && e.last_seen.elapsed() < Duration::from_secs(3))
                            .unwrap_or(false)
                    };
                    state.devices.lock().unwrap().insert(
                        device.id.clone(),
                        DeviceEntry {
                            device,
                            last_seen: Instant::now(),
                        },
                    );
                    if !known && last_emit.elapsed() > Duration::from_millis(700) {
                        last_emit = Instant::now();
                        let _ = app.emit("devices-changed", ());
                    }
                }
                DiscoveryEvent::Lost(id) => {
                    state.devices.lock().unwrap().remove(&id);
                    let _ = app.emit("devices-changed", ());
                }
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

/// Sürmekte olan gönderimi iptal eder; gönderim yoksa false döner.
#[tauri::command]
fn cancel_send(state: tauri::State<'_, AppState>) -> bool {
    match state.current_send.lock().unwrap().take() {
        Some(flag) => {
            flag.cancel();
            true
        }
        None => false,
    }
}

#[tauri::command]
async fn list_devices(state: tauri::State<'_, AppState>) -> Result<Vec<DeviceView>, String> {
    // Elle eklenen adresler de yoklanır; cevap verenler tabloya eklenir.
    let statics = state.core.settings.get().static_addresses.clone();
    let me = state.core.identity.id.clone();
    let probes = statics.iter().map(|s| {
        let me = me.clone();
        async move {
            let (ip, port) = parse_addr(s)?;
            let client = Client::unpinned(ip, port).ok()?;
            let info = tokio::time::timeout(Duration::from_millis(2000), client.info(&me))
                .await
                .ok()?
                .ok()?;
            Some(Device {
                id: info.id,
                name: info.name,
                platform: info.platform,
                addrs: vec![ip],
                port,
                via_mdns: false,
            })
        }
    });
    let found: Vec<Device> = futures_util::future::join_all(probes)
        .await
        .into_iter()
        .flatten()
        .collect();
    {
        let mut devices = state.devices.lock().unwrap();
        for d in found {
            devices.insert(
                d.id.clone(),
                DeviceEntry {
                    device: d,
                    last_seen: Instant::now(),
                },
            );
        }
    }

    let peers = state.core.peers.list();
    let mut views: Vec<DeviceView> = peers.iter().map(|p| device_view(&state, p)).collect();
    let snapshot: Vec<DeviceEntry> = state.devices.lock().unwrap().values().cloned().collect();
    for entry in snapshot {
        if entry.last_seen.elapsed() > ONLINE_WINDOW {
            continue;
        }
        if views.iter().any(|v| v.id == entry.device.id) {
            continue;
        }
        views.push(view_of(&state, &entry.device, false));
    }
    views.sort_by(|a, b| b.online.cmp(&a.online).then(a.name.cmp(&b.name)));
    Ok(views)
}

#[tauri::command]
async fn start_pair(state: tauri::State<'_, AppState>, device_id: String) -> Result<(), String> {
    let lang = state.language();
    let (ip, port) = locate(&state, &device_id).await.ok_or(
        tr(lang, "Device not found. Make sure it is on and on the same Wi-Fi.", "Cihaz bulunamadı. Aynı Wi-Fi'te ve açık olduğundan emin olun."),
    )?;
    let client = Client::unpinned(ip, port).map_err(|e| localize_error(lang, &e.to_string()))?;
    client
        .pair_start(&state.core.identity)
        .await
        .map_err(|e| localize_error(lang, &format!("{e:#}")))
}

/// PIN gönderilir; iki ekranda da aynı olması gereken doğrulama kodu döner. Eşleşme,
/// kullanıcı kodu gördükten sonra [`confirm_pair`] ile tamamlanır.
#[tauri::command]
async fn complete_pair(
    state: tauri::State<'_, AppState>,
    device_id: String,
    pin: String,
) -> Result<String, String> {
    let lang = state.language();
    let (ip, port) = locate(&state, &device_id)
        .await
        .ok_or_else(|| tr(lang, "Device not found.", "Cihaz bulunamadı.").to_string())?;
    let client = Client::unpinned(ip, port).map_err(|e| localize_error(lang, &e.to_string()))?;
    let mut pairing = Pairing::generate().map_err(|e| localize_error(lang, &format!("{e:#}")))?;
    let code = client
        .pair(&state.core.identity, &pin, &mut pairing)
        .await
        .map_err(|e| format!("{}: {}", tr(lang, "Pairing failed", "Eşleşme başarısız"), localize_error(lang, &format!("{e:#}"))))?;
    // Aynı cihaz için yarım kalan eski deneme atılır; en fazla birkaç saniye yaşar.
    state
        .pending_pairings
        .lock()
        .unwrap()
        .retain(|k, _| k != &device_id);
    state.pending_pairings.lock().unwrap().insert(device_id, pairing);
    Ok(code)
}

/// Kullanıcı doğrulama kodunu onayladıktan sonra eşleşmeyi tamamlar.
#[tauri::command]
async fn confirm_pair(
    state: tauri::State<'_, AppState>,
    device_id: String,
) -> Result<DeviceView, String> {
    let lang = state.language();
    let pairing = state
        .pending_pairings
        .lock()
        .unwrap()
        .remove(&device_id)
        .ok_or_else(|| localize_error(lang, "pairing was not started"))?;
    let (ip, port) = locate(&state, &device_id)
        .await
        .ok_or_else(|| tr(lang, "Device not found.", "Cihaz bulunamadı.").to_string())?;
    let client = Client::unpinned(ip, port).map_err(|e| localize_error(lang, &e.to_string()))?;
    let peer = client
        .confirm_pair(&state.core.identity, pairing)
        .await
        .map_err(|e| format!("{}: {}", tr(lang, "Pairing failed", "Eşleşme başarısız"), localize_error(lang, &format!("{e:#}"))))?;
    state.core.peers.add(peer.clone()).map_err(|e| e.to_string())?;
    Ok(device_view(&state, &peer))
}

#[tauri::command]
async fn unpair(state: tauri::State<'_, AppState>, device_id: String) -> Result<(), String> {
    state.core.peers.remove(&device_id).map_err(|e| e.to_string())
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
    let (ip, port) = locate(&state, &device_id).await.ok_or(
        tr(lang, "Device not found. Make sure the app is open on the other device.", "Cihaz bulunamadı. Uygulamanın karşı cihazda açık olduğundan emin olun."),
    )?;
    let outgoing: Vec<OutgoingFile> = paths
        .iter()
        .map(|p| OutgoingFile::new(Path::new(p)))
        .collect();
    let client = Client::pinned(&peer, ip, port).map_err(|e| localize_error(lang, &e.to_string()))?;
    // Aynı anda tek gönderim: önceki bayrak hâlâ duruyorsa gönderim sürüyordur.
    {
        let current = state.current_send.lock().unwrap();
        if current.as_ref().is_some_and(|c| !c.is_cancelled()) {
            return Err(tr(lang, "A transfer is already in progress", "Devam eden bir gönderim var").to_string());
        }
    }
    let cancel = CancelFlag::default();
    *state.current_send.lock().unwrap() = Some(cancel.clone());

    let app_done = app.clone();
    let peer_name = peer.display_name().to_string();
    let device_id_done = device_id.clone();
    tauri::async_runtime::spawn(async move {
        let mut last_emit = Instant::now() - Duration::from_secs(1);
        let emitter = app.clone();
        let result = client
            .send_files_cancellable(&outgoing, cancel, move |p| {
                if last_emit.elapsed() > Duration::from_millis(200)
                    || p.file_sent == p.file_size
                {
                    last_emit = Instant::now();
                    let _ = emitter.emit(
                        "send-progress",
                        json!({
                            "deviceId": device_id,
                            "fileName": p.file_name,
                            "fileIndex": p.file_index,
                            "fileCount": p.file_count,
                            "fileSent": p.file_sent,
                            "fileSize": p.file_size,
                            "totalSent": p.total_sent,
                            "totalSize": p.total_size,
                        }),
                    );
                }
            })
            .await;
        let state = app_done.state::<AppState>();
        let lang = state.language();
        *state.current_send.lock().unwrap() = None;
        match result {
            Ok(summary) => {
                let _ = app_done.emit(
                    "send-done",
                    json!({ "deviceId": device_id_done, "ok": true }),
                );
                show_band(
                    &app_done,
                    json!({ "mode": "sent", "peerName": peer_name, "count": summary.files.len() }),
                );
            }
            Err(e) => {
                // İptal bir hata sayılmaz; yalnızca ana pencere durumu gösterir.
                let cancelled = e.downcast_ref::<Cancelled>().is_some();
                let message = if cancelled {
                    tr(lang, "Transfer cancelled", "Gönderim iptal edildi").to_string()
                } else {
                    localize_error(lang, &format!("{e:#}"))
                };
                if !cancelled {
                    log::warn!("gönderme başarısız: {message}");
                }
                let _ = app_done.emit(
                    "send-done",
                    json!({
                        "deviceId": device_id_done,
                        "ok": false,
                        "cancelled": cancelled,
                        "message": message,
                    }),
                );
                if !cancelled {
                    show_band(&app_done, json!({ "mode": "error", "message": message }));
                }
            }
        }
    });
    Ok(())
}

#[tauri::command]
async fn send_clipboard(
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
    let (ip, port) = locate(&state, &device_id)
        .await
        .ok_or_else(|| tr(lang, "Device not found", "Cihaz bulunamadı").to_string())?;
    Client::pinned(&peer, ip, port)
        .map_err(|e| localize_error(lang, &e.to_string()))?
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
    }
    Ok(())
}

#[tauri::command]
fn take_initial_tab(state: tauri::State<'_, AppState>) -> Option<String> {
    state.pending_tab.lock().unwrap().take()
}

#[tauri::command]
fn band_ready(app: AppHandle, state: tauri::State<'_, AppState>) {
    if let Some(payload) = state.last_band.lock().unwrap().clone() {
        if let Some(w) = app.get_webview_window("band") {
            let _ = w.emit("band", payload);
        }
    }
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

/// Bandı gizlemek yerine kapatır: gizli kalan pencere WebView sürecini tepside çalıştırmaya
/// devam ettirir. Kapatılan band bir sonraki bildirimde yeniden oluşturulur.
#[tauri::command]
async fn hide_band(app: AppHandle) {
    if let Some(w) = app.get_webview_window("band") {
        let _ = w.close();
    }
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
const FIREWALL_PROBE: &str = r#"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8;
$exe = {exe};
$on = @(Get-NetFirewallProfile -ErrorAction SilentlyContinue | Where-Object { "$($_.Enabled)" -eq 'True' });
$cats = @(Get-NetConnectionProfile -ErrorAction SilentlyContinue | ForEach-Object { "$($_.NetworkCategory)" } | Select-Object -Unique);
$rules = @(Get-NetFirewallApplicationFilter -Program $exe -ErrorAction SilentlyContinue | Get-NetFirewallRule -ErrorAction SilentlyContinue | Where-Object { "$($_.Direction)" -eq 'Inbound' -and "$($_.Action)" -eq 'Allow' -and "$($_.Enabled)" -eq 'True' });
$profiles = @($rules | ForEach-Object { "$($_.Profile)" } | Select-Object -Unique);
$missing = @($cats | Where-Object { $c = $_; -not ($profiles | Where-Object { $_ -match 'Any' -or $_ -match $c }) });
$ok = ($on.Count -eq 0) -or ($rules.Count -gt 0 -and $missing.Count -eq 0);
$public = [bool](@($cats | Where-Object { $_ -match 'Public' }).Count -gt 0);
[pscustomobject]@{ allowed = [bool]$ok; rules = $rules.Count; networks = ($cats -join ', '); public = $public } | ConvertTo-Json -Compress
"#;

/// Yönetici onayı (UAC) ile "Ekosistem" adında gelen bağlantı izni ekler. Kural yalnızca
/// Özel (Private) ve Etki Alanı (Domain) ağlarına açılır: kafe/havaalanı gibi Ortak (Public)
/// ağlarda uygulama dışarıdan erişilemez.
const FIREWALL_FIX: &str = r#"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8;
$exe = {exe};
try {
  Start-Process -FilePath 'netsh.exe' -ArgumentList @('advfirewall', 'firewall', 'add', 'rule', 'name=Ekosistem', 'dir=in', 'action=allow', ('program="' + $exe + '"'), 'enable=yes', 'profile=private,domain') -Verb RunAs -Wait -WindowStyle Hidden -ErrorAction Stop
  exit 0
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
            unpair,
            rename_peer,
            add_static_address,
            remove_static_address,
            send_files,
            cancel_send,
            send_clipboard,
            choose_files,
            choose_download_dir,
            open_download_dir_cmd,
            open_path,
            open_url,
            read_clipboard,
            set_announce,
            take_initial_tab,
            take_initial_paths,
            band_ready,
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
                devices: Mutex::new(HashMap::new()),
                pending_accepts: Mutex::new(HashMap::new()),
                pending_pairings: Mutex::new(HashMap::new()),
                last_band: Mutex::new(None),
                pending_tab: Mutex::new(None),
                shutdown_tx: Mutex::new(Some(shutdown_tx)),
                exiting: AtomicBool::new(false),
                current_send: Mutex::new(None),
                pending_paths: Mutex::new(Vec::new()),
                main_ready: AtomicBool::new(false),
            });
            spawn_discovery_loop(handle.clone(), rx);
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
            if label == "main" {
                if let tauri::WindowEvent::Destroyed = event {
                    let state = app.state::<AppState>();
                    state.discovery().set_announce(false);
                    // Yeni pencere açılınca sayfa yeniden dinlemeye başlayana dek beklet.
                    state.main_ready.store(false, Ordering::Relaxed);
                }
            }
        }
        _ => {}
    });
}
