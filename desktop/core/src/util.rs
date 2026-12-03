//! Küçük yardımcılar: özet, rastgele değerler, dosya adı temizleme.

use sha2::{Digest, Sha256};
use std::path::Path;
use std::time::{SystemTime, UNIX_EPOCH};
use uuid::Uuid;

/// SHA-256 özeti, küçük harf onaltılık.
pub fn sha256_hex(data: &[u8]) -> String {
    hex::encode(Sha256::digest(data))
}

pub fn now_millis() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// 256 bit rastgele sır (64 onaltılık karakter).
pub fn random_secret() -> String {
    format!("{}{}", Uuid::new_v4().simple(), Uuid::new_v4().simple())
}

/// 6 basamaklı, sıfırla başlayabilen PIN.
pub fn new_pin() -> String {
    let b = *Uuid::new_v4().as_bytes();
    let n = u32::from_be_bytes([b[0], b[1], b[2], b[3]]) % 1_000_000;
    format!("{n:06}")
}

/// Dosya adından yol bileşenlerini ve Windows'ta geçersiz karakterleri temizler.
pub fn sanitize_file_name(name: &str) -> String {
    let base = name.rsplit(['/', '\\']).next().unwrap_or("").trim();
    let mut out: String = base
        .chars()
        .map(|ch| {
            if ch.is_control() || r#"<>:"/\|?*"#.contains(ch) {
                '_'
            } else {
                ch
            }
        })
        .collect();
    out = out.trim().trim_matches('.').to_string();
    if out.is_empty() {
        out = "dosya".to_string();
    }
    let stem: String = Path::new(&out)
        .file_stem()
        .and_then(|s| s.to_str())
        .map(str::to_string)
        .unwrap_or_else(|| out.clone());
    let ext = Path::new(&out)
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| format!(".{e}"))
        .unwrap_or_default();
    if out.chars().count() > 120 {
        let keep = 120usize.saturating_sub(ext.chars().count());
        let stem: String = stem.chars().take(keep).collect();
        out = format!("{stem}{ext}");
    }
    if is_reserved_windows_name(&stem) {
        out = format!("_{out}");
    }
    out
}

/// Windows'un aygıt adları olarak ayırdığı adlar (CON, NUL, COM1..COM9, LPT1..LPT9).
fn is_reserved_windows_name(stem: &str) -> bool {
    let upper = stem.to_ascii_uppercase();
    if matches!(upper.as_str(), "CON" | "PRN" | "AUX" | "NUL") {
        return true;
    }
    let numbered = |prefix: &str| {
        upper.len() == 4
            && upper.starts_with(prefix)
            && upper[3..].bytes().all(|b| b.is_ascii_digit())
    };
    numbered("COM") || numbered("LPT")
}

/// Aynı adlı dosya varsa `ad (2).uzanti` biçiminde benzersiz bir ad üretir.
pub fn unique_file_name(dir: &Path, name: &str) -> String {
    if !dir.join(name).exists() {
        return name.to_string();
    }
    let path = Path::new(name);
    let stem = path.file_stem().and_then(|s| s.to_str()).unwrap_or(name);
    let ext = path
        .extension()
        .and_then(|s| s.to_str())
        .map(|e| format!(".{e}"))
        .unwrap_or_default();
    for n in 2..10000 {
        let candidate = format!("{stem} ({n}){ext}");
        if !dir.join(&candidate).exists() {
            return candidate;
        }
    }
    format!("{stem}-{}{ext}", Uuid::new_v4().simple())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitizes_names() {
        assert_eq!(sanitize_file_name("foto.jpg"), "foto.jpg");
        assert_eq!(sanitize_file_name("../../etc/passwd"), "passwd");
        assert_eq!(sanitize_file_name("a:b?*c.txt"), "a_b__c.txt");
        assert_eq!(sanitize_file_name("klasor\\ad: ile?.jpg"), "ad_ ile_.jpg");
        assert_eq!(sanitize_file_name("  ...  "), "dosya");
        assert_eq!(sanitize_file_name("CON.txt"), "_CON.txt");
    }

    #[test]
    fn pin_is_six_digits() {
        for _ in 0..50 {
            let pin = new_pin();
            assert_eq!(pin.len(), 6);
            assert!(pin.chars().all(|c| c.is_ascii_digit()));
        }
    }
}
