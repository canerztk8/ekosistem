//! Kurulum kimliği: kalıcı cihaz kimliği, görünen ad ve öz imzalı sertifika.

use crate::util::sha256_hex;
use anyhow::{Context, Result};
use rcgen::CertifiedKey;
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::Path;

#[derive(Debug)]
pub struct Identity {
    pub id: String,
    pub name: String,
    pub cert_der: Vec<u8>,
    pub key_der: Vec<u8>,
    /// Sertifika DER'inin SHA-256 özeti (küçük harf onaltılık).
    pub fingerprint: String,
}

#[derive(Serialize, Deserialize)]
struct IdentityMeta {
    id: String,
    name: String,
}

impl Identity {
    /// Dizinde kimlik varsa yükler, yoksa üretir ve kaydeder.
    pub fn load_or_create(dir: &Path, default_name: &str) -> Result<Self> {
        fs::create_dir_all(dir)?;
        let meta_path = dir.join("identity.json");
        let meta: IdentityMeta = match fs::read_to_string(&meta_path) {
            Ok(text) => serde_json::from_str(&text).context("could not read identity.json")?,
            Err(_) => {
                let meta = IdentityMeta {
                    id: uuid::Uuid::new_v4().to_string(),
                    name: default_name.to_string(),
                };
                fs::write(&meta_path, serde_json::to_string_pretty(&meta)?)?;
                meta
            }
        };

        let cert_path = dir.join("cert.der");
        let key_path = dir.join("key.der");
        let (cert_der, key_der) = match (fs::read(&cert_path), fs::read(&key_path)) {
            (Ok(c), Ok(k)) if !c.is_empty() && !k.is_empty() => (c, k),
            _ => {
                let CertifiedKey { cert, key_pair } =
                    rcgen::generate_simple_self_signed(vec!["ekosistem.local".to_string()])?;
                let c = cert.der().as_ref().to_vec();
                let k = key_pair.serialize_der();
                fs::write(&cert_path, &c)?;
                fs::write(&key_path, &k)?;
                (c, k)
            }
        };
        let fingerprint = sha256_hex(&cert_der);
        Ok(Self {
            id: meta.id,
            name: meta.name,
            cert_der,
            key_der,
            fingerprint,
        })
    }

    pub fn set_name(&self, dir: &Path, name: &str) -> Result<()> {
        let name = name.trim();
        if name.is_empty() || name.chars().count() > 32 {
            anyhow::bail!("name must be 1-32 characters");
        }
        let meta = IdentityMeta {
            id: self.id.clone(),
            name: name.to_string(),
        };
        fs::write(
            dir.join("identity.json"),
            serde_json::to_string_pretty(&meta)?,
        )?;
        Ok(())
    }

    /// TLS sunucusu için rustls yapılandırması (yalnız bu sertifikayla).
    pub fn tls_server_config(&self) -> Result<rustls::ServerConfig> {
        crate::ensure_crypto_provider();
        let certs = vec![rustls::pki_types::CertificateDer::from(self.cert_der.clone())];
        let key = rustls::pki_types::PrivateKeyDer::Pkcs8(rustls::pki_types::PrivatePkcs8KeyDer::from(
            self.key_der.clone(),
        ));
        let mut config = rustls::ServerConfig::builder()
            .with_no_client_auth()
            .with_single_cert(certs, key)?;
        config.alpn_protocols = vec![b"http/1.1".to_vec()];
        Ok(config)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn persists_across_loads() {
        let dir = tempfile::tempdir().unwrap();
        let a = Identity::load_or_create(dir.path(), "PC").unwrap();
        let b = Identity::load_or_create(dir.path(), "PC").unwrap();
        assert_eq!(a.id, b.id);
        assert_eq!(a.fingerprint, b.fingerprint);
        assert_eq!(a.fingerprint.len(), 64);
        assert!(!a.cert_der.is_empty());
        a.tls_server_config().unwrap();
    }
}
