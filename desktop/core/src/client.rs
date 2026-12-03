//! Eşleşmiş bir cihaza dosya gönderen HTTPS istemcisi (sertifika sabitlemeli).

use crate::protocol::*;
use crate::transfer::{hasher_digest, new_shared_hasher, HashingReader};
use crate::util::sha256_hex;
use crate::{Identity, Peer};
use anyhow::{anyhow, bail, Context, Result};
use reqwest::header::CONTENT_LENGTH;
use reqwest::{Client as HttpClient, Method, StatusCode};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use serde::{de::DeserializeOwned, Serialize};
use std::net::IpAddr;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

/// Alan taraf aktarımı reddetti (HTTP 409).
#[derive(Debug, Clone, Copy)]
pub struct Declined;

impl std::fmt::Display for Declined {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("karşı cihaz aktarımı reddetti")
    }
}

impl std::error::Error for Declined {}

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
            .unwrap_or_else(|| "dosya".to_string());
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

pub struct Client {
    http: HttpClient,
    base: String,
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
        let config = rustls::ClientConfig::builder()
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(Verifier { fingerprint }))
            .with_no_client_auth();
        let http = HttpClient::builder()
            .use_preconfigured_tls(config)
            .connect_timeout(Duration::from_secs(5))
            .read_timeout(Duration::from_secs(60))
            .build()?;
        Ok(Self {
            http,
            base: format!("https://{addr}:{port}"),
            peer: Peer::empty(),
        })
    }

    fn url(&self, path: &str) -> String {
        format!("{}{path}", self.base)
    }

    fn friendly(e: reqwest::Error) -> anyhow::Error {
        if e.is_connect() {
            anyhow!("cihaza bağlanılamadı (kapalı, başka ağda ya da sertifikası değişmiş): {e}")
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
        let resp = req.send().await.map_err(Self::friendly)?;
        let status = resp.status();
        let text = resp.text().await.map_err(Self::friendly)?;
        if status == StatusCode::CONFLICT {
            return Err(anyhow!(Declined));
        }
        if !status.is_success() {
            bail!("karşı cihaz {} döndürdü: {text}", status.as_u16());
        }
        serde_json::from_str(&text).with_context(|| format!("geçersiz yanıt: {text}"))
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

    /// Eşleşme başlatır; karşı cihaz ekranda PIN gösterir.
    pub async fn pair_start(&self, me: &Identity) -> Result<()> {
        let _: serde_json::Value = self
            .call(
                Method::POST,
                "/v1/pair/start",
                Some(&PairStartRequest {
                    id: me.id.clone(),
                    name: me.name.clone(),
                    platform: crate::PLATFORM.to_string(),
                }),
            )
            .await?;
        Ok(())
    }

    pub async fn pair(&self, me: &Identity, pin: &str) -> Result<PairResponse> {
        self.call(
            Method::POST,
            "/v1/pair",
            Some(&PairRequest {
                id: me.id.clone(),
                name: me.name.clone(),
                platform: crate::PLATFORM.to_string(),
                pin: pin.trim().to_string(),
                cert_fp: me.fingerprint.clone(),
            }),
        )
        .await
    }

    /// Dönen: (karşı tarafın hesapladığı özet, bizim hesapladığımız özet).
    async fn put_file(
        &self,
        transfer_id: &str,
        file_id: &str,
        file: &OutgoingFile,
        on_progress: Option<Box<dyn FnMut(u64) + Send>>,
    ) -> Result<(String, String)> {
        let len = tokio::fs::metadata(&file.path).await?.len();
        let (hasher, read) = new_shared_hasher();
        let reader = HashingReader::new(
            tokio::fs::File::open(&file.path).await?,
            hasher.clone(),
            read.clone(),
            on_progress,
        );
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
            .map_err(Self::friendly)?;
        let status = resp.status();
        let text = resp.text().await.map_err(Self::friendly)?;
        if !status.is_success() {
            bail!("'{}' gönderilemedi ({}): {text}", file.name, status.as_u16());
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
        if files.is_empty() {
            bail!("gönderilecek dosya yok");
        }
        let mut descs = Vec::with_capacity(files.len());
        for (i, f) in files.iter().enumerate() {
            let meta = tokio::fs::metadata(&f.path)
                .await
                .with_context(|| format!("{} okunamadı", f.path.display()))?;
            if !meta.is_file() {
                bail!("{} bir dosya değil", f.path.display());
            }
            descs.push(FileDesc {
                id: format!("f{i}"),
                name: f.name.clone(),
                size: meta.len(),
                mime: f.mime.clone(),
            });
        }
        let prep: PrepareResponse = self
            .call(
                Method::POST,
                "/v1/transfer/prepare",
                Some(&PrepareRequest {
                    files: descs.clone(),
                }),
            )
            .await?;
        if !prep.accepted {
            return Err(anyhow!(Declined));
        }
        let tid = prep.transfer_id;
        let total_size: u64 = descs.iter().map(|d| d.size).sum();
        let mut total_sent: u64 = 0;
        // Gövde akışı 'static olmalı; bu yüzden çağrı paylaşılıp her dosya için ayrı kapanış kurulur.
        let on_progress = Arc::new(std::sync::Mutex::new(on_progress));
        let mut names = Vec::with_capacity(files.len());
        for (i, (desc, file)) in descs.iter().zip(files).enumerate() {
            let (name, size, count, base) = (desc.name.clone(), desc.size, files.len(), total_sent);
            let report = {
                let on_progress = on_progress.clone();
                move |n: u64| {
                    if let Ok(mut cb) = on_progress.lock() {
                        cb(SendProgress {
                            file_index: i,
                            file_count: count,
                            file_name: name.clone(),
                            file_sent: n,
                            file_size: size,
                            total_sent: base + n,
                            total_size,
                        });
                    }
                }
            };
            let (remote, mine) = self
                .put_file(&tid, &desc.id, file, Some(Box::new(report)))
                .await?;
            if !remote.eq_ignore_ascii_case(&mine) {
                log::warn!("'{}' özeti uyuşmadı, yeniden deneniyor", desc.name);
                let (name, size, count, base) =
                    (desc.name.clone(), desc.size, files.len(), total_sent);
                let report = {
                    let on_progress = on_progress.clone();
                    move |n: u64| {
                        if let Ok(mut cb) = on_progress.lock() {
                            cb(SendProgress {
                                file_index: i,
                                file_count: count,
                                file_name: name.clone(),
                                file_sent: n,
                                file_size: size,
                                total_sent: base + n,
                                total_size,
                            });
                        }
                    }
                };
                let (remote, mine) = self
                    .put_file(&tid, &desc.id, file, Some(Box::new(report)))
                    .await?;
                if !remote.eq_ignore_ascii_case(&mine) {
                    let _ = self.cancel(&tid).await;
                    bail!("'{}' karşı tarafa bozuk ulaştı; aktarım iptal edildi", desc.name);
                }
            }
            total_sent += size;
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
