//! Protokol veri türleri. Ayrıntılar: docs/PROTOCOL.md

use serde::{Deserialize, Serialize};

pub const PROTOCOL_VERSION: u32 = 1;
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
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairResponse {
    pub secret: String,
    pub id: String,
    pub name: String,
    pub platform: String,
    pub cert_fp: String,
}

impl PairResponse {
    /// Eşleşmeyi başlatan taraf, aldığı yanıtı eşleşmiş cihaz kaydına çevirir.
    pub fn to_peer(&self) -> crate::Peer {
        crate::Peer {
            id: self.id.clone(),
            name: self.name.clone(),
            platform: self.platform.clone(),
            fingerprint: self.cert_fp.clone(),
            secret: self.secret.clone(),
            paired_at: crate::util::now_millis(),
            alias: None,
        }
    }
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
