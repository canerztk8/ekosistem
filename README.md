# Ekosistem

Android (Xiaomi) telefon ile Windows bilgisayar arasında, aynı Wi-Fi üzerinden doğrudan
dosya ve metin aktarımı. AirDrop benzeri: eşleşme bir kere yapılır, sonra tek tıkla gönderilir.
İnternet kullanılmaz; her şey yerel ağdadır.

## Nasıl çalışır

| Konu | Yaklaşım |
|---|---|
| Bağlantı | Cihazlar doğrudan birbirine bağlanır (HTTPS, kapı 43110); sunucu yok |
| Keşif | mDNS (`_ekosistem._tcp`) + UDP yayın yedeği (kapı 43111) |
| Eşleşme | Tek seferlik 6 haneli kod (PIN); sonrası kalıcı, her eşleşme tek tek onaylanır |
| Güvenlik | Kendinden imzalı sertifika + parmak izi sabitleme, aktarımlar şifreli ve gizli anahtar korumalı |
| Bütünlük | Her dosya akış halinde aktarılır ve SHA-256 özeti iki tarafta karşılaştırılır |
| Boşta tüketim | Telefonda arka plan servisi yok; bilgisayarda pencere kapalıyken WebView hiç çalışmaz |

Ayrıntılı protokol: [`docs/PROTOCOL.md`](docs/PROTOCOL.md). Plan ve kararlar: [`PLAN.md`](PLAN.md).

## Kurulum

### Windows

1. `desktop/target/release/bundle/nsis/Ekosistem_0.1.0_x64-setup.exe` çalıştırılır.
2. İlk açılışta Windows Güvenlik Duvarı uyarısında **"İzin ver"** denir (Özel ve Genel işaretli).
   Bu izin verilmezse uygulama penceresinde uyarı bandı görünür; oradaki **"İzin ver"** düğmesi
   izni ekler (Windows yönetici onayı ister). İzin olmadan telefon bilgisayarı göremez.
3. SmartScreen uyarısında "Daha fazla bilgi" → "Yine de çalıştır" (uygulama henüz imzalı değil).

Uygulama başlangıçta görev çubuğundaki bildirim alanında (tepsi) durur. Pencere açıldığında
görünür, kapatıldığında yalnızca tepside küçük bir süreç kalır.

### Android

1. `android/app/build/outputs/apk/debug/app-debug.apk` telefona kopyalanıp açılır
   ("Bilinmeyen kaynaklardan yükleme" izni istenirse verilir).
2. Uygulama açılır; bildirim izni verilir (gönderim bildirimi için).

Bu bir geliştirme (debug) derlemesidir: yayımlama imzası yoktur, yalnızca kendi telefonunuz için geçerlidir.

## Kullanım

**Bilgisayardan telefona dosya göndermek**

1. Telefonda Ekosistem uygulamasını açık tutun (alıcı yalnızca bu ekran açıkken dinler).
2. Bilgisayarda tepsideki simgeye tıklayın → "Gönder" sekmesi → dosyaları seçin → telefonu seçin.
3. Dosyalar telefona iner: resimler Galeri'de `Pictures/Ekosistem`, videolar `Movies/Ekosistem`,
   diğerleri `İndirilenler/Ekosistem` altında.

**Telefondan bilgisayara dosya/metin göndermek**

1. Herhangi bir uygulamada Paylaş → **Ekosistem** seçin.
2. Listeden bilgisayarı seçin. Aktarım bitene kadar ekran açık kalır; uygulamadan ayrılsanız
   da gönderim arka planda sürer ve bildirimle biter.
3. Bilgisayara dosyalar `İndirilenler\Ekosistem` klasörüne iner; paylaşılan metin panoya kopyalanır.

**Eşleştirme (bir kere)**

- Telefondan başlatılırsa: telefondaki cihaza "Eşleştir" denir, bilgisayarın sağ altında
  beliren banda yazan kod telefona girilir.
- Bilgisayardan başlatılırsa: bilgisayarda cihaza "Eşleştir" denir, telefon ekranında
  beliren kod bilgisayara girilir.
- Eşleşme kalıcıdır; "Eşleşmeyi kaldır" ile silinir.

## Ağ sorunu olduğunda

- İki cihaz da **aynı** Wi-Fi'ye bağlı olmalı. Misafir ağlarında ve "İstemci izolasyonu"
  açık yönlendiricilerde cihazlar birbirini göremez.
- Cihaz listede görünmüyorsa "IP ekle" ile diğer cihazın adresi elle girilebilir
  (bilgisayardaki Ekosistem penceresinde yazar; örneğin `192.168.1.20:43110`).

## Kaynak kullanımı

- **Telefon:** alıcı yalnızca uygulama ekranı görünürken çalışır; ekran kapanınca 15 saniye
  içinde tamamen durur. Sabit arka plan servisi, boot alıcısı ya da sabit bildirim yoktur.
  Gönderim sırasında kısa ömürlü bir ön plan servisi (`dataSync`) çalışır.
- **Bilgisayar:** tepsideki Rust süreci dinleme dışında hiçbir şey yapmaz; pencere kapatılınca
  WebView2 süreçleri sonlanır. mDNS duyurusu yalnızca pencere açıkken yapılır. UDP duyurularını
  bekleyen küçük bir iş parçacığı çekirdekte engellenerek bekler; boştayken işlemci kullanmaz.

## Derleme (geliştirici)

Gerekenler: Rust (stable, MSVC), Visual Studio Build Tools 2022 + Windows SDK, WebView2,
Android SDK (platform 35, build-tools 35), JDK 21, Gradle 8.14.

```bash
# Windows uygulaması + NSIS kurulum paketi
cd desktop
npx tauri build             # çıktı: target/release/bundle/nsis/

# Android (Gradle kurulu değilse ./gradlew da çalışır, sürümü kendisi indirir)
cd android
gradle assembleDebug        # çıktı: app/build/outputs/apk/debug/app-debug.apk
gradle testDebugUnitTest
```

## Proje yapısı

```text
docs/PROTOCOL.md        iki uygulamanın ortak dili
desktop/core/           Rust çekirdek: kimlik, eşleşme, aktarım, keşif (bağımsız, testli)
desktop/src-tauri/      Tauri 2 masaüstü uygulaması (tepsi, pencere, bildirim bandı)
desktop/ui/             Masaüstü arayüzü (HTML/CSS/JS, derleme adımı yok)
android/                Android uygulaması (Kotlin + Compose + NanoHTTPD + OkHttp)
```

## Güvenlik notu

- Eşleşmemiş bir cihaz hiçbir dosya gönderemez; eşleşme için karşı cihazın ekranındaki
  kodun elle girilmesi gerekir.
- Eşleşme sonrası her bağlantı cihazın sertifikası parmak iziyle doğrulanır; sertifika
  değişirse (cihaz verisi sıfırlanırsa) eşleşme yenilenmelidir.
- Aktarımlar yerel ağda şifreli yapılır; dış ağa hiçbir veri gitmez.
