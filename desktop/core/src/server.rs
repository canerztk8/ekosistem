//! HTTPS sunucu: keşif sonrası eşleşme ve dosya alma uç noktaları.

use crate::pairing::{self, Ephemeral, PairVerifyRequest};
use crate::protocol::*;
use crate::transfer::{part_path_for, receive_file, ReceivedFile};
use crate::{Identity, Peer, PeerStore, Settings};
use anyhow::Result;
use axum::extract::{ConnectInfo, DefaultBodyLimit, Extension, Path, Query, Request, State};
use axum::http::{header::AUTHORIZATION, header::CONTENT_LENGTH, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use axum_server::tls_rustls::RustlsAcceptor;
use futures_util::future::BoxFuture;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::future::Future;
use std::net::{IpAddr, SocketAddr};
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::net::TcpListener;

pub const PIN_TTL: Duration = Duration::from_secs(120);
/// Doğru PIN'den sonra kullanıcı iki ekranı karşılaştırana kadar geçebilecek süre.
pub const VERIFY_TTL: Duration = Duration::from_secs(120);
/// Kabul eden ekrandaki "kod aynı mı?" sorusunun süresi.
pub const CONFIRM_TIMEOUT: Duration = Duration::from_secs(20);
pub const ACCEPT_TIMEOUT: Duration = Duration::from_secs(15);
pub const STALE_TRANSFER: Duration = Duration::from_secs(3600);
pub const MAX_PENDING_PAIRS: usize = 3;
pub const MAX_FILES_PER_TRANSFER: usize = 2000;
/// Bu kadar hatalı PIN denemesinden sonra bekleyen tüm kodlar geçersiz sayılır (docs/PROTOCOL.md).
pub const MAX_FAILED_PINS: u32 = 5;
/// Bir IP adresinin 10 dakikada başlatabileceği eşleşme sayısı.
pub const MAX_PAIR_STARTS_PER_IP: usize = 3;
const PAIR_START_WINDOW: Duration = Duration::from_secs(600);

/// Arayüzün (tepsi uygulaması) sağlaması gereken geri çağırmalar.
pub trait UiHooks: Send + Sync + 'static {
    /// Bir cihaz eşleşmek istiyor; `pin` ekranda gösterilir.
    fn on_pair_request(&self, _peer_name: &str, _pin: &str) {}
    /// Doğrulama kodu ekranda gösterilir; kullanıcı iki ekrandaki kodun aynı olduğunu
    /// onaylarsa true döner. Varsayılan red: arayüz soruyu sormazsa eşleşme yapılmaz.
    fn confirm_pair<'a>(&'a self, _peer_name: &'a str, _code: &'a str) -> BoxFuture<'a, bool> {
        Box::pin(async move { false })
    }
    /// Onay gerektiren aktarımda kullanıcıya sorar.
    fn ask_accept<'a>(&'a self, _peer_name: &'a str, _files: &'a [FileDesc]) -> BoxFuture<'a, bool> {
        Box::pin(async move { true })
    }
    /// Aktarım tamamlandı.
    fn on_received(&self, _peer_name: &str, _files: &[ReceivedFile]) {}
    fn on_paired(&self, _peer: &Peer) {}
    fn on_clipboard(&self, _peer_name: &str, _text: &str) {}
}

#[derive(Clone, Debug)]
pub struct PendingPair {
    pub pin: String,
    pub peer_id: String,
    pub peer_name: String,
    pub platform: String,
    pub expires: Instant,
}

/// Doğru PIN girilmiş, kullanıcı henüz kodu doğrulamamış.
pub struct PendingVerify {
    pub peer_id: String,
    pub peer_name: String,
    pub platform: String,
    pub initiator_fp: String,
    pub acceptor_fp: String,
    pub ephemeral: Ephemeral,
    pub expires: Instant,
}

pub struct Transfer {
    pub id: String,
    pub peer: Peer,
    pub files: Vec<FileDesc>,
    pub received: HashMap<String, ReceivedFile>,
    pub created: Instant,
}

pub struct Core {
    pub identity: Identity,
    pub peers: PeerStore,
    pub settings: Settings,
    pub pending: Mutex<HashMap<String, PendingPair>>,
    pub verify: Mutex<HashMap<String, PendingVerify>>,
    pub transfers: Mutex<HashMap<String, Transfer>>,
    failed_pins: Mutex<(u32, Instant)>,
    pair_starts: Mutex<HashMap<IpAddr, Vec<Instant>>>,
    pub ui: Arc<dyn UiHooks>,
}

impl Core {
    pub fn new(
        identity: Identity,
        peers: PeerStore,
        settings: Settings,
        ui: Arc<dyn UiHooks>,
    ) -> Self {
        Self {
            identity,
            peers,
            settings,
            pending: Mutex::new(HashMap::new()),
            verify: Mutex::new(HashMap::new()),
            transfers: Mutex::new(HashMap::new()),
            failed_pins: Mutex::new((0, Instant::now())),
            pair_starts: Mutex::new(HashMap::new()),
            ui,
        }
    }

    pub fn download_dir(&self) -> PathBuf {
        PathBuf::from(&self.settings.get().download_dir)
    }

    /// Kullanıcının ayarladığı ad; yoksa kimliğin varsayılan adı.
    pub fn display_name(&self) -> String {
        self.settings
            .get()
            .device_name
            .filter(|n| !n.trim().is_empty())
            .unwrap_or_else(|| self.identity.name.clone())
    }

    /// Bir saat'ten eski aktarımları temizler.
    pub async fn purge_stale(&self) {
        let stale: Vec<Transfer> = {
            let mut transfers = self.transfers.lock().unwrap();
            let ids: Vec<String> = transfers
                .iter()
                .filter(|(_, t)| t.created.elapsed() > STALE_TRANSFER)
                .map(|(id, _)| id.clone())
                .collect();
            ids.iter()
                .filter_map(|id| transfers.remove(id))
                .collect()
        };
        for t in stale {
            for f in t.received.values() {
                let _ = tokio::fs::remove_file(part_path_for(&f.path)).await;
            }
        }
    }

    /// Başlangıçta yarım kalmış aktarım dosyalarını temizler. Uzantı uygulamaya özgüdür
    /// (`*.ekosistem-part`); böylece kullanıcı indirme klasörünü değiştirse bile tarayıcı
    /// gibi başka programların yarım dosyalarına dokunulmaz.
    pub async fn cleanup_part_files(&self) {
        let dir = self.download_dir();
        let Ok(mut rd) = tokio::fs::read_dir(&dir).await else {
            return;
        };
        while let Ok(Some(entry)) = rd.next_entry().await {
            let path = entry.path();
            let is_part = path
                .extension()
                .and_then(|e| e.to_str())
                .map(|e| e.eq_ignore_ascii_case(PART_EXT))
                .unwrap_or(false);
            if !is_part {
                continue;
            }
            let old = entry
                .metadata()
                .await
                .ok()
                .and_then(|m| m.modified().ok())
                .map(|t| t.elapsed().map(|d| d > STALE_TRANSFER).unwrap_or(true))
                .unwrap_or(true);
            if old {
                let _ = tokio::fs::remove_file(&path).await;
            }
        }
    }

    fn register_failed_pin(&self) {
        let mut guard = self.failed_pins.lock().unwrap();
        if guard.1.elapsed() > PIN_TTL {
            *guard = (0, Instant::now());
        }
        guard.0 += 1;
    }

    fn pair_blocked(&self) -> bool {
        let guard = self.failed_pins.lock().unwrap();
        guard.1.elapsed() <= Duration::from_secs(600) && guard.0 > MAX_FAILED_PINS
    }

    fn prune_pending(&self, pending: &mut HashMap<String, PendingPair>) {
        pending.retain(|_, p| p.expires > Instant::now());
    }

    /// Kaynak IP için eşleşme başlatma hızını denetler; izinliyse kaydı düşer.
    fn allow_pair_start(&self, ip: IpAddr) -> bool {
        let mut starts = self.pair_starts.lock().unwrap();
        let entry = starts.entry(ip).or_default();
        entry.retain(|t| t.elapsed() < PAIR_START_WINDOW);
        if entry.len() >= MAX_PAIR_STARTS_PER_IP {
            return false;
        }
        entry.push(Instant::now());
        true
    }
}

pub enum ApiError {
    BadRequest(String),
    /// Karşı taraf uygulaması eski; eşleşme protokolü v2 gerektirir.
    UpdateRequired(String),
    Unauthorized,
    NotFound,
    Declined,
    TooMany,
    /// İndirme klasöründe yeterli boş yer yok.
    InsufficientStorage(String),
    Internal(anyhow::Error),
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        let (status, code, message) = match self {
            ApiError::BadRequest(m) => (StatusCode::BAD_REQUEST, "badRequest", Some(m)),
            ApiError::UpdateRequired(m) => (StatusCode::BAD_REQUEST, "updateRequired", Some(m)),
            ApiError::Unauthorized => (StatusCode::UNAUTHORIZED, "unauthorized", None),
            ApiError::NotFound => (StatusCode::NOT_FOUND, "notFound", None),
            ApiError::Declined => (StatusCode::CONFLICT, "declined", None),
            ApiError::TooMany => (StatusCode::TOO_MANY_REQUESTS, "tooManyRequests", None),
            ApiError::InsufficientStorage(m) => {
                (StatusCode::INSUFFICIENT_STORAGE, "insufficientStorage", Some(m))
            }
            ApiError::Internal(e) => {
                log::error!("sunucu hatası: {e:#}");
                (StatusCode::INTERNAL_SERVER_ERROR, "internal", None)
            }
        };
        let body = match message {
            Some(m) => json!({ "error": code, "message": m }),
            None => json!({ "error": code }),
        };
        (status, Json(body)).into_response()
    }
}

impl From<anyhow::Error> for ApiError {
    fn from(e: anyhow::Error) -> Self {
        ApiError::Internal(e)
    }
}

impl From<std::io::Error> for ApiError {
    fn from(e: std::io::Error) -> Self {
        ApiError::Internal(e.into())
    }
}

pub fn router(core: Arc<Core>) -> Router {
    Router::new()
        .route("/v1/info", get(info))
        .route("/v1/health", get(health))
        .route("/v1/pair/start", post(pair_start))
        .route("/v1/pair", post(pair))
        .route("/v1/pair/verify", post(pair_verify))
        .route("/v1/transfer/prepare", post(prepare))
        // Dosya gövdesi akışla işlenir; boyutu Content-Length denetimiyle sınırlanır (aşağıda).
        .route(
            "/v1/transfer/{tid}/files/{fid}",
            axum::routing::put(put_file).layer(DefaultBodyLimit::disable()),
        )
        .route("/v1/transfer/{tid}/done", post(done))
        .route("/v1/transfer/{tid}/cancel", post(cancel))
        .route("/v1/clipboard", post(clipboard))
        // Kimliksiz uç noktalar dahil tüm JSON gövdesi belleğe alınır; sınır bunu kötüye
        // kullanarak bellek doldurulmasını (kimlik doğrulamasız) engeller.
        .layer(DefaultBodyLimit::max(MAX_JSON_BODY_BYTES))
        .layer(middleware::from_fn_with_state(core.clone(), auth))
        .with_state(core)
}

/// Yarım dosya uzantısı (`ad.ekosistem-part`).
pub const PART_EXT: &str = "ekosistem-part";

/// Tercih edilen kapı meşgulse sıradaki dokuzunu dener; olmazsa sistemden boş kapı ister.
pub async fn bind_listener(preferred: u16, everywhere: bool) -> std::io::Result<(TcpListener, u16)> {
    let addr = |p: u16| {
        if everywhere {
            SocketAddr::from(([0, 0, 0, 0], p))
        } else {
            SocketAddr::from(([127, 0, 0, 1], p))
        }
    };
    let mut last_err = None;
    for port in preferred..preferred.saturating_add(10) {
        match TcpListener::bind(addr(port)).await {
            Ok(l) => {
                let actual = l.local_addr()?.port();
                return Ok((l, actual));
            }
            Err(e) => last_err = Some(e),
        }
    }
    match TcpListener::bind(addr(0)).await {
        Ok(l) => {
            let port = l.local_addr()?.port();
            Ok((l, port))
        }
        Err(e) => Err(last_err.unwrap_or(e)),
    }
}

pub async fn serve(
    core: Arc<Core>,
    listener: TcpListener,
    shutdown: impl Future<Output = ()> + Send + 'static,
) -> Result<()> {
    let tls = core.identity.tls_server_config()?;
    let std_listener = listener.into_std()?;
    let handle = axum_server::Handle::new();
    let server = axum_server::from_tcp(std_listener)
        .acceptor(RustlsAcceptor::new(axum_server::tls_rustls::RustlsConfig::from_config(
            Arc::new(tls),
        )))
        .handle(handle.clone())
        .serve(router(core).into_make_service_with_connect_info::<SocketAddr>());
    tokio::spawn(async move {
        shutdown.await;
        handle.graceful_shutdown(None);
    });
    server.await?;
    Ok(())
}

async fn info(
    State(core): State<Arc<Core>>,
    Query(q): Query<HashMap<String, String>>,
) -> Json<InfoResponse> {
    let paired = q
        .get("peer")
        .map(|id| core.peers.get(id).is_some())
        .unwrap_or(false);
    Json(InfoResponse {
        id: core.identity.id.clone(),
        name: core.display_name(),
        platform: crate::PLATFORM.to_string(),
        version: PROTOCOL_VERSION,
        paired,
    })
}

async fn health() -> Json<Value> {
    Json(json!({ "ok": true }))
}

async fn pair_start(
    State(core): State<Arc<Core>>,
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    Json(req): Json<PairStartRequest>,
) -> Result<Json<Value>, ApiError> {
    validate_peer_fields(&req.id, &req.name, &req.platform)?;
    if core.pair_blocked() || !core.allow_pair_start(peer.ip()) {
        return Err(ApiError::TooMany);
    }
    let mut pending = core.pending.lock().unwrap();
    core.prune_pending(&mut pending);
    if pending.len() >= MAX_PENDING_PAIRS {
        return Err(ApiError::TooMany);
    }
    let pin = crate::util::new_pin();
    let entry = PendingPair {
        pin: pin.clone(),
        peer_id: req.id.clone(),
        peer_name: req.name.clone(),
        platform: req.platform.clone(),
        expires: Instant::now() + PIN_TTL,
    };
    pending.insert(pin.clone(), entry);
    drop(pending);
    core.ui.on_pair_request(&req.name, &pin);
    Ok(Json(json!({ "pinRequired": true })))
}

fn validate_peer_fields(id: &str, name: &str, platform: &str) -> Result<(), ApiError> {
    if id.trim().is_empty() || id.len() > 64 {
        return Err(ApiError::BadRequest("invalid id".into()));
    }
    if name.trim().is_empty() || name.chars().count() > 32 {
        return Err(ApiError::BadRequest("invalid name".into()));
    }
    if platform.trim().is_empty() || platform.len() > 16 {
        return Err(ApiError::BadRequest("invalid platform".into()));
    }
    Ok(())
}

/// Doğru PIN: sır verilmez, karşılıklı anlık anahtar değişimi başlar. Kullanıcı iki ekrandaki
/// kodu doğrulayınca `/v1/pair/verify` ile eşleşme tamamlanır.
async fn pair(
    State(core): State<Arc<Core>>,
    Json(req): Json<PairRequest>,
) -> Result<Json<PairResponse>, ApiError> {
    validate_peer_fields(&req.id, &req.name, &req.platform)?;
    if req.pin.len() != 6 || !req.pin.chars().all(|c| c.is_ascii_digit()) {
        return Err(ApiError::Unauthorized);
    }
    // Eski istemciler taahhüt göndermez; güvenli olmayan akışa düşülmez (aşağı-çekme saldırısı).
    if pairing::parse_hex::<32>(&req.commit).is_none() {
        return Err(ApiError::UpdateRequired(
            "update Ekosistem on this device to pair".into(),
        ));
    }
    let initiator_fp = req.cert_fp.trim().to_ascii_lowercase();
    if !pairing::is_fingerprint(&initiator_fp) {
        return Err(ApiError::BadRequest("invalid certFp".into()));
    }
    if core.pair_blocked() {
        core.pending.lock().unwrap().clear();
        return Err(ApiError::TooMany);
    }
    let found = {
        let mut pending = core.pending.lock().unwrap();
        core.prune_pending(&mut pending);
        pending.remove(&req.pin)
    };
    let Some(found) = found else {
        core.register_failed_pin();
        return Err(ApiError::Unauthorized);
    };
    if found.peer_id != req.id {
        core.register_failed_pin();
        return Err(ApiError::Unauthorized);
    }

    let ephemeral = Ephemeral::generate()
        .map_err(|e| ApiError::Internal(anyhow::anyhow!("pairing key generation failed: {e}")))?;
    let key = hex::encode(ephemeral.public_key());
    let nonce = hex::encode(ephemeral.nonce());
    {
        let mut verify = core.verify.lock().unwrap();
        verify.retain(|_, v| v.expires > Instant::now());
        if verify.len() >= MAX_PENDING_PAIRS {
            return Err(ApiError::TooMany);
        }
        verify.insert(
            req.commit.to_ascii_lowercase(),
            PendingVerify {
                peer_id: req.id.clone(),
                peer_name: req.name.clone(),
                platform: req.platform.clone(),
                initiator_fp: initiator_fp.clone(),
                acceptor_fp: core.identity.fingerprint.clone(),
                ephemeral,
                expires: Instant::now() + VERIFY_TTL,
            },
        );
    }
    Ok(Json(PairResponse {
        id: core.identity.id.clone(),
        name: core.display_name(),
        platform: crate::PLATFORM.to_string(),
        cert_fp: core.identity.fingerprint.clone(),
        public_key: key,
        nonce,
    }))
}

/// Başlatan, anlık genel anahtarını açıklar. İki taraf aynı kodu hesaplar; kullanıcı kabul eden
/// ekranda "kod aynı" derse eşleşme kaydedilir ve sır iki tarafta da aynı girdilerden türetilir.
async fn pair_verify(
    State(core): State<Arc<Core>>,
    Json(req): Json<PairVerifyRequest>,
) -> Result<Json<PairVerifyResponse>, ApiError> {
    let key = req.commit.trim().to_ascii_lowercase();
    let entry = {
        let mut verify = core.verify.lock().unwrap();
        verify.retain(|_, v| v.expires > Instant::now());
        verify.remove(&key)
    };
    let Some(mut pending) = entry else {
        return Err(ApiError::Unauthorized);
    };
    if pending.peer_id != req.id {
        return Err(ApiError::Unauthorized);
    }
    let (public, nonce) = match (
        pairing::parse_hex::<65>(&req.public_key),
        pairing::parse_hex::<32>(&req.nonce),
    ) {
        (Some(p), Some(n)) => (p, n),
        _ => return Err(ApiError::BadRequest("invalid key or nonce".into())),
    };
    // Taahhüt, başlatanın genel anahtarını görmeden önce verilmiş olmalı.
    if pairing::commit_of(&public, &nonce) != hex::decode(&key).unwrap_or_default() {
        return Err(ApiError::BadRequest("commitment mismatch".into()));
    }
    let acceptor_nonce = *pending.ephemeral.nonce();
    let shared = pending
        .ephemeral
        .agree(&public)
        .map_err(|e| ApiError::BadRequest(format!("invalid public key: {e}")))?;
    let code = pairing::code(
        &shared,
        &nonce,
        &acceptor_nonce,
        &pending.initiator_fp,
        &pending.acceptor_fp,
    );
    let confirmed = tokio::time::timeout(
        CONFIRM_TIMEOUT,
        core.ui.confirm_pair(&pending.peer_name, &code),
    )
    .await
    .unwrap_or(false);
    if !confirmed {
        log::info!("{} ile eşleşme doğrulanmadı", pending.peer_name);
        return Err(ApiError::Declined);
    }
    let secret = pairing::secret(
        &shared,
        &nonce,
        &acceptor_nonce,
        &pending.initiator_fp,
        &pending.acceptor_fp,
        &pending.peer_id,
        &core.identity.id,
    );
    let peer = Peer {
        id: pending.peer_id.clone(),
        name: pending.peer_name.clone(),
        platform: pending.platform.clone(),
        fingerprint: pending.initiator_fp.clone(),
        secret,
        paired_at: crate::util::now_millis(),
        alias: None,
    };
    core.peers.add(peer.clone())?;
    core.ui.on_paired(&peer);
    Ok(Json(PairVerifyResponse { ok: true }))
}

async fn auth(State(core): State<Arc<Core>>, mut req: Request, next: Next) -> Response {
    let path = req.uri().path();
    if path == "/v1/info" || path.starts_with("/v1/pair") {
        return next.run(req).await;
    }
    let bearer = req
        .headers()
        .get(AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.strip_prefix("Bearer "))
        .map(str::trim);
    let peer = bearer.and_then(|secret| core.peers.by_secret(secret));
    match peer {
        Some(peer) => {
            req.extensions_mut().insert(peer);
            next.run(req).await
        }
        None => ApiError::Unauthorized.into_response(),
    }
}

/// İndirme klasörünün bulunduğu diskte çağıran kullanıcı için boş bayt sayısı.
fn available_bytes(dir: &std::path::Path) -> Option<u64> {
    crate::util::available_bytes(dir)
}

async fn prepare(
    State(core): State<Arc<Core>>,
    Extension(peer): Extension<Peer>,
    Json(req): Json<PrepareRequest>,
) -> Result<Json<PrepareResponse>, ApiError> {
    if req.files.is_empty() || req.files.len() > MAX_FILES_PER_TRANSFER {
        return Err(ApiError::BadRequest("invalid file count".into()));
    }
    if !req.files.iter().all(is_file_desc_valid) {
        return Err(ApiError::BadRequest("invalid file info".into()));
    }
    let ask = core.settings.get().ask_before_accept;
    let accepted = if ask {
        match tokio::time::timeout(
            ACCEPT_TIMEOUT,
            core.ui.ask_accept(peer.display_name(), &req.files),
        )
        .await
        {
            Ok(v) => v,
            Err(_) => false,
        }
    } else {
        true
    };
    if !accepted {
        log::info!("{} aktarımı reddetti", peer.name);
        return Err(ApiError::Declined);
    }

    core.purge_stale().await;
    let dir = core.download_dir();
    tokio::fs::create_dir_all(&dir).await?;
    // Gönderen 50 GB'ı boş yere yüklemesin: yer yoksa aktarım başlamadan reddedilir.
    let needed: u64 = req.files.iter().map(|f| f.size).sum();
    if let Some(free) = available_bytes(&dir) {
        if needed > free.saturating_sub(MIN_FREE_BYTES) {
            return Err(ApiError::InsufficientStorage(format!(
                "not enough space: {} MB needed, {} MB free",
                needed / 1_000_000,
                free / 1_000_000
            )));
        }
    }
    let transfer_id = uuid::Uuid::new_v4().simple().to_string();
    core.transfers.lock().unwrap().insert(
        transfer_id.clone(),
        Transfer {
            id: transfer_id.clone(),
            peer: peer.clone(),
            files: req.files,
            received: HashMap::new(),
            created: Instant::now(),
        },
    );
    Ok(Json(PrepareResponse {
        transfer_id,
        accepted: true,
    }))
}

/// Diskte her zaman en az bu kadar yer bırakılır (sistemin çalışması için).
pub const MIN_FREE_BYTES: u64 = 200 * 1024 * 1024;

async fn put_file(
    State(core): State<Arc<Core>>,
    Extension(peer): Extension<Peer>,
    Path((tid, fid)): Path<(String, String)>,
    request: Request,
) -> Result<Json<PutResponse>, ApiError> {
    let (desc, overwrite) = {
        let transfers = core.transfers.lock().unwrap();
        let t = transfers.get(&tid).ok_or(ApiError::NotFound)?;
        let desc = t
            .files
            .iter()
            .find(|f| f.id == fid)
            .cloned()
            .ok_or(ApiError::NotFound)?;
        let overwrite = t.received.get(&fid).map(|r| r.path.clone());
        (desc, overwrite)
    };
    // Gövde, prepare'da bildirilen boyuttan büyük olamaz; aksi hâlde eşleşmiş bir cihaz
    // diski bildirilenin çok ötesinde doldurabilir.
    let declared = request
        .headers()
        .get(CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.trim().parse::<u64>().ok());
    match declared {
        Some(n) if n == desc.size => {}
        _ => {
            return Err(ApiError::BadRequest(
                "content-length does not match the declared size".into(),
            ))
        }
    }
    let dir = core.download_dir();
    let stream = request.into_body().into_data_stream();
    let result = receive_file(stream, &dir, &desc, overwrite).await;
    let received = match result {
        Ok(r) => r,
        Err(e) => {
            log::warn!("dosya alınamadı ({} / {}): {e:#}", peer.name, desc.name);
            return Err(e.into());
        }
    };
    let (sha256, size, path) = (received.sha256.clone(), received.size, received.path.clone());
    let name = desc.name.clone();
    let still_open = {
        let mut transfers = core.transfers.lock().unwrap();
        match transfers.get_mut(&tid) {
            Some(t) => {
                t.received.insert(fid, received);
                true
            }
            None => false,
        }
    };
    if !still_open {
        // Aktarım yazarken iptal edildi; dosya barda taşınırken gelmesin.
        let _ = tokio::fs::remove_file(&path).await;
        return Err(ApiError::NotFound);
    }
    log::info!("{}: '{name}' alındı ({size} bayt)", peer.name);
    Ok(Json(PutResponse { sha256 }))
}

async fn done(
    State(core): State<Arc<Core>>,
    Extension(peer): Extension<Peer>,
    Path(tid): Path<String>,
) -> Result<Json<Value>, ApiError> {
    let t = core
        .transfers
        .lock()
        .unwrap()
        .remove(&tid)
        .ok_or(ApiError::NotFound)?;
    let files: Vec<ReceivedFile> = t
        .files
        .iter()
        .filter_map(|f| t.received.get(&f.id).cloned())
        .collect();
    // Ağ hatasında gönderen "done" ile kapanır; hiçbir dosya tamamlanmadıysa bildirim gösterilmez.
    if !files.is_empty() {
        core.ui.on_received(peer.display_name(), &files);
    }
    Ok(Json(json!({ "ok": true })))
}

async fn cancel(
    State(core): State<Arc<Core>>,
    Extension(peer): Extension<Peer>,
    Path(tid): Path<String>,
) -> Result<Json<Value>, ApiError> {
    let t = core
        .transfers
        .lock()
        .unwrap()
        .remove(&tid)
        .ok_or(ApiError::NotFound)?;
    for f in t.received.values() {
        let _ = tokio::fs::remove_file(&f.path).await;
    }
    log::info!("{} aktarımı iptal etti", peer.name);
    Ok(Json(json!({ "ok": true })))
}

async fn clipboard(
    Extension(peer): Extension<Peer>,
    State(core): State<Arc<Core>>,
    Json(req): Json<ClipboardRequest>,
) -> Result<Json<Value>, ApiError> {
    if req.text.chars().count() > MAX_TEXT_CHARS {
        return Err(ApiError::BadRequest("text is too long".into()));
    }
    core.ui.on_clipboard(peer.display_name(), &req.text);
    Ok(Json(json!({ "ok": true })))
}
