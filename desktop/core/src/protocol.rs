//! Protokol veri türleri. Ayrıntılar: docs/PROTOCOL.md

use serde::{Deserialize, Serialize};

pub const PROTOCOL_VERSION: u32 = 2;
pub const DEFAULT_PORT: u16 = 43110;
pub const DEFAULT_UDP_PORT: u16 = 43111;
pub const MDNS_SERVICE: &str = "_ekosistem._tcp.local.";

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InfoResponse {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub version: u32,
    /// `?peer=` ile sorulan cihaz eşleşmiş listede mi.
    pub paired: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairStartRequest {
    pub id: String,
    pub name: String,
    pub platform: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairRequest {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub pin: String,
    pub cert_fp: String,
    /// `SHA-256(genel anahtar ‖ nonce)`; başlatan anlık anahtarını taahhüt eder. Eksik alan
    /// (eski istemci) boş dizgiye düşer ve sunucu güncelleme hatası döndürür.
    #[serde(default)]
    pub commit: String,
}

/// Doğru PIN'e verilen yanıt. Sır burada **yer almaz**: iki taraf da ortak ECDH sırrından
/// türetir ve ancak kullanıcı iki ekrandaki kodu doğruladıktan sonra eşleşme geçerli olur.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairResponse {
    pub id: String,
    pub name: String,
    pub platform: String,
    pub cert_fp: String,
    /// Kabul edenin anlık genel anahtarı (X9.62, 65 bayt, onaltılık).
    pub public_key: String,
    /// Kabul edenin nonce'ı (32 bayt, onaltılık).
    pub nonce: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairVerifyResponse {
    pub ok: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileDesc {
    pub id: String,
    pub name: String,
    pub size: u64,
    pub mime: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PrepareRequest {
    pub files: Vec<FileDesc>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PrepareResponse {
    pub transfer_id: String,
    pub accepted: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PutResponse {
    pub sha256: String,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClipboardRequest {
    pub text: String,
}

/// Pano metni ve dosya adı gibi alanların üst sınırları; gövde boyutu da buna göre 1 MiB.
pub const MAX_TEXT_CHARS: usize = 100_000;
pub const MAX_FILE_NAME_CHARS: usize = 255;
pub const MAX_MIME_CHARS: usize = 128;
pub const MAX_JSON_BODY_BYTES: usize = 1024 * 1024;

/// Aktarımdaki dosya kimliği: yalnızca URL'ye güvenle girebilen karakterler.
pub fn is_file_id(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 128
        && s
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

/// Dosya tanımı alanları makul uzunlukta mı (bellek ve arayüz için).
pub fn is_file_desc_valid(f: &FileDesc) -> bool {
    is_file_id(&f.id)
        && !f.name.trim().is_empty()
        && f.name.chars().count() <= MAX_FILE_NAME_CHARS
        && f.mime.chars().count() <= MAX_MIME_CHARS
}

/// Bildirilen toplam boyut. Değerler ağdan gelir; toplam taşarsa en büyük değerde kalır.
pub fn total_size(files: &[FileDesc]) -> u64 {
    files.iter().fold(0u64, |sum, f| sum.saturating_add(f.size))
}

/// UDP yayın duyurusu. `reply` true ise karşılıklı duyuru zinciri oluşmaz.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UdpHello {
    pub t: String,
    pub id: String,
    pub name: String,
    pub platform: String,
    pub port: u16,
    pub v: u32,
    #[serde(default)]
    pub reply: bool,
}

impl UdpHello {
    pub fn new(id: &str, name: &str, platform: &str, port: u16, reply: bool) -> Self {
        Self {
            t: "hello".to_string(),
            id: id.to_string(),
            name: name.to_string(),
            platform: platform.to_string(),
            port,
            v: PROTOCOL_VERSION,
            reply,
        }
    }
}
