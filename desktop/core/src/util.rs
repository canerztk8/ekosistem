//! Küçük yardımcılar: özet, rastgele değerler, dosya adı temizleme, dayanıklı dosya yazımı.

use sha2::{Digest, Sha256};
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};
use uuid::Uuid;

/// Önce geçici dosyaya yazar, sonra adını değiştirir. Elektrik kesilirse ya da süreç ölürse
/// yarım bir dosya yerine önceki tam hâl kalır.
pub fn write_atomic(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let tmp = PathBuf::from(format!("{}.tmp", path.display()));
    std::fs::write(&tmp, bytes)?;
    std::fs::rename(&tmp, path)
}

/// JSON dosyasını okur. Ayrıştırılamıyorsa dosyayı `*.corrupt-<zaman>` adıyla kenara alır ve
/// `None` döner; uygulama bozuk bir ayar dosyası yüzünden açılmaz hâle gelmez.
pub fn read_json_or_quarantine<T: serde::de::DeserializeOwned>(path: &Path) -> Option<T> {
    let text = std::fs::read_to_string(path).ok()?;
    match serde_json::from_str::<T>(&text) {
        Ok(v) => Some(v),
        Err(e) => {
            let aside = PathBuf::from(format!(
                "{}.corrupt-{}",
                path.display(),
                now_millis()
            ));
            log::error!("{} okunamadı ({e}); {} içine taşındı ve yeniden oluşturulacak",
                path.display(), aside.display());
            let _ = std::fs::rename(path, aside);
            None
        }
    }
}

/// İki sırrın karşılaştırması; süre farkından sır hakkında bilgi sızdırmaz.
pub fn secret_equals(a: &str, b: &str) -> bool {
    let (a, b) = (a.as_bytes(), b.as_bytes());
    if a.len() != b.len() {
        return false;
    }
    a.iter().zip(b).fold(0u8, |diff, (x, y)| diff | (x ^ y)) == 0
}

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
            if is_unsafe_name_char(ch) {
                '_'
            } else {
                ch
            }
        })
        .collect();
    out = out.trim().trim_matches('.').to_string();
    if out.is_empty() {
        out = "file".to_string();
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

/// Denetim karakterleri, Windows'un yasakladığı işaretler ve kullanıcıyı yanıltan biçim
/// karakterleri (sağdan sola zorlaması `U+202E`, sıfır genişlikli karakterler) dosya adına girmez.
fn is_unsafe_name_char(ch: char) -> bool {
    ch.is_control()
        || r#"<>:"/\|?*"#.contains(ch)
        || matches!(
            ch,
            '\u{202A}'..='\u{202E}' | '\u{2066}'..='\u{2069}' | '\u{200B}'..='\u{200F}' | '\u{FEFF}'
        )
}

/// Windows'un aygıt adları olarak ayırdığı adlar (CON, NUL, COM1..COM9, LPT1..LPT9).
/// Windows üst simge rakamları da (COM¹, LPT²) aygıt adı sayar; bu yüzden yalnız ASCII'ye güvenilmez.
fn is_reserved_windows_name(stem: &str) -> bool {
    let upper = stem.to_uppercase();
    if matches!(upper.as_str(), "CON" | "PRN" | "AUX" | "NUL") {
        return true;
    }
    let numbered = |prefix: &str| {
        let rest = upper.strip_prefix(prefix);
        match rest {
            Some(rest) => rest.chars().count() == 1 && rest.chars().all(|c| c.is_numeric()),
            None => false,
        }
    };
    numbered("COM") || numbered("LPT")
}

/// Klasörün bulunduğu diskte çağıran kullanıcı için kullanılabilir bayt sayısı.
/// Windows dışında ya da öğrenilemezse `None` (denetim atlanır).
#[cfg(windows)]
pub fn available_bytes(dir: &Path) -> Option<u64> {
    use windows_sys::Win32::Storage::FileSystem::GetDiskFreeSpaceExW;
    let wide: Vec<u16> = dir.to_string_lossy().encode_utf16().chain(std::iter::once(0)).collect();
    let mut free: u64 = 0;
    // SAFETY: `wide` geçerli, null ile biten bir dizidir; diğer işaretçiler null bırakılabilir.
    let ok = unsafe {
        GetDiskFreeSpaceExW(
            wide.as_ptr(),
            &mut free as *mut u64 as *mut _,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
        )
    };
    (ok != 0).then_some(free)
}

#[cfg(not(windows))]
pub fn available_bytes(_dir: &Path) -> Option<u64> {
    None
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
        assert_eq!(sanitize_file_name("  ...  "), "file");
        assert_eq!(sanitize_file_name("CON.txt"), "_CON.txt");
        // Windows üst simge rakamlarını da aygıt adı sayar.
        assert_eq!(sanitize_file_name("COM¹.txt"), "_COM¹.txt");
        assert_eq!(sanitize_file_name("lpt²"), "_lpt²");
        assert_eq!(sanitize_file_name("COM10.txt"), "COM10.txt");
        // Sağdan sola zorlaması ve sıfır genişlikli karakterler adı yanıltmak için kullanılamaz.
        assert_eq!(sanitize_file_name("fatura\u{202E}fdp.exe"), "fatura_fdp.exe");
        assert_eq!(sanitize_file_name("a\u{200B}b\u{FEFF}.txt"), "a_b_.txt");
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
