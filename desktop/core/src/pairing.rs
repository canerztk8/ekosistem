//! Eşleşme kriptografisi (protokol v2): anlık ECDH anahtarları, taahhüt ve doğrulama kodu.
//!
//! Amaç, eşleşme sırasında ortadaki adamı (MITM) ele vermek. Yalnızca ekranda gösterilen
//! 6 basamaklı kodu iki taraf da hesaplar; kullanıcı iki ekranı karşılaştırır. Kod,
//! iki tarafın da özel anahtarını bildiği anlık ECDH ortak sırrına bağlıdır:
//! - Araya giren biri kendi anahtarını yerine koyarsa iki ekran farklı kod gösterir.
//! - Ortak anahtarları olduğu gibi aktarırsa kodlar uyuşur ama ortak sırrı bilemez;
//!   Bearer sırrı da bu ortak sırdan türetildiği için aktarımdan dışarıda kalır.
//!
//! Taahhüt (commit) saldırganın kurbanın anahtarını gördükten sonra kendi anahtarını
//! "otturmasını" (iki kodu çakıştırmasını) engeller: taraf, karşı tarafın anahtarını
//! görmeden önce kendi anahtarının özetini gönderir.

use ring::error::Unspecified;
use ring::rand::SecureRandom;
use ring::{agreement, digest, rand};
use serde::{Deserialize, Serialize};

/// Doğrulama kodu için sabit ayırıcı.
const CODE_LABEL: &[u8] = b"ekosistem-pair-code-v2";
/// Bearer sırrı için sabit ayırıcı.
const SECRET_LABEL: &[u8] = b"ekosistem-pair-secret-v2";

/// Eşleşme tarafının anlık anahtarı; ortak sırrı yalnızca [`Ephemeral::agree`] ile açığa çıkarır.
pub struct Ephemeral {
    private: Option<agreement::EphemeralPrivateKey>,
    public: Vec<u8>,
    nonce: [u8; 32],
}

impl Ephemeral {
    pub fn generate() -> Result<Self, Unspecified> {
        let rng = rand::SystemRandom::new();
        let private = agreement::EphemeralPrivateKey::generate(&agreement::ECDH_P256, &rng)?;
        let public = private.compute_public_key()?;
        let public_bytes = public.as_ref().to_vec();
        let mut nonce = [0u8; 32];
        rng.fill(&mut nonce)?;
        Ok(Self {
            private: Some(private),
            public: public_bytes,
            nonce,
        })
    }

    /// X9.62 sıkıştırılmamış genel anahtar (65 bayt).
    pub fn public_key(&self) -> &[u8] {
        &self.public
    }

    pub fn nonce(&self) -> &[u8; 32] {
        &self.nonce
    }

    /// `SHA-256(genel anahtar ‖ nonce)`; genel anahtar açıklanmadan önce gönderilir.
    pub fn commit(&self) -> Vec<u8> {
        commit_of(&self.public, &self.nonce)
    }

    /// Anlık özel anahtarla ECDH; 32 baytlık ortak sır. Özel anahtar tek kullanımlıktır.
    pub fn agree(&mut self, peer_public: &[u8]) -> Result<[u8; 32], Unspecified> {
        let private = self.private.take().ok_or(Unspecified)?;
        agree(private, peer_public)
    }
}

pub fn commit_of(public: &[u8], nonce: &[u8; 32]) -> Vec<u8> {
    let mut h = digest::Context::new(&digest::SHA256);
    h.update(public);
    h.update(nonce);
    h.finish().as_ref().to_vec()
}

/// Anlık özel anahtar ile karşı tarafın genel anahtarı arasında ECDH (P-256).
pub fn agree(
    private: agreement::EphemeralPrivateKey,
    peer_public: &[u8],
) -> Result<[u8; 32], Unspecified> {
    let peer = agreement::UnparsedPublicKey::new(&agreement::ECDH_P256, peer_public);
    agreement::agree_ephemeral(private, &peer, |shared| {
        // P-256 ECDH ortak sırrı her zaman 32 bayttır (x koordinatı).
        let mut out = [0u8; 32];
        out.copy_from_slice(shared);
        out
    })
}

fn shared_input(
    label: &[u8],
    shared: &[u8; 32],
    initiator_nonce: &[u8; 32],
    acceptor_nonce: &[u8; 32],
    initiator_fp: &str,
    acceptor_fp: &str,
) -> Vec<u8> {
    // Alanlar sabit uzunlukta (nonce 32 bayt, parmak izi 64 ASCII) olduğu için ayırıcıya
    // gerek yok; yalnızca etiket girdiyi diğer kullanımlardan ayırır.
    let mut v = Vec::with_capacity(label.len() + 32 * 3 + 128);
    v.extend_from_slice(label);
    v.extend_from_slice(shared);
    v.extend_from_slice(initiator_nonce);
    v.extend_from_slice(acceptor_nonce);
    v.extend_from_slice(initiator_fp.as_bytes());
    v.extend_from_slice(acceptor_fp.as_bytes());
    v
}

/// İki ekranda gösterilen 6 basamaklı kod.
pub fn code(
    shared: &[u8; 32],
    initiator_nonce: &[u8; 32],
    acceptor_nonce: &[u8; 32],
    initiator_fp: &str,
    acceptor_fp: &str,
) -> String {
    let input = shared_input(
        CODE_LABEL,
        shared,
        initiator_nonce,
        acceptor_nonce,
        initiator_fp,
        acceptor_fp,
    );
    let d = digest::digest(&digest::SHA256, &input);
    let mut head = [0u8; 8];
    head.copy_from_slice(&d.as_ref()[..8]);
    format!("{:06}", u64::from_be_bytes(head) % 1_000_000)
}

/// Bearer sırrı (64 onaltılık); iki taraf da aynı girdilerden türetir, ağda hiç iletilmez.
pub fn secret(
    shared: &[u8; 32],
    initiator_nonce: &[u8; 32],
    acceptor_nonce: &[u8; 32],
    initiator_fp: &str,
    acceptor_fp: &str,
    initiator_id: &str,
    acceptor_id: &str,
) -> String {
    let mut input = shared_input(
        SECRET_LABEL,
        shared,
        initiator_nonce,
        acceptor_nonce,
        initiator_fp,
        acceptor_fp,
    );
    // Kimlikler değişken uzunlukta: uzunluk öneki ile eklenir ki "ab"+"c" ile "a"+"bc" ayrışsın.
    for id in [initiator_id, acceptor_id] {
        input.extend_from_slice(&(id.len() as u32).to_le_bytes());
        input.extend_from_slice(id.as_bytes());
    }
    hex::encode(digest::digest(&digest::SHA256, &input))
}

/// `POST /v1/pair/verify` gövdesi: başlatan genel anahtarını ve nonce'ını açıklar.
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PairVerifyRequest {
    pub id: String,
    pub commit: String,
    pub public_key: String,
    pub nonce: String,
}

/// 64 onaltılık karakterli parmak izi; eşleşme kayıtlarına yalnızca bu biçim kabul edilir.
pub fn is_fingerprint(s: &str) -> bool {
    s.len() == 64 && s.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

/// 32 baytlık nonce ya da 65 baytlık genel anahtar gibi onaltılık alanları çözer.
pub fn parse_hex<const N: usize>(s: &str) -> Option<[u8; N]> {
    let bytes = hex::decode(s).ok()?;
    let mut out = [0u8; N];
    if bytes.len() != N {
        return None;
    }
    out.copy_from_slice(&bytes);
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn both_sides_derive_same_code_and_secret() {
        let mut i = Ephemeral::generate().unwrap();
        let mut a = Ephemeral::generate().unwrap();
        let si = i.agree(a.public_key()).unwrap();
        let sa = a.agree(i.public_key()).unwrap();
        assert_eq!(si, sa);
        assert_eq!(
            code(&si, i.nonce(), a.nonce(), "aa", "bb"),
            code(&sa, i.nonce(), a.nonce(), "aa", "bb")
        );
        let s1 = secret(&si, i.nonce(), a.nonce(), "aa", "bb", "id-i", "id-a");
        let s2 = secret(&sa, i.nonce(), a.nonce(), "aa", "bb", "id-i", "id-a");
        assert_eq!(s1, s2);
        assert_eq!(s1.len(), 64);
        assert!(code(&si, i.nonce(), a.nonce(), "aa", "bb").len() == 6);
    }

    #[test]
    fn code_changes_with_either_key_or_fingerprint() {
        let mut i = Ephemeral::generate().unwrap();
        let a1 = Ephemeral::generate().unwrap();
        let a2 = Ephemeral::generate().unwrap();
        let s1 = i.agree(a1.public_key()).unwrap();
        let mut i2 = Ephemeral::generate().unwrap();
        let s2 = i2.agree(a2.public_key()).unwrap();
        let base = code(&s1, i.nonce(), a1.nonce(), "aa", "bb");
        assert_ne!(base, code(&s2, i2.nonce(), a2.nonce(), "aa", "bb"));
        assert_ne!(base, code(&s1, i.nonce(), a1.nonce(), "aa", "cc"));
        assert_ne!(base, code(&s1, i.nonce(), a1.nonce(), "ab", "bb"));
    }

    #[test]
    fn private_key_is_single_use() {
        let mut i = Ephemeral::generate().unwrap();
        let a = Ephemeral::generate().unwrap();
        assert!(i.agree(a.public_key()).is_ok());
        assert_eq!(i.agree(a.public_key()).unwrap_err(), Unspecified);
    }

    #[test]
    fn commit_binds_key_and_nonce() {
        let e = Ephemeral::generate().unwrap();
        let c = e.commit();
        assert_eq!(c, commit_of(e.public_key(), e.nonce()));
        assert_ne!(c, commit_of(e.public_key(), &[7u8; 32]));
        assert!(is_fingerprint("ab".repeat(32).as_str()));
        assert!(!is_fingerprint(""));
        assert!(!is_fingerprint("AB".repeat(32).as_str()));
    }
}
