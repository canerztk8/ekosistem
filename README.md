# Ekosistem

Android (Xiaomi) telefon ile Windows bilgisayar arasında, aynı Wi-Fi üzerinden doğrudan
dosya ve metin aktarımı. AirDrop benzeri: eşleşme bir kere yapılır, sonra tek tıkla gönderilir.
Dosya aktarımı internet kullanmaz; her şey yerel ağdadır. Tek dış bağlantı, günde bir kez
yapılan güncelleme kontrolüdür (GitHub; uygulamalardan kapatılabilir).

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

**Dil:** Her iki uygulama da varsayılan olarak İngilizce. Türkçe seçilebilir: bilgisayarda
Ayarlar → Language, telefonda sağ üstteki ⋮ menüsü → Language. Çekirdekler (Rust/Kotlin)
her zaman İngilizce mesaj üretir; arayüz katmanı seçili dile çevirir.

## Kurulum

Kurulum dosyaları GitHub'daki [Releases](https://github.com/canerztk8/ekosistem/releases)
sayfasındadır. Yeni sürüm çıktığında her iki uygulama da bunu kendisi bildirir:

- **Windows:** Settings → **Check for updates** (ya da açılışta çıkan bildirim) güncellemeyi indirir,
  imzasını doğrular ve kurar; uygulama yeniden başlatılır.
- **Android:** ⋮ → **Check for updates** yeni sürümü indirir; kurulum için Android tek dokunuşla
  onay ister (ilk kez "bilinmeyen kaynaklardan kurma" izni verilir).

### Windows

1. `Ekosistem_0.1.0_x64-setup.exe` çalıştırılır (Releases'ten indirilir ya da yerel derlemede
   `desktop/target/release/bundle/nsis/` altındadır).
2. İlk açılışta Windows Güvenlik Duvarı uyarısında **"İzin ver"** denir (Özel ve Genel işaretli).
   Bu izin verilmezse uygulama penceresinde uyarı bandı görünür; oradaki **"İzin ver"** düğmesi
   izni ekler (Windows yönetici onayı ister). İzin olmadan telefon bilgisayarı göremez.
3. SmartScreen uyarısında "Daha fazla bilgi" → "Yine de çalıştır" (uygulama henüz imzalı değil).

Uygulama başlangıçta görev çubuğundaki bildirim alanında (tepsi) durur. Pencere açıldığında
görünür, kapatıldığında yalnızca tepside küçük bir süreç kalır.

### Android

1. Releases'teki `Ekosistem-<sürüm>.apk` telefona indirilip açılır
   ("Bilinmeyen kaynaklardan yükleme" izni istenirse verilir).
2. Uygulama açılır; bildirim izni verilir (gönderim bildirimi için).

APK kalıcı bir yayın anahtarıyla imzalanır; bu yüzden sonraki sürümler uygulama silinmeden kurulur.

## Kullanım

**Bilgisayardan telefona dosya göndermek**

1. Telefonda Ekosistem uygulamasını açık tutun (alıcı yalnızca bu ekran açıkken dinler).
2. Bilgisayarda tepsideki simgeye tıklayın → "Send" sekmesi → dosyaları seçin → telefonu seçin.
3. Pencerenin üstünde büyük bir ilerleme paneli açılır: yüzde, hız ve kalan süre canlı güncellenir.
   **Cancel** ile gönderim iptal edilir; yarım dosya karşı tarafta silinir.
4. Dosyalar telefona iner: resimler Galeri'de `Pictures/Ekosistem`, videolar `Movies/Ekosistem`,
   diğerleri `İndirilenler/Ekosistem` altında. Uygulamadaki "Received in this session"
   listesinde her dosyanın yanında **hangi saatte alındığı** ve **hangi klasöre kaydedildiği** yazar;
   **Open** ile açılır, **Share** ile başka birine (başka uygulama/kişi) gönderilir,
   **Delete** ile silinir.

**Telefondan bilgisayara dosya/metin göndermek**

1. Herhangi bir uygulamada Paylaş → **Ekosistem** seçin.
2. Listeden bilgisayarı seçin. Ekranda yüzde, hız ve kalan süre görünür; **Cancel transfer**
   ile iptal edilir. Aktarım bitene kadar ekran açık kalır; uygulamadan ayrılsanız da gönderim
   arka planda sürer ve bildirimde yüzdeyle izlenir.
3. Bilgisayara dosyalar `İndirilenler\Ekosistem` klasörüne iner; paylaşılan metin panoya kopyalanır.

**Eşleştirme (bir kere)**

- Telefondan başlatılırsa: telefondaki cihaza "Pair" denir, bilgisayarın sağ altında
  beliren banda yazan kod telefona girilir.
- Bilgisayardan başlatılırsa: bilgisayarda cihaza "Pair" denir, telefon ekranında
  beliren kod bilgisayara girilir.
- Eşleşme kalıcıdır; "Unpair" ile silinir. Eşleşmiş cihaza kendi adınızı verebilirsiniz
  (telefonda "Rename", bilgisayarda cihaz satırındaki ad): ad yalnızca kendi cihazınızda görünür,
  boş bırakılırsa cihazın bildirdiği ad kullanılır.

## Ağ sorunu olduğunda

- İki cihaz da **aynı** Wi-Fi'ye bağlı olmalı. Misafir ağlarında ve "İstemci izolasyonu"
  açık yönlendiricilerde cihazlar birbirini göremez.
- Cihaz listede görünmüyorsa "IP ekle" ile diğer cihazın adresi elle girilebilir
  (bilgisayardaki Ekosistem penceresinde yazar; örneğin `192.168.1.20:43110`).

## Kaynak kullanımı

- **Telefon:** alıcı yalnızca uygulama ekranı görünürken çalışır; ekran kapanınca 15 saniye
  içinde tamamen durur. Sabit arka plan servisi, boot alıcısı ya da sabit bildirim yoktur.
  İstisna: dosya alınırken ekran açık tutulur ve aktarım bitene kadar alıcı kapatılmaz
  (yarım film kalmasın). Gönderim sırasında kısa ömürlü bir ön plan servisi (`dataSync`) çalışır.
- **Bilgisayar:** tepsideki Rust süreci dinleme dışında hiçbir şey yapmaz; pencere kapatılınca
  WebView2 süreçleri sonlanır. mDNS duyurusu yalnızca pencere açıkken yapılır. UDP duyurularını
  bekleyen küçük bir iş parçacığı çekirdekte engellenerek bekler; boştayken işlemci kullanmaz.

## Derleme (geliştirici)

Gerekenler: Rust (stable, MSVC), Visual Studio Build Tools 2022 + Windows SDK, WebView2,
Android SDK (platform 35, build-tools 35), JDK 21, Gradle 8.14.

Not: Gradle 8.14.8'in gömülü Kotlin derleyicisi dört parçalı Java sürümlerini (ör. 25.0.4.1)
okuyamıyor; `JAVA_HOME` JDK 21'i göstersin (Gradle gerekirse kendisi `~/.gradle/jdks` altına indirir).

```bash
# Yeni sürümü derleyip GitHub Releases'e yükler (sürüm numarası iki yerde artırılır, RELEASE_NOTES.md yazılır)
scripts/release.sh

# Yalnızca Windows: imzalı kurulum dosyası + latest.json
desktop/build-release.sh

# Yalnızca Android
cd android && ./gradlew assembleRelease testDebugUnitTest
```

**Yayın anahtarları (yedeği zorunlu):** Android imzası `android/keystore/` + `android/keystore.properties`,
Windows güncelleme imzası `desktop/.keys/` altındadır. Bunlar depoya girmez. Kaybedilirse mevcut
kullanıcılar uygulamayı silip yeniden kurmak zorunda kalır.

## Lisans

MIT — bkz. [LICENSE](LICENSE).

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
