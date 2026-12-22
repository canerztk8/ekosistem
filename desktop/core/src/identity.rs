//! Kurulum kimliği: kalıcı cihaz kimliği, görünen ad ve öz imzalı sertifika.

use crate::util::sha256_hex;
use anyhow::Result;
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
    /// Sertifika ya da anahtar dosyası vardı ama geçersizdi; yenisi üretildi. Eski parmak izi
    /// geçersiz olduğu için bütün eşleşmeler karşı tarafta reddedilir; kullanıcıya bildirilir.
    pub regenerated: bool,
}

#[derive(Serialize, Deserialize)]
struct IdentityMeta {
    id: String,
    name: String,
}

impl Identity {
    /// Dizinde kimlik varsa yükler, yoksa üretir ve kaydeder. Bozuk dosyalar kenara alınır ve
    /// yeniden üretilir; bu durumda parmak izi değişir ve karşı tarafların yeniden eşleşmesi gerekir.
    pub fn load_or_create(dir: &Path, default_name: &str) -> Result<Self> {
        fs::create_dir_all(dir)?;
        let meta_path = dir.join("identity.json");
        let meta: IdentityMeta = match crate::util::read_json_or_quarantine::<IdentityMeta>(&meta_path) {
            Some(m) if !m.id.trim().is_empty() => m,
            _ => {
                let meta = IdentityMeta {
                    id: uuid::Uuid::new_v4().to_string(),
                    name: default_name.to_string(),
                };
                crate::util::write_atomic(&meta_path, &serde_json::to_vec_pretty(&meta)?)?;
                meta
            }
        };

        let cert_path = dir.join("cert.der");
        let key_path = dir.join("key.der");
        let existing = match (fs::read(&cert_path), fs::read(&key_path)) {
            (Ok(c), Ok(k)) if !c.is_empty() && !k.is_empty() => match Self::config_from(c.clone(), k.clone()) {
                Ok(_) => Some((c, k)),
                Err(e) => {
                    log::error!("sertifika ya da anahtar yüklenemedi ({e}); kimlik yeniden üretiliyor");
                    None
                }
            },
            _ => None,
        };
        let ((cert_der, key_der), regenerated) = match existing {
            Some(pair) => (pair, false),
            None => {
                // İlk açılışta dosya yoktur; bu "yenilendi" sayılmaz, uyarı gösterilmez.
                let had_files = cert_path.exists() || key_path.exists();
                // Bozuk dosyalar silinmez; kenara alınır (tanılama için).
                let stamp = crate::util::now_millis();
                for path in [&cert_path, &key_path] {
                    if path.exists() {
                        let _ = fs::rename(path, path.with_extension(format!("corrupt-{stamp}")));
                    }
                }
                let CertifiedKey { cert, key_pair } =
                    rcgen::generate_simple_self_signed(vec!["ekosistem.local".to_string()])?;
                let c = cert.der().as_ref().to_vec();
                let k = key_pair.serialize_der();
                crate::util::write_atomic(&cert_path, &c)?;
                crate::util::write_atomic(&key_path, &k)?;
                ((c, k), had_files)
            }
        };
        let fingerprint = sha256_hex(&cert_der);
        Ok(Self {
            id: meta.id,
            name: meta.name,
            cert_der,
            key_der,
            fingerprint,
            regenerated,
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
        crate::util::write_atomic(
            &dir.join("identity.json"),
            &serde_json::to_vec_pretty(&meta)?,
        )?;
        Ok(())
    }

    fn config_from(cert_der: Vec<u8>, key_der: Vec<u8>) -> Result<rustls::ServerConfig> {
        crate::ensure_crypto_provider();
        let certs = vec![rustls::pki_types::CertificateDer::from(cert_der)];
        let key = rustls::pki_types::PrivateKeyDer::Pkcs8(rustls::pki_types::PrivatePkcs8KeyDer::from(
            key_der,
        ));
        let mut config = rustls::ServerConfig::builder()
            .with_no_client_auth()
            .with_single_cert(certs, key)?;
        config.alpn_protocols = vec![b"http/1.1".to_vec()];
        Ok(config)
    }

    /// TLS sunucusu için rustls yapılandırması (yalnız bu sertifikayla).
    pub fn tls_server_config(&self) -> Result<rustls::ServerConfig> {
        Self::config_from(self.cert_der.clone(), self.key_der.clone())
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

    #[test]
    fn only_a_damaged_certificate_counts_as_regenerated() {
        let dir = tempfile::tempdir().unwrap();
        let first = Identity::load_or_create(dir.path(), "PC").unwrap();
        assert!(!first.regenerated, "ilk kurulumda uyarı gösterilmemeli");
        assert!(!Identity::load_or_create(dir.path(), "PC").unwrap().regenerated);
        fs::write(dir.path().join("cert.der"), b"bozuk").unwrap();
        let renewed = Identity::load_or_create(dir.path(), "PC").unwrap();
        assert!(renewed.regenerated);
        assert_eq!(renewed.id, first.id);
        assert_ne!(renewed.fingerprint, first.fingerprint);
    }
}
