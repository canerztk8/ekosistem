//! Eşleşmiş bir cihaza dosya gönderen HTTPS istemcisi (sertifika sabitlemeli).
//!
//! Kullanıcıya gösterilebilecek mesajlar İngilizce (varsayılan dil); arayüz katmanı
//! gerekirse kendi diline çevirir.

use crate::protocol::*;
use crate::transfer::{hasher_digest, new_shared_hasher, HashingReader};
use crate::util::sha256_hex;
use crate::pairing::{Ephemeral, PairVerifyRequest};
use crate::{CancelFlag, Cancelled, Identity, Peer};
use anyhow::{anyhow, bail, Context, Result};
use reqwest::header::CONTENT_LENGTH;
use reqwest::{Client as HttpClient, Method, StatusCode};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use serde::{de::DeserializeOwned, Serialize};
use std::net::IpAddr;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

/// Alan taraf aktarımı reddetti (HTTP 409).
#[derive(Debug, Clone, Copy)]
pub struct Declined;

impl std::fmt::Display for Declined {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("the other device declined the transfer")
    }
}

impl std::error::Error for Declined {}

/// Cihaz yanıt verdi ama eşleşme artık geçerli değil: karşı taraf kaydı silmiş ya da kimliğini
/// (sertifikasını) yenilemiş. Tek çözüm yeniden eşleşmektir; arayüz bunu "Yeniden eşleş"
/// düğmesiyle gösterir.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PairingLost {
    /// Sabitlenmiş bağlantıda 401: karşı taraf sırrımızı tanımıyor.
    Forgotten,
    /// Karşı cihazın sertifikası eşleşmedeki değil.
    CertificateChanged,
}

impl std::fmt::Display for PairingLost {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(match self {
            Self::Forgotten => "the other device no longer has this pairing; pair again",
            Self::CertificateChanged => "the other device's certificate changed; pair again",
        })
    }
}

impl std::error::Error for PairingLost {}

/// Hata, yeniden eşleşmeyi gerektiriyor mu (bağlam ile sarılmış olsa da).
pub fn pairing_lost(e: &anyhow::Error) -> Option<PairingLost> {
    e.downcast_ref::<PairingLost>().copied()
}

#[derive(Debug, Clone)]
pub struct SendProgress {
    pub file_index: usize,
    pub file_count: usize,
    pub file_name: String,
    pub file_sent: u64,
    pub file_size: u64,
    pub total_sent: u64,
    pub total_size: u64,
}

#[derive(Debug, Clone)]
pub struct SendSummary {
    pub files: Vec<String>,
    pub total_bytes: u64,
}

#[derive(Debug, Clone)]
pub struct OutgoingFile {
    pub path: PathBuf,
    pub name: String,
    pub mime: String,
}

impl OutgoingFile {
    pub fn new(path: &Path) -> Self {
        let name = path
            .file_name()
            .map(|n| n.to_string_lossy().to_string())
            .unwrap_or_else(|| "file".to_string());
        Self {
            path: path.to_path_buf(),
            name,
            mime: guess_mime(path).to_string(),
        }
    }
}

/// Yaygın türler için basit MIME tahmini; bilinmeyenler `application/octet-stream`.
pub fn guess_mime(path: &Path) -> &'static str {
    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| e.to_ascii_lowercase())
        .unwrap_or_default();
    match ext.as_str() {
        "jpg" | "jpeg" => "image/jpeg",
        "png" => "image/png",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "heic" => "image/heic",
        "bmp" => "image/bmp",
        "mp4" | "m4v" => "video/mp4",
        "mov" => "video/quicktime",
        "mkv" => "video/x-matroska",
        "webm" => "video/webm",
        "mp3" => "audio/mpeg",
        "m4a" => "audio/mp4",
        "wav" => "audio/wav",
        "ogg" => "audio/ogg",
        "flac" => "audio/flac",
        "pdf" => "application/pdf",
        "txt" | "log" | "md" => "text/plain",
        "json" => "application/json",
        "zip" => "application/zip",
        "docx" => "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xlsx" => "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "apk" => "application/vnd.android.package-archive",
        _ => "application/octet-stream",
    }
}

/// Yalnızca beklenen parmak izindeki sertifikaya güvenir; parmak izi yoksa herhangi birini
/// kabul eder (yalnızca eşleşme adımı için).
#[derive(Debug)]
struct Verifier {
    fingerprint: Option<String>,
    /// Sertifika beklenenden farklı çıktı. reqwest bunu genel bir bağlantı hatasına çevirdiği
    /// için neden ayrıca burada tutulur.
    mismatch: Arc<AtomicBool>,
}

impl Verifier {
    fn algorithms() -> rustls::crypto::WebPkiSupportedAlgorithms {
        rustls::crypto::ring::default_provider().signature_verification_algorithms
    }
}

impl ServerCertVerifier for Verifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        match &self.fingerprint {
            Some(fp) if !sha256_hex(end_entity.as_ref()).eq_ignore_ascii_case(fp) => {
                self.mismatch.store(true, Ordering::Relaxed);
                Err(rustls::Error::InvalidCertificate(
                    rustls::CertificateError::ApplicationVerificationFailure,
                ))
            }
            _ => Ok(ServerCertVerified::assertion()),
        }
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &rustls::DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(message, cert, dss, &Self::algorithms())
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &rustls::DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(message, cert, dss, &Self::algorithms())
    }

    fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
        Self::algorithms().supported_schemes()
    }
}

/// Eşleşmeyi başlatan tarafın durumu: anlık anahtar, taahhüt ve alınan yanıt.
pub struct Pairing {
    ephemeral: Ephemeral,
    commit: String,
    accepted: Option<(PairResponse, [u8; 32], [u8; 32])>,
}

impl Pairing {
    pub fn generate() -> Result<Self> {
        let ephemeral = Ephemeral::generate()
            .map_err(|e| anyhow!("could not generate a pairing key: {e}"))?;
        let commit = hex::encode(ephemeral.commit());
        Ok(Self {
            ephemeral,
            commit,
            accepted: None,
        })
    }

    /// Taahhüt; `/v1/pair` ve `/v1/pair/verify` isteklerinde aynen gönderilir.
    pub fn commit(&self) -> &str {
        &self.commit
    }

    pub fn public_key(&self) -> &[u8] {
        self.ephemeral.public_key()
    }

    pub fn nonce(&self) -> &[u8; 32] {
        self.ephemeral.nonce()
    }
}

pub struct Client {
    http: HttpClient,
    base: String,
    cert_mismatch: Arc<AtomicBool>,
    /// Eşleşirken karşı tarafa bildirilen ad; yoksa kimlikteki varsayılan ad.
    name: Option<String>,
    pub peer: Peer,
}

impl Client {
    /// Eşleşmiş bir cihaz için istemci (sertifika sabitlemeli).
    pub fn pinned(peer: &Peer, addr: IpAddr, port: u16) -> Result<Self> {
        let mut client = Self::build(Some(peer.fingerprint.clone()), addr, port)?;
        client.peer = peer.clone();
        Ok(client)
    }

    /// Eşleşme adımı için istemci; sertifika henüz bilinmediğinden sabitleme yoktur.
    pub fn unpinned(addr: IpAddr, port: u16) -> Result<Self> {
        Self::build(None, addr, port)
    }

    fn build(fingerprint: Option<String>, addr: IpAddr, port: u16) -> Result<Self> {
        crate::ensure_crypto_provider();
        let cert_mismatch = Arc::new(AtomicBool::new(false));
        let config = rustls::ClientConfig::builder()
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(Verifier {
                fingerprint,
                mismatch: cert_mismatch.clone(),
            }))
            .with_no_client_auth();
        let http = HttpClient::builder()
            .use_preconfigured_tls(config)
            // Karşı taraf hep yerel ağdadır; sistem vekil sunucusu bağlantıyı bozar.
            .no_proxy()
            .connect_timeout(Duration::from_secs(5))
            .read_timeout(Duration::from_secs(60))
            .build()?;
        Ok(Self {
            http,
            base: format!("https://{}:{port}", Self::host_for_url(addr)),
            cert_mismatch,
            name: None,
            peer: Peer::empty(),
        })
    }

    /// Eşleşme isteklerinde kullanıcının ayarlarda verdiği cihaz adını kullanır.
    pub fn named(mut self, name: impl Into<String>) -> Self {
        self.name = Some(name.into()).filter(|n| !n.trim().is_empty());
        self
    }

    fn my_name(&self, me: &Identity) -> String {
        self.name.clone().unwrap_or_else(|| me.name.clone())
    }

    fn url(&self, path: &str) -> String {
        format!("{}{path}", self.base)
    }

    /// URL içinde kullanılacak adres; IPv6 köşeli parantezle yazılır. Parantezsiz
    /// biçim (`https://fe80::1:43110`) geçersiz bir URL'dir ve istek kurulurken hata verir.
    pub fn host_for_url(addr: IpAddr) -> String {
        match addr {
            IpAddr::V6(a) => {
                let s = a.to_string();
                // Bölge kimliği (fe80::1%12) URL'de gösterilmez.
                format!("[{}]", s.split('%').next().unwrap_or(&s))
            }
            IpAddr::V4(_) => addr.to_string(),
        }
    }

    fn friendly(&self, e: reqwest::Error) -> anyhow::Error {
        if self.cert_mismatch.load(Ordering::Relaxed) {
            anyhow!(PairingLost::CertificateChanged)
        } else if e.is_connect() {
            anyhow!("could not connect to the device (it is off or on another network): {e}")
        } else {
            anyhow!("{e}")
        }
    }

    async fn call<Req: Serialize, Res: DeserializeOwned>(
        &self,
        method: Method,
        path: &str,
        body: Option<&Req>,
    ) -> Result<Res> {
        let mut req = self.http.request(method, self.url(path));
        if !self.peer.secret.is_empty() {
            req = req.bearer_auth(&self.peer.secret);
        }
        if let Some(b) = body {
            req = req.json(b);
        }
        let resp = req.send().await.map_err(|e| self.friendly(e))?;
        let status = resp.status();
        let text = resp.text().await.map_err(|e| self.friendly(e))?;
        if status == StatusCode::UNAUTHORIZED {
            match path {
                "/v1/pair" => bail!("wrong or expired pairing code"),
                "/v1/pair/verify" => bail!("the pairing request expired; start again"),
                _ if !self.peer.secret.is_empty() => return Err(anyhow!(PairingLost::Forgotten)),
                _ => {}
            }
        }
        if status == StatusCode::TOO_MANY_REQUESTS {
            bail!("too many pairing attempts; wait ten minutes and try again");
        }
        if status == StatusCode::CONFLICT {
            if path.ends_with("/pair/verify") {
                bail!("the other device declined the pairing");
            }
            return Err(anyhow!(Declined));
        }
        if !status.is_success() {
            // Karşı tarafın makine adlı hataları kullanıcı için açıkça çevrilir.
            if let Ok(v) = serde_json::from_str::<serde_json::Value>(&text) {
                match v.get("error").and_then(|e| e.as_str()) {
                    Some("updateRequired") => {
                        bail!("the other device runs an older Ekosistem; update it to pair")
                    }
                    Some("insufficientStorage") => bail!(
                        "not enough free space on the other device{}",
                        v.get("message")
                            .and_then(|m| m.as_str())
                            .map(|m| format!(" ({m})"))
                            .unwrap_or_default()
                    ),
                    _ => {}
                }
            }
            bail!("the other device returned {}: {text}", status.as_u16());
        }
        serde_json::from_str(&text).with_context(|| format!("invalid response: {text}"))
    }

    pub async fn info(&self, my_id: &str) -> Result<InfoResponse> {
        self.call(
            Method::GET,
            &format!("/v1/info?peer={my_id}"),
            None::<&()>,
        )
        .await
    }

    pub async fn health(&self) -> Result<()> {
        let _: serde_json::Value = self.call(Method::GET, "/v1/health", None::<&()>).await?;
        Ok(())
    }

    /// Eşleşmenin bu taraftan kaldırıldığını bildirir; karşı taraf da kaydını siler.
    /// 0.3.0 öncesi sürümler bu uç noktayı bilmez (404); çağıran hatayı yok sayabilir.
    pub async fn unpair(&self) -> Result<()> {
        let _: serde_json::Value = self.call(Method::POST, "/v1/unpair", None::<&()>).await?;
        Ok(())
    }

    /// Eşleşme başlatır; karşı cihaz ekranda PIN gösterir.
    pub async fn pair_start(&self, me: &Identity) -> Result<()> {
        let _: serde_json::Value = self
            .call(
                Method::POST,
                "/v1/pair/start",
                Some(&PairStartRequest {
                    id: me.id.clone(),
                    name: self.my_name(me),
                    platform: crate::PLATFORM.to_string(),
                }),
            )
            .await?;
        Ok(())
    }

    /// Doğru PIN'i gönderir (taahhütle) ve karşı tarafın anlık anahtarını alır. Dönen değer iki
    /// ekranda gösterilecek doğrulama kodudur; eşleşme [`Client::confirm_pair`] ile tamamlanır.
    pub async fn pair(&self, me: &Identity, pin: &str, pairing: &mut Pairing) -> Result<String> {
        let resp: PairResponse = self
            .call(
                Method::POST,
                "/v1/pair",
                Some(&PairRequest {
                    id: me.id.clone(),
                    name: self.my_name(me),
                    platform: crate::PLATFORM.to_string(),
                    pin: pin.trim().to_string(),
                    cert_fp: me.fingerprint.clone(),
                    commit: pairing.commit.clone(),
                }),
            )
            .await?;
        if !crate::pairing::is_fingerprint(&resp.cert_fp) {
            bail!("the other device did not present a valid certificate fingerprint");
        }
        let acceptor_key = crate::pairing::parse_hex::<65>(&resp.public_key)
            .ok_or_else(|| anyhow!("invalid public key in the pairing response"))?;
        let acceptor_nonce = crate::pairing::parse_hex::<32>(&resp.nonce)
            .ok_or_else(|| anyhow!("invalid nonce in the pairing response"))?;
        let shared = pairing
            .ephemeral
            .agree(&acceptor_key)
            .map_err(|_| anyhow!("the other device's pairing key is invalid"))?;
        let code = crate::pairing::code(
            &shared,
            pairing.ephemeral.nonce(),
            &acceptor_nonce,
            &me.fingerprint,
            &resp.cert_fp,
        );
        pairing.accepted = Some((resp, acceptor_nonce, shared));
        Ok(code)
    }

    /// Kullanıcı iki ekrandaki kodun aynı olduğunu gördükten sonra çağrılır. Karşı taraf
    /// onaylarsa eşleşmiş cihaz kaydı döner; sır iki tarafta da aynı girdilerden türetilir.
    pub async fn confirm_pair(&self, me: &Identity, pairing: Pairing) -> Result<Peer> {
        let (resp, acceptor_nonce, shared) = pairing
            .accepted
            .ok_or_else(|| anyhow!("pairing was not started"))?;
        let _: PairVerifyResponse = self
            .call(
                Method::POST,
                "/v1/pair/verify",
                Some(&PairVerifyRequest {
                    id: me.id.clone(),
                    commit: pairing.commit.clone(),
                    public_key: hex::encode(pairing.ephemeral.public_key()),
                    nonce: hex::encode(pairing.ephemeral.nonce()),
                }),
            )
            .await?;
        let secret = crate::pairing::secret(
            &shared,
            pairing.ephemeral.nonce(),
            &acceptor_nonce,
            &me.fingerprint,
            &resp.cert_fp,
            &me.id,
            &resp.id,
        );
        Ok(Peer {
            id: resp.id,
            name: resp.name,
            platform: resp.platform,
            fingerprint: resp.cert_fp,
            secret,
            paired_at: crate::util::now_millis(),
            alias: None,
        })
    }

    /// Dönen: (karşı tarafın hesapladığı özet, bizim hesapladığımız özet).
    async fn put_file(
        &self,
        transfer_id: &str,
        file_id: &str,
        file: &OutgoingFile,
        on_progress: Option<Box<dyn FnMut(u64) + Send>>,
        cancel: &CancelFlag,
    ) -> Result<(String, String)> {
        let len = tokio::fs::metadata(&file.path)
            .await
            .with_context(|| format!("{} could not be read", file.path.display()))?
            .len();
        let (hasher, read) = new_shared_hasher();
        let reader = HashingReader::new(
            tokio::fs::File::open(&file.path)
                .await
                .with_context(|| format!("{} could not be read", file.path.display()))?,
            hasher.clone(),
            read.clone(),
            on_progress,
        )
        .with_cancel(cancel.clone());
        let stream = tokio_util::io::ReaderStream::with_capacity(reader, 256 * 1024);
        let resp = self
            .http
            .put(self.url(&format!(
                "/v1/transfer/{transfer_id}/files/{file_id}"
            )))
            .bearer_auth(&self.peer.secret)
            .header(CONTENT_LENGTH, len)
            .body(reqwest::Body::wrap_stream(stream))
            .send()
            .await
            .map_err(|e| {
                if cancel.is_cancelled() {
                    anyhow!(Cancelled)
                } else {
                    let e = self.friendly(e);
                    if pairing_lost(&e).is_some() {
                        return e;
                    }
                    // Dosya gönderim sırasında kaybolabilir; hata dosya adı ile bildirilir.
                    anyhow!("'{}' could not be sent: {e}", file.name)
                }
            })?;
        let status = resp.status();
        let text = resp.text().await.map_err(|e| {
            if cancel.is_cancelled() {
                anyhow!(Cancelled)
            } else {
                self.friendly(e)
            }
        })?;
        if status == StatusCode::UNAUTHORIZED {
            return Err(anyhow!(PairingLost::Forgotten));
        }
        if !status.is_success() {
            bail!(
                "'{}' could not be sent ({}): {text}",
                file.name,
                status.as_u16()
            );
        }
        let parsed: PutResponse = serde_json::from_str(&text)?;
        let mine = hasher_digest(&hasher);
        Ok((parsed.sha256, mine))
    }

    /// Dosyaları sırayla gönderir; özet uyuşmazsa dosyayı bir kez yeniden dener.
    pub async fn send_files(
        &self,
        files: &[OutgoingFile],
        on_progress: impl FnMut(SendProgress) + Send + 'static,
    ) -> Result<SendSummary> {
        self.send_files_cancellable(files, CancelFlag::default(), on_progress)
            .await
    }

    /// [`Self::send_files`] ile aynı; `cancel` kalkınca akış kesilir ve alan taraftan
    /// yarım dosyaları silmesi istenir.
    pub async fn send_files_cancellable(
        &self,
        files: &[OutgoingFile],
        cancel: CancelFlag,
        on_progress: impl FnMut(SendProgress) + Send + 'static,
    ) -> Result<SendSummary> {
        if files.is_empty() {
            bail!("no files to send");
        }
        let mut descs = Vec::with_capacity(files.len());
        for (i, f) in files.iter().enumerate() {
            let meta = tokio::fs::metadata(&f.path)
                .await
                .with_context(|| format!("{} could not be read", f.path.display()))?;
            if !meta.is_file() {
                bail!("{} is not a file", f.path.display());
            }
            descs.push(FileDesc {
                id: format!("f{i}"),
                name: f.name.clone(),
                size: meta.len(),
                mime: f.mime.clone(),
            });
        }
        let request = PrepareRequest {
            files: descs.clone(),
        };
        // Karşı taraf kullanıcıya soruyor olabilir; iptal düğmesi yanıtı beklemeden çalışmalı.
        // İstek bırakılınca bağlantı kapanır ve karşı taraf sorusunu geri çeker.
        let prep: PrepareResponse = tokio::select! {
            _ = cancel.cancelled() => return Err(anyhow!(Cancelled)),
            r = self.call(Method::POST, "/v1/transfer/prepare", Some(&request)) => r?,
        };
        if !prep.accepted {
            return Err(anyhow!(Declined));
        }
        let tid = prep.transfer_id;
        let result = tokio::select! {
            _ = cancel.cancelled() => Err(anyhow!(Cancelled)),
            r = self.send_prepared(&tid, files, &descs, &cancel, on_progress) => r,
        };
        if let Err(e) = &result {
            // Kullanıcı iptali ya da bozuk ulaşma: karşı taraftaki her şey silinir. Ağ hatası
            // (bağlantı koptu, süreç kapandı) ise tamamlanan dosyalar kalır ve "tamamlandı"
            // bildirimiyle alıcı bunları listeler; %99'da kopan aktarım geri kalanı kaybetmesin.
            let e = e.downcast_ref::<Cancelled>().is_some()
                || format!("{e:#}").contains("arrived corrupted");
            let _ = if e { self.cancel(&tid).await } else { self.finish(&tid).await };
        }
        result
    }

    /// Ağ hatasında tamamlanan dosyaların alıcıya bildirilmesini sağlar (`done`).
    async fn finish(&self, transfer_id: &str) -> Result<()> {
        let _: serde_json::Value = self
            .call(
                Method::POST,
                &format!("/v1/transfer/{transfer_id}/done"),
                None::<&()>,
            )
            .await?;
        Ok(())
    }

    async fn send_prepared(
        &self,
        tid: &str,
        files: &[OutgoingFile],
        descs: &[FileDesc],
        cancel: &CancelFlag,
        on_progress: impl FnMut(SendProgress) + Send + 'static,
    ) -> Result<SendSummary> {
        let total_size = total_size(descs);
        let mut total_sent: u64 = 0;
        // Gövde akışı 'static olmalı; bu yüzden çağrı paylaşılıp her dosya için ayrı kapanış kurulur.
        let on_progress: ProgressCallback = Arc::new(std::sync::Mutex::new(on_progress));
        let mut names = Vec::with_capacity(files.len());
        for (i, (desc, file)) in descs.iter().zip(files).enumerate() {
            cancel.check()?;
            let report = || {
                progress_reporter(
                    &on_progress,
                    i,
                    &desc.name,
                    desc.size,
                    files.len(),
                    total_sent,
                    total_size,
                )
            };
            let (remote, mine) = self
                .put_file(tid, &desc.id, file, Some(report()), cancel)
                .await?;
            if !remote.eq_ignore_ascii_case(&mine) {
                log::warn!("'{}' özeti uyuşmadı, yeniden deneniyor", desc.name);
                cancel.check()?;
                let (remote, mine) = self
                    .put_file(tid, &desc.id, file, Some(report()), cancel)
                    .await?;
                if !remote.eq_ignore_ascii_case(&mine) {
                    bail!(
                        "'{}' arrived corrupted on the other device; the transfer was cancelled",
                        desc.name
                    );
                }
            }
            total_sent += desc.size;
            names.push(desc.name.clone());
        }
        let _: serde_json::Value = self
            .call(
                Method::POST,
                &format!("/v1/transfer/{tid}/done"),
                None::<&()>,
            )
            .await?;
        Ok(SendSummary {
            files: names,
            total_bytes: total_size,
        })
    }

    pub async fn cancel(&self, transfer_id: &str) -> Result<()> {
        let _: serde_json::Value = self
            .call(
                Method::POST,
                &format!("/v1/transfer/{transfer_id}/cancel"),
                None::<&()>,
            )
            .await?;
        Ok(())
    }

    /// Serbest JSON çağrı (tanılama ve test için); kimlik doğrulaması diğer istekler gibidir.
    pub async fn call_json(
        &self,
        method: Method,
        path: &str,
        body: Option<&serde_json::Value>,
    ) -> Result<serde_json::Value> {
        self.call::<serde_json::Value, serde_json::Value>(method, path, body).await
    }

    /// Ham bayt gövdesi ile PUT (tanılama ve test için); `Content-Length` gövde uzunluğudur.
    pub async fn put_raw(&self, path: &str, body: Vec<u8>) -> Result<serde_json::Value> {
        let resp = self
            .http
            .put(self.url(path))
            .bearer_auth(&self.peer.secret)
            .body(body)
            .send()
            .await
            .map_err(|e| self.friendly(e))?;
        let status = resp.status();
        let text = resp.text().await.map_err(|e| self.friendly(e))?;
        if !status.is_success() {
            bail!("the other device returned {}: {text}", status.as_u16());
        }
        Ok(serde_json::from_str(&text)?)
    }

    pub async fn send_clipboard(&self, text: &str) -> Result<()> {
        let _: serde_json::Value = self
            .call(
                Method::POST,
                "/v1/clipboard",
                Some(&ClipboardRequest {
                    text: text.to_string(),
                }),
            )
            .await?;
        Ok(())
    }
}

type ProgressCallback = Arc<std::sync::Mutex<dyn FnMut(SendProgress) + Send>>;

/// Bir dosyanın okunan bayt sayısını toplam ilerlemeye çevirir.
fn progress_reporter(
    on_progress: &ProgressCallback,
    index: usize,
    name: &str,
    size: u64,
    count: usize,
    base: u64,
    total_size: u64,
) -> Box<dyn FnMut(u64) + Send> {
    let on_progress = on_progress.clone();
    let name = name.to_string();
    Box::new(move |n: u64| {
        if let Ok(mut cb) = on_progress.lock() {
            cb(SendProgress {
                file_index: index,
                file_count: count,
                file_name: name.clone(),
                file_sent: n,
                file_size: size,
                total_sent: base + n,
                total_size,
            });
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ipv6_addresses_are_bracketed_in_urls() {
        // Parantezsiz IPv6 URL'i geçersizdir; istek "builder error" ile kurulamadan kalıyordu.
        let v6: IpAddr = "fe80::1".parse().unwrap();
        let url = format!("https://{}:43110/v1/info", Client::host_for_url(v6));
        assert!(reqwest::Url::parse(&url).is_ok(), "{url}");
        assert_eq!(Client::host_for_url(v6), "[fe80::1]");
        let v4: IpAddr = "192.168.1.20".parse().unwrap();
        assert_eq!(Client::host_for_url(v4), "192.168.1.20");
    }
}
