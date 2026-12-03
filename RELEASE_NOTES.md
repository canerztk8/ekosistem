# v0.1.0 — İlk sürüm

Android telefon ile Windows bilgisayar arasında, aynı Wi-Fi üzerinden doğrudan dosya ve metin aktarımı. İnternet kullanılmaz.

## Android

- Alınan dosyalar "Received in this session" listesinde: alınma saati, kaydedildiği klasör, **Open / Share / Delete** düğmeleri.
- Gönderim ekranında yüzde, hız ve kalan süre; **Cancel transfer** ile iptal (yarım dosya karşı tarafta silinir).
- Büyük dosya alınırken ekran açık kalır; aktarım bitene kadar alıcı kapanmaz.
- Eşleşmiş cihazlara kendi adınızı verebilirsiniz (**Rename**).
- Varsayılan dil İngilizce; Türkçe seçilebilir (⋮ menüsü → **Language**).
- **⋮ → Check for updates**: yeni sürümü GitHub'tan indirip kurar. Açılışta günde bir kez otomatik kontrol edilir; menüden kapatılabilir.

## Windows

- Gönderim sırasında pencerenin üstünde ilerleme paneli: yüzde, hız, kalan süre ve **Cancel**.
- "builder error" düzeltildi: cihaz IPv6 adresiyle göründüğünde bağlantı kurulamıyordu.
- Eşleşmiş cihazlara ad verme (**Rename**), varsayılan İngilizce arayüz ve Türkçe seçeneği (**Settings → Language**).
- **Settings → Check for updates**: uygulama güncellemeyi indirir, imzasını doğrular ve kurar; açılışta günde bir kez otomatik kontrol edilir.

## Kurulum

- **Windows:** `Ekosistem_0.1.0_x64-setup.exe` dosyasını çalıştırın. Uygulama imzalı olmadığı için Windows SmartScreen uyarı verebilir ("Daha fazla bilgi" → "Yine de çalıştır").
- **Android:** `Ekosistem-0.1.0.apk` dosyasını telefona indirip açın ("Bilinmeyen kaynaklardan yükleme" izni gerekir).

Kaynak kodu MIT lisansıyla açık: https://github.com/canerztk8/ekosistem
