//! Arayüz metinleri: İngilizce varsayılan, Türkçe seçenek. Çekirdek (`ekosistem-core`)
//! kullanıcıya gösterilebilecek mesajları İngilizce üretir; burada gerektiğinde çevrilir.

/// Kayıtlı dile göre metni seçer.
pub fn tr<'a>(lang: &str, en: &'a str, tr_text: &'a str) -> &'a str {
    if lang == "tr" {
        tr_text
    } else {
        en
    }
}

/// İngilizce arayüzde de ham bağlantı hatası (URL'li reqwest metni) yerine anlaşılır bir cümle.
fn english(m: &str) -> String {
    let network = |t: &str| t.starts_with("error sending request") || t.starts_with("error decoding response");
    if m == "the device was not found" {
        return "Device not found. Make sure the app is open on the other device and both are on the same Wi-Fi.".into();
    }
    if m.starts_with("could not connect to the device") {
        return "Could not connect to the device (it is off or on another network)".into();
    }
    if network(m) {
        return "The connection was lost. Check that the app is open on the other device.".into();
    }
    match m.strip_prefix('\'').and_then(|r| r.split_once("' could not be sent: ")) {
        Some((name, text)) => format!("'{name}' could not be sent: {}", english(text)),
        None => m.to_string(),
    }
}

/// Çekirdekten gelen hata mesajını arayüz diline çevirir. Bilinmeyen mesajlar olduğu gibi kalır.
pub fn localize_error(lang: &str, message: &str) -> String {
    let m = message.trim();
    if lang != "tr" {
        return english(m);
    }
    for (en, tr_text) in [
        ("the other device declined the transfer", "Karşı cihaz aktarımı reddetti."),
        ("transfer cancelled", "Gönderim iptal edildi"),
        ("no files to send", "Gönderilecek dosya yok"),
        ("name must be 1-32 characters", "Ad 1-32 karakter olmalı"),
        ("name must be at most 32 characters", "Ad en fazla 32 karakter olmalı"),
        ("device is not paired", "Cihaz eşleşmemiş"),
        ("the other device runs an older Ekosistem; update it to pair", "Karşı cihazda Ekosistem'in eski sürümü çalışıyor; eşleşmek için güncelleyin"),
        ("pairing was not started", "Eşleşme başlatılmadı"),
        ("the other device did not present a valid certificate fingerprint", "Karşı cihaz geçerli bir sertifika parmak izi sunmadı"),
        ("the other device's pairing key is invalid", "Karşı cihazın eşleşme anahtarı geçersiz"),
        ("the other device declined the pairing", "Karşı cihaz doğrulama kodunu onaylamadı"),
        ("the other device no longer has this pairing; pair again", "Karşı cihaz bu eşleşmeyi artık tanımıyor; yeniden eşleşin"),
        ("the other device's certificate changed; pair again", "Karşı cihazın sertifikası değişmiş; yeniden eşleşin"),
        ("wrong or expired pairing code", "Eşleşme kodu hatalı ya da süresi dolmuş"),
        ("the pairing request expired; start again", "Eşleşme isteğinin süresi doldu; yeniden başlatın"),
        ("too many pairing attempts; wait ten minutes and try again", "Çok fazla eşleşme denemesi; on dakika sonra yeniden deneyin"),
        ("the device was not found", "Cihaz bulunamadı. Uygulamanın karşı cihazda açık ve iki cihazın aynı Wi-Fi'te olduğundan emin olun."),
    ] {
        if m == en {
            return tr_text.to_string();
        }
    }
    if let Some(rest) = m.strip_prefix("not enough free space on the other device") {
        return format!("Karşı cihazda yeterli boş alan yok{rest}");
    }
    if let Some((name, text)) = m
        .strip_prefix('\'')
        .and_then(|r| r.split_once("' could not be sent: "))
    {
        return format!("'{name}' gönderilemedi: {}", localize_error(lang, text));
    }
    // Bağlantı hataları: ayrıntı (reqwest metni) kullanıcı için anlamsız olduğundan atılır.
    if m.starts_with("could not connect to the device") {
        return "Cihaza bağlanılamadı (kapalı ya da başka ağda)".into();
    }
    if m.starts_with("error sending request") || m.starts_with("error decoding response") {
        return "Cihazla bağlantı kesildi. Karşı cihazda uygulamanın açık olduğunu denetleyin.".into();
    }
    // Şablonlu mesajlar: İngilizce sabit parçaların arasındaki değerler korunur.
    if let Some(rest) = m.strip_prefix("the other device returned ") {
        return match rest.split_once(": ") {
            Some((code, text)) => format!("Karşı cihaz {code} döndürdü: {text}"),
            None => format!("Karşı cihaz {rest} döndürdü"),
        };
    }
    if let Some(text) = m.strip_prefix("invalid response: ") {
        return format!("Geçersiz yanıt: {text}");
    }
    if let Some((expected, got)) = m
        .strip_prefix("size mismatch: expected ")
        .and_then(|r| r.split_once(" bytes, received "))
    {
        return format!("Boyut uyuşmuyor: beklenen {expected} bayt, gelen {got}");
    }
    if let Some(path) = m.strip_suffix(" could not be read") {
        return format!("{path} okunamadı");
    }
    if let Some(path) = m.strip_suffix(" is not a file") {
        return format!("{path} bir dosya değil");
    }
    if let Some((name, rest)) = m.strip_prefix('\'').and_then(|r| r.split_once("' could not be sent (")) {
        return match rest.strip_suffix(')').and_then(|r| r.split_once("): ")) {
            Some((code, text)) => format!("'{name}' gönderilemedi ({code}): {text}"),
            None => format!("'{name}' gönderilemedi ({rest}"),
        };
    }
    if let Some(name) = m.strip_prefix('\'').and_then(|r| {
        r.strip_suffix("' arrived corrupted on the other device; the transfer was cancelled")
    }) {
        return format!("'{name}' karşı tarafa bozuk ulaştı; aktarım iptal edildi");
    }
    message.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;
    use ekosistem_core::PairingLost;

    #[test]
    fn translates_known_core_errors_to_turkish() {
        let tr = |m: &str| localize_error("tr", m);
        assert_eq!(tr("the other device declined the transfer"), "Karşı cihaz aktarımı reddetti.");
        assert_eq!(
            tr("could not connect to the device (it is off): x"),
            "Cihaza bağlanılamadı (kapalı ya da başka ağda)"
        );
        assert_eq!(
            tr("error sending request for url (https://192.168.0.101:43110/v1/transfer/x/files/f0)"),
            "Cihazla bağlantı kesildi. Karşı cihazda uygulamanın açık olduğunu denetleyin."
        );
        assert_eq!(tr("C:\\a.txt could not be read"), "C:\\a.txt okunamadı");
        assert_eq!(tr("C:\\a.txt is not a file"), "C:\\a.txt bir dosya değil");
        assert_eq!(
            tr("'foto.jpg' could not be sent (500): {\"error\":\"internal\"}"),
            "'foto.jpg' gönderilemedi (500): {\"error\":\"internal\"}"
        );
        assert_eq!(
            tr("size mismatch: expected 10 bytes, received 4"),
            "Boyut uyuşmuyor: beklenen 10 bayt, gelen 4"
        );
        assert_eq!(
            tr("'a' arrived corrupted on the other device; the transfer was cancelled"),
            "'a' karşı tarafa bozuk ulaştı; aktarım iptal edildi"
        );
        assert_eq!(
            tr("'a.mp4' could not be sent: error sending request for url (https://x/)"),
            "'a.mp4' gönderilemedi: Cihazla bağlantı kesildi. Karşı cihazda uygulamanın açık olduğunu denetleyin."
        );
        assert_eq!(
            localize_error("en", "'a.mp4' could not be sent: error sending request for url (https://x/)"),
            "'a.mp4' could not be sent: The connection was lost. Check that the app is open on the other device."
        );
        // Yeniden eşleşme gerektiren hatalar iki yönde de açıkça çevrilir.
        assert_ne!(tr(&PairingLost::Forgotten.to_string()), PairingLost::Forgotten.to_string());
        assert_ne!(tr(&PairingLost::CertificateChanged.to_string()), PairingLost::CertificateChanged.to_string());
        // Bilinmeyen mesaj değişmez.
        assert_eq!(tr("something else"), "something else");
        assert_eq!(
            localize_error("en", "the other device declined the transfer"),
            "the other device declined the transfer"
        );
    }

    #[test]
    fn picks_text_by_language() {
        assert_eq!(tr("tr", "Devices", "Cihazlar"), "Cihazlar");
        assert_eq!(tr("en", "Devices", "Cihazlar"), "Devices");
        assert_eq!(tr("", "Devices", "Cihazlar"), "Devices");
    }
}
