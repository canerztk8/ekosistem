//! Ekosistem çekirdeği: kimlik, eşleşme, HTTPS sunucu/istemci ve keşif.
//! Arayüz bağımsızdır; tepsi uygulaması `UiHooks` üzerinden bağlanır.

pub mod client;
pub mod devices;
pub mod discovery;
pub mod identity;
pub mod pairing;
pub mod peers;
pub mod protocol;
pub mod server;
pub mod settings;
pub mod transfer;
pub mod util;

pub use client::{pairing_lost, Client, Declined, OutgoingFile, Pairing, PairingLost, SendProgress};
pub use devices::{locate, locate_paired, DeviceTable, Endpoint, Located};
pub use discovery::{Device, Discovery, DiscoveryEvent};
pub use identity::Identity;
pub use pairing::Ephemeral;
pub use peers::{Peer, PeerStore};
pub use protocol::{FileDesc, MAX_FILE_NAME_CHARS, MAX_JSON_BODY_BYTES, PROTOCOL_VERSION};
pub use server::{
    bind_listener, serve, ApiError, Core, UiHooks, MAX_PAIR_STARTS_PER_IP, PART_EXT,
};
pub use settings::{Settings, SettingsData};
pub use transfer::{CancelFlag, Cancelled, ReceivedFile};

/// Kullanıcı arayüzünün dilleri; `en` varsayılan, `tr` seçenek.
pub const LANGUAGES: [&str; 2] = ["en", "tr"];

pub const PLATFORM: &str = "windows";

static CRYPTO_PROVIDER: std::sync::OnceLock<()> = std::sync::OnceLock::new();

/// rustls için tek seferlik şifre sağlayıcısı (ring; cmake gerektirmez).
pub fn ensure_crypto_provider() {
    CRYPTO_PROVIDER.get_or_init(|| {
        let _ = rustls::crypto::ring::default_provider().install_default();
    });
}
