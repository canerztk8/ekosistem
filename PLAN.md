# Ekosistem — Android ↔ Windows Dosya Aktarım Uygulaması: Plan

> Hedef: Xiaomi telefon ile Windows bilgisayar arasında, Apple ekosistemindeki gibi
> tek dokunuşla yazı, resim, video ve her tür dosyayı doğrudan aktaran bir uygulama.
> Şartlar: **kullanmadığında neredeyse hiç kaynak tüketmemesi** ve **sorunsuz çalışması**.
> Tarih: 2026-12-03

---

## 1. Özet kararlar

| Konu | Karar |
|---|---|
| Ağ yöntemi | Aynı yerel Wi-Fi üzerinden cihazdan cihaza **doğrudan HTTPS/TCP**. İnternet, hesap, bulut yok. |
| Cihazları bulma | **mDNS/DNS-SD** (`_ekosistem._tcp`) + yedeği **UDP broadcast** |
| Telefon uygulaması | **Kotlin + Jetpack Compose**. Paylaş menüsünden gönderir. |
| Bilgisayar uygulaması | **Rust + Tauri 2**, sistem tepsisinde tek `exe`. Her zaman açık, boşta %0 CPU. |
| Boşta tüketim | Bilgisayar: %0 CPU, yaklaşık 60 MB'a kadar RAM. Telefon: uygulama kapalıyken **sıfır**. |
| Güvenlik | HTTPS (kurulumda üretilen sertifika) + tek seferlik kod ile eşleşme |
| Apple benzeri deneyim | Eşleşmiş cihazlar için tekrar onay yok, bildirim/band ile kabul, otomatik klasöre kayıt |
| Geliştirme sırası | Önce ağ prototipi (en riskli kısım), sonra arayüz, sonra Xiaomi ayarları |

---

## 2. Varsayımlar

- Bilgisayar: Windows 10 veya 11; telefonla aynı yönlendiriciye bağlı (Wi-Fi ya da Ethernet).
- Telefon: Xiaomi / HyperOS (Global sürüm), Android 10 veya üzeri.
- İki cihaz da **evdeki aynı Wi-Fi'te**; misafir ağı kullanılmıyor.
- Kişisel kullanım: 1 telefon + 1 bilgisayar. Mimari çoklu cihaza açık, ama hedef değil.

Bu varsayımlardan biri yanlışsa (örneğin bilgisayar Linux ya da Mac ise) 5. ve 10. bölümler değişir.

---

## 3. Genel mimari

```
Telefon (Android)                              Bilgisayar (Windows)
┌───────────────────────────┐                  ┌─────────────────────────────┐
│ Paylaş menüsü → Ekosistem │                  │ Tepsi uygulaması (hep açık)  │
│  mDNS kayıt + tarama      │    mDNS / UDP    │  mDNS kayıt + tarama         │
│  HTTPS istemcisi (gönder) │ ←──────────────→ │  HTTPS sunucusu (dinler)     │
│  HTTPS sunucusu (alır)    │    HTTPS / TCP    │  HTTPS istemcisi (gönderir)  │
│  MediaStore ile kayıt     │ ←──────────────→ │  Kabul bandı / bildirim      │
└───────────────────────────┘                  │  Downloads\Ekosistem\        │
                                               └─────────────────────────────┘
```

İki taraf da **simetriktir**: her ikisi de hem sunucu (alır) hem istemci (gönderir).

- **Bilgisayar** her zaman dinler. Bu yüzden "telefondan bilgisayara" her zaman çalışır.
- **Telefon** yalnızca uygulama açıkken dinler. "Arka planda al" seçeneği açılırsa arka plan
  servisiyle de dinler (Bölüm 9). Bu seçenek **varsayılan olarak kapalıdır**; çünkü telefonun
  boşta tüketimini artırabilecek tek şey budur.

---

## 4. Neden bu yöntem?

| Yöntem | Değerlendirme |
|---|---|
| **Aynı Wi-Fi + doğrudan TCP** | ✔ En hızlı, en basit, en öngörülebilir. Tek şart: aynı ağ. |
| Wi-Fi Direct | Windows tarafı sürücüye bağımlı ve sorunlu; mevcut Wi-Fi bağlantısını düşürebilir. Apple'ın AirDrop için kullandığı çip özelliği (AWDL) Windows'ta yok. |
| Bluetooth | Saniyede 1–2 MB; fotoğraf ve video için kullanılamaz. |
| Bulut (Drive, Dropbox) | İnternet gerektirir, iki kez upload/download; Apple deneyimi değil. |
| WebRTC | Sinyal sunucusu ister; yerel ağda TCP'den daha karmaşık. |
| Uzak sunucu / VPN | Gereksiz karmaşıklık; "doğrudan" aktarım değildir. |

Apple'ın "AirDrop her yerde çalışır" hissini birebir kopyalamak mümkün değil; Apple bunu kendi
çipleriyle yapıyor. Windows + Android'de en yakın ve en güvenilir sonuç aynı Wi-Fi üzerinden
doğrudan bağlantıdır. Wi-Fi yoksa yedek plan: telefonun hotspot'unu açıp bilgisayarı ona bağlamak.
Bu durumda da internet gerekmez.

---

## 5. Dil ve teknoloji seçimi

### 5.1 Telefon: Kotlin + Jetpack Compose

Bunun dışında mantıklı bir seçenek yok. Java aynı işi görür ama daha hantaldir; Flutter ve
React Native ek bir motor yükler ve paylaş menüsü ile arka plan servisi gibi **tamamen yerel**
olması gereken parçalarda zayıftır.

| Parça | Kütüphane |
|---|---|
| Arayüz | Jetpack Compose, Material 3 |
| Zaman uyumsuz iş | Kotlin Coroutines + Flow |
| Cihaz bulma | `NsdManager` (sistemin mDNS hizmeti) + kendi UDP broadcast katmanı |
| Gönderici (istemci) | OkHttp (sertifika sabitleme ile) |
| Alıcı (sunucu) | NanoHTTPD (HTTPS modu) |
| Sertifika üretimi | BouncyCastle (`bcprov-jdk18on`) |
| Ayarlar | DataStore |
| Dosya kaydetme | MediaStore (Android 10+ için izin istemez) |
| Bildirimler | NotificationManager, ilerleme bildirimi |

**minimum SDK: 29 (Android 10).** Bu seviyede indirilen dosyalar depolama izni istemeden
kaydedilir ve paylaş menüsünden gelen içerikler `content://` adresinden doğrudan okunur.

### 5.2 Bilgisayar: Rust + Tauri 2 (önerilen)

Seçim kriteri "boşta neredeyse hiç tüketme" olduğu için tablo nettir. RAM değerleri yaklaşıktır.

| Seçenek | Boşta RAM | Boyut | Not |
|---|---|---|---|
| **Rust + Tauri 2** | **30–60 MB** (pencere kapalıyken) | 5–10 MB | Arayüz penceresi yalnızca açıkken WebView2 süreci çalışır |
| C# + WPF (.NET LTS) | 70–130 MB | 70–150 MB | Geliştirmesi hızlı, tamamen yerel; tüketim biraz yüksek |
| Go + Wails | 30–60 MB | 10–20 MB | Windows sistem API'lerine erişim zayıf |
| Kotlin Multiplatform | 150–300 MB | 100 MB+ | Tek dil avantajı var ama JVM boşta ağır |
| Electron | 250 MB+ | 150 MB+ | Şartı doğrudan bozar; kullanılmamalı |
| Flutter Desktop | 100 MB+ | 50 MB+ | Gereksiz ağır |

Rust bilmiyorsanız öğrenme eğrisi gerçektir. Bu durumda **C# + WPF** makul bir alternatiftir:
"çok az tüketme" şartı yine karşılanır, yalnızca biraz daha yüksek RAM ile.

| Parça | Kütüphane |
|---|---|
| Sunucu | `axum` + `tokio` + `rustls` + `axum-server` (TLS) |
| İstemci | `reqwest` (rustls, özel sertifika doğrulayıcı ile) |
| Sertifika üretimi | `rcgen` |
| Cihaz bulma | WinRT `Dnssd` API'si (`windows` crate): sistemin mDNS hizmetini kullanır. Yedek: `mdns-sd` |
| Tepsi ikonu | Tauri'nin yerleşik tepsi modülü |
| Bildirim | Tauri bildirim eklentisi + özel kabul bandı penceresi |
| Otomatik başlangıç | `tauri-plugin-autostart` |
| Tek örnek | `tauri-plugin-single-instance` |
| Arayüz | TypeScript + Svelte (ya da bildiğiniz React), Vite ile |

Not: Tauri arayüzü WebView2 kullanır. Windows 11'de hazır gelir; Windows 10'da kurulum
programı eksikse yükler.

---

## 6. Cihazları bulma (keşif)

**Birincil yöntem: mDNS/DNS-SD.** Her cihaz `_ekosistem._tcp.local.` adıyla kendini kaydeder.

- SRV kaydı: bağlantı noktası
- TXT kaydı: `id` (kurulum başına rastgele UUID), `name` (görünen ad), `platform`
  (`android` ya da `windows`), `version` (protokol sürümü)
- TXT kaydında **dosya adı, yol ya da kullanıcı bilgisi asla taşınmaz**.

Neden mDNS: sorguları **işletim sisteminin mDNS hizmeti** yanıtlar; uygulama süreci boşta
uyandırılmaz. Olaya dayalıdır, yoklama (polling) yoktur.

**Yedek yöntem: UDP broadcast.** Uygulama açıkken ve cihaz seçici ekrandayken sabit bir
bağlantı noktasına her 2 saniyede bir küçük bir JSON duyurusu gönderilir; karşı taraf kendi
duyurusuyla yanıt verir. Bazı yönlendiriciler ve bazı Xiaomi sürümleri mDNS'i düzgün iletmez;
bu yüzden iki yöntem de iki tarafta uygulanır ve bulunan cihazlar tek listede birleştirilir.

**Tarama ne zaman çalışır:**

- Bilgisayar: mDNS taraması ve UDP dinleyicisi sürekli açık (masrafsız).
- Telefon: yalnızca uygulama ön plandayken ya da bir aktarım sürerken.

---

## 7. Aktarım protokolü

Basit, sürümlü, HTTP tabanlı. İki taraf farklı dillerde yazılacağı için protokol
`docs/PROTOCOL.md` içinde bir sözleşme olarak tanımlanır; iki taraf da aynı sözleşmeyi uygular.

| İstek | Amaç |
|---|---|
| `GET /v1/info` | Cihaz adı, platform, protokol sürümü, eşleşme durumu |
| `POST /v1/pair` | İlk eşleşme: kod ile doğrulama, karşılıklı token üretimi |
| `POST /v1/transfer/prepare` | Gönderilecek dosyaların listesi (ad, boyut, MIME türü, dosya kimliği) |
| `POST /v1/transfer/{id}/accept` ve `/decline` | Alan tarafın yanıtı |
| `PUT /v1/transfer/{id}/files/{fileId}` | Dosyanın bayt akışı (dosya başına bir istek) |
| `POST /v1/transfer/{id}/done` | SHA-256 özetleri; alan taraf doğrular, oturumu kapatır |
| `GET /v1/health` | Canlılık kontrolü (yalnızca eşleşmiş cihazlar) |
| `POST /v1/clipboard` | Panoya metin (ek özellik) |

**Aktarım kuralları**

- Her dosya ayrı bir `PUT` isteğiyle **akış** halinde gönderilir; belleğe tamamı alınmaz.
  Boyut sınırı yoktur.
- İki taraf da aktarım sırasında **SHA-256** hesaplar; sonunda karşılaştırılır. Uyuşmazlıkta
  dosya silinir ve bir kez yeniden denenir.
- Aynı adlı dosya varsa otomatik yeniden adlandırma: `foto (2).jpg`.
- Yarım kalan dosyalar `.part` uzantısıyla yazılır, tamamlanınca adı düzelir. Böylece yarım
  bir dosya hiçbir zaman "tamamlanmış" gibi görünmez.
- Beklenen hız: Wi-Fi 5'te saniyede 20–40 MB, Wi-Fi 6'da daha yüksek. Çoğu telefonda asıl sınır
  telefonun depolama okuma hızıdır.

---

## 8. Güvenlik ve eşleşme

- **Her istekte HTTPS.** Sertifika her kurulumda rastgele üretilir; parmak izi ilk eşleşmede
  karşı tarafa kaydedilir ve sonraki her bağlantıda doğrulanır (sertifika sabitleme).
- **Eşleşme (tek seferlik):** Telefon bilgisayarı seçtiğinde bilgisayar ekranında bir kod
  belirir; telefon bu kodu yazar. Bundan sonra iki taraf birbirine "eşleşmiş" sayılır.
- **Eşleşmiş cihazlardan** gelen aktarımlar sorulmadan kabul edilir (Apple'daki "kişilerim"
  moduna benzer).
- **Eşleşmemiş cihazlar** için alan tarafta "Kabul et / Reddet" bandı çıkar. 15 saniye içinde
  yanıt gelmezse otomatik reddedilir.
- Eşleşmeden sonra her istek `Authorization: Bearer <token>` taşır. Token rastgele 256 bittir.
  Eşleşme ayarlardan tek tıkla kaldırılabilir; o anda karşı tarafın token'ı geçersiz olur.
- Ağda dinleyen bir kişi yalnızca cihaz adını ve protokol sürümünü görebilir; dosya adlarını göremez.

Bu düzey bir ev ağı için fazlasıyla yeterlidir. Amaç sıfır bilgi kanıtlaması değil; "ev ağındaki
başka bir cihaz dosyalarımı göremesin" garantisidir.

---

## 9. Android tarafı (Xiaomi'ye özel)

### 9.1 Telefondan bilgisayara gönderme (ana akış)

1. Herhangi bir uygulamada **Paylaş → Ekosistem**.
2. Uygulama açılır ve bilgisayarları listeler. 2 saniye içinde bulamazsa
   "Bilgisayar bulunamadı — aynı Wi-Fi'te mi?" mesajı ve **Yeniden dene** düğmesi çıkar.
3. Cihaza dokununca aktarım başlar; ilerleme bir bildirimle gösterilir. Kullanıcı uygulamadan
   ayrılsa bile aktarım bir **ön plan servisi** ile sürer (`dataSync` türü).

İzinler: **Gerekmiyor.** Paylaş menüsünden gelen içerikler `content://` adresinden okunur,
dosya kaydetme MediaStore ile yapılır. Depolama izni istemeyen bir uygulama Xiaomi'nin
güvenlik taramasından da daha kolay geçer.

### 9.2 Bilgisayardan telefona alma

- Uygulama açıkken: bildirim gelir, "Kabul et" ile telefonun
  **Download\Ekosistem** klasörüne kaydedilir. Resimler `Pictures\Ekosistem`,
  videolar `Movies\Ekosistem` içine gider; Galeri bunları hemen görür.
- Uygulama kapalıyken: telefon dinlemez. Bilgisayar tarafı "Telefon uyuyor, uygulamayı açın"
  der. İstenirse **Arka planda al** ayarı açılır (aşağıda).

### 9.3 "Arka planda al" seçeneği (isteğe bağlı, varsayılan kapalı)

Kullanıcı ⋮ menüsünden açarsa uygulama her zaman dinler (`ListenService`). Bunun bedeli:

- Kalıcı bir bildirim görünür ("Dinleniyor: bilgisayar bu telefona dosya gönderebilir").
- Ön plan servisinin türü `connectedDevice`'dır (yerel ağdaki cihazla bağlantı); `dataSync`
  Android 15'te 6 saatle sınırlı olduğu için sürekli dinlemeye uymaz.
- Boştayken zamanlayıcı çalışmaz, uyanıklık kilitleri tutulmaz. Olan yalnızca şunlardır: dinleyen
  bir soket, telefonun mDNS kaydı ve çoklu yayın kilidi. mDNS kaydını sistemin yanıtlayıcısı
  yürütür; ekran açıkkenki 2 saniyelik UDP duyurusu arka planda yapılmaz. Bu yüzden bilgisayar
  telefonu mDNS ile bulur; mDNS'in çalışmadığı bir ağda telefonun IP'si bilgisayara elle eklenir.
- Dosya gelirken Wi-Fi ve CPU uyanıklık kilitleri yalnızca aktarım boyunca tutulur.
- Telefon açılınca ve uygulama güncellenince dinleme yeniden başlar (`BootReceiver`).
- Xiaomi bu servisi varsayılan olarak **öldürür**. Çalışması için aşağıdaki ayarlar şarttır.

### 9.4 Kurulum rehberi

Ayar açılırken Xiaomi cihazda üç adımı, her cihazda Android pil muafiyetini gösteren bir pencere
çıkar. Ayarı açmayan kullanıcıya gösterilmez. Otomatik başlatma ve pil tasarrufu adımlarında düğme
ilgili ayar ekranını doğrudan açar; ekran açılamazsa uygulamanın ayarlar sayfasına düşülür.

| Adım | Ayar | Neden |
|---|---|---|
| 1 | **Otomatik başlatma: Açık** (Güvenlik uygulaması → İzinler → Otomatik başlatma) | Telefon yeniden başladıktan sonra servis kalksın |
| 2 | **Pil tasarrufu: Kısıtlama yok** (Uygulama bilgileri → Pil tasarrufu) | Arka planda öldürülmesin |
| 3 | **Son uygulamalar listesinde kilitle** | Listeden kaydırılıp kapatınca servis ölmesin |
| 4 | **Pil kısıtlaması olmadan çalışmaya izin ver** (Android pil optimizasyonundan muafiyet) | Telefon boştayken (Doze) ağ erişimi kesilmesin |

Üçüncü adım elle yapılır; açılacak bir ayar ekranı yoktur. Dördüncü adım tek dokunuşla Android'in
sistem penceresini açar. Xiaomi ekranlarının yolu HyperOS sürümüne göre değişebilir; her biri
`try/catch` ile sarılır.

### 9.5 Boşta tüketim

| Durum | Telefon |
|---|---|
| Uygulama kapalı | **Sıfır** — hiçbir şey çalışmaz |
| Uygulama açık, boşta | Çok düşük; yalnızca seçici ekrandayken tarama yapılır |
| "Arka planda al" açık | Düşük; dinleyen bir soket, mDNS kaydı ve çoklu yayın kilidi; zamanlayıcı ve uyanıklık kilidi yok. Hedef: **saatte %1'den az pil** (ölçülecek) |
| Aktarım sırasında | Orta; yalnızca aktarım boyunca Wi-Fi ve CPU uyanıklık kilitleri tutulur |

---

## 10. Windows tarafı

### 10.1 Tepsi uygulaması

- Oturum açılışında başlar, aynı anda tek örnek çalışır.
- Sağ tık menüsü: **Alınan dosyalar**, **Telefona gönder…**, **Ayarlar**, **Çıkış**.

### 10.2 Kabul bandı

AirDrop benzeri küçük, çerçevesiz, her zaman üstte bir pencere: ekranın sağ altında, görev
çubuğunun hemen üstünde. İçeriği: gönderenin adı, dosya sayısı ve toplam boyut,
**Kabul et / Reddet** düğmeleri. Eşleşmiş cihazlardan gelenler için band yerine bildirim:
"Telefon'dan 3 dosya alındı — Görüntüle".

### 10.3 Bilgisayardan telefona gönderme

- Sağ tık → **Telefona gönder…**: dosya seçici açılır, telefon bulunursa gönderilir.
- İsteğe bağlı: Gezgin'de **Sağ tık → Gönder → Ekosistem** (`shell:sendto` klasörüne kısayol).
- Uygulama penceresi açıkken dosyalar pencereye **sürükle-bırak** ile de bırakılabilir.

### 10.4 Kayıt klasörü

`Downloads\Ekosistem\` (ayarlanabilir). Dosyalar düz liste halinde kaydedilir; türe ya da aya
göre alt klasör açılmaz.

### 10.5 İlk kurulumda karşılaşılacak iki uyarı

- **Windows Güvenlik Duvarı:** Uygulama ilk kez dinlemeye başladığında uyarı çıkar.
  **"İzin ver"** seçilmeli ve yalnızca **"Özel ağlar"** işaretlenmelidir. Bir kez yapılır.
- **SmartScreen:** İmzasız bir program olduğu için "Bilinmeyen yayımcı" uyarısı çıkabilir.
  "Daha fazla bilgi → Yine de çalıştır" ile geçilir.

---

## 11. Boşta tüketim: hedefler ve nasıl garanti edilir

| Durum | CPU | RAM | Ağ |
|---|---|---|---|
| Bilgisayar, boşta | %0 | 60 MB'a kadar | Periyodik paket yok |
| Bilgisayar, aktarım sırasında | Bağlantıya göre | +dosya başına tampon | Yerel ağ |
| Telefon, uygulama kapalı | — | — | Yok |
| Telefon, "Arka planda al" açık | Neredeyse yok | Küçük | Yok |

**Tasarım kuralları (bunlar tüketimin düşük kalmasını sağlar):**

1. Periyodik zamanlayıcı yok. Yalnızca olaya dayalı soketler: gelen bağlantı, mDNS olayı.
2. Boşta ağ trafiği yok. mDNS kaydını işletim sistemi yeniler; uygulama veri göndermez.
3. Arayüz penceresi kapalıyken WebView2 süreci çalışmaz.
4. Tepsi ikonu yalnızca durum değişince yeniden çizilir.
5. Aktarım bitince Wi-Fi ve CPU kilitleri **anında** bırakılır.
6. Analitik, çökme raporlama gibi arka plan bağlantısı kuran SDK'lar eklenmez.

**Ölçüm yöntemi:**

- Bilgisayar: Görev Yöneticisi → Ayrıntılar sütununda işlemi bul, CPU süresini not et,
  10 dakika sonra tekrar bak (değişmemeli). RAM için aynı satırdaki "Bellek" sütunu.
  PowerShell: `Get-Process ekosistem | Select-Object CPU, WorkingSet64`.
  `powercfg /requests` çıktısında uygulama görünmemeli.
- Telefon: `adb shell dumpsys batterystats --reset`, bir saat bekle,
  `adb shell dumpsys batterystats` çıktısında uygulamanın satırına bak. Alternatif:
  Android Studio Energy Profiler.

---

## 12. Kullanıcı akışları

**A. Telefondan bilgisayara (en sık kullanılan)**

Paylaş → Ekosistem → Bilgisayara dokun → Bildirimde ilerleme → Bilgisayarda
"3 dosya alındı" bildirimi → Downloads\Ekosistem

**B. Bilgisayardan telefona (telefon uygulaması açıkken)**

Sağ tık → Telefona gönder… → Dosyaları seç → Telefonda "Kabul et" → Download\Ekosistem

**C. Pano (ek özellik)**

Telefonda metni paylaş → Ekosistem → Bilgisayar panosuna kopyalanır. Tersi yönde de çalışır.

**D. Bilgisayar bulunamıyor**

Uygulama kontrol listesi gösterir: aynı Wi-Fi'te misin, bilgisayar açık mı, uygulama tepside
çalışıyor mu. Sorun devam ederse **Hotspot yedeği**: "Telefonun hotspot'unu aç ve bilgisayarı
ona bağla" adımları gösterilir; bu durumda da aktarım yereldir.

---

## 13. Test ve ölçüm

| Katman | Ne yapılır |
|---|---|
| Protokol | Rust tarafında sunucu + istemci aynı süreçte çalıştırılıp test edilir; Kotlin tarafında aynı senaryolar birim testleriyle |
| Kesinti | Aktarım ortasında uygulamayı kapat, Wi-Fi'yi kapat, tekrar aç: `.part` dosyası silinmeli, yeniden deneme çalışmalı |
| Yeniden başlatma | Bilgisayarı ve telefonu yeniden başlat: tepsi uygulaması geri gelmeli, eşleşme korunmalı |
| Xiaomi dayanıklılık | "Arka planda al" açıkken telefonu bir gün beklet; servis yaşıyor mu bak |
| Hız | 1 GB dosya; saniyede 20 MB üzeri hedef |
| Tüketim | Bölüm 11'deki ölçümler |
| Güvenlik | Eşleşmemiş bir cihazdan aktarım: kabul bandı çıkmalı, reddedilince dosya yazılmamalı |

---

## 14. Riskler ve çözümleri

| Risk | Olasılık | Çözüm |
|---|---|---|
| Yönlendirici cihazları birbirinden izole ediyor (misafir ağı, "AP izolasyonu") | Orta | Aşama 0'da LocalSend ile test edilir. Varsa misafir ağından çıkılır ya da yönlendirici ayarından kapatılır. Uygulama bunu algılayıp açıkça söyler. |
| mDNS'in Xiaomi ya da yönlendiricide çalışmaması | Orta | UDP broadcast yedeği her iki tarafta var. |
| Windows güvenlik duvarının bağlantıyı engellemesi | Yüksek (ilk kurulumda) | İlk çalıştırmadaki uyarıda "İzin ver". Kurulum sihirbazında hatırlatılır. |
| Xiaomi'nin arka plan servisini öldürmesi | Yüksek (arka plan modunda) | Kurulum sihirbazı (Bölüm 9.4). Varsayılan mod bundan etkilenmez çünkü servis yok. |
| Bilgisayarın uyku moduna geçmesi | Orta | Bilgisayar uyurken dinleyemez (AirDrop için de geçerli). Güç ayarında "Uyumayı hiçbir zaman" seçilebilir; telefon tarafı açık bir hata mesajı gösterir. |
| Büyük dosyada kesinti | Düşük | Akış + `.part` + SHA-256 + tek yeniden deneme. |
| Antivirüsün yeni programı engellemesi | Düşük | İmzasız programlar bazen uyarı verir; kullanıcıya izin verdirmek gerekir. |
| HyperOS güncellemesinin ayar ekranlarının yerini değiştirmesi | Orta | Her ekran açma `try/catch` içinde; hata olursa uygulamanın kendi ayarlar sayfası açılır. |

---

## 15. Hazır çözümler varken neden yazmalı?

| Uygulama | Durumu |
|---|---|
| **LocalSend** | Ücretsiz, açık kaynak, aynı yöntemi kullanır. Xiaomi'de cihaz bulma sorunları bildirilmiş; arka planda dinleme yok. |
| **KDE Connect** | Daha geniş bir "ekosistem" (bildirim yansıtma, pano, uzaktan kumanda); Windows sürümü daha hantal. |
| **Quick Share (Windows)** | Google hesabı ve Bluetooth ister; Windows'ta karışık geri bildirimler var. |

Dürüst not: Amacın yalnızca "bugün çalışsın" ise LocalSend'i denemek dakikalar sürer ve Aşama 0'daki
ağ testi için de kullanılacak. Kendi uygulamayı yazmak ise şunları verir: tepside sıfıra yakın
tüketim, Xiaomi'ye özel kurulum, istediğin arayüz ve tam kontrol.

---

## 16. Yol haritası

**Aşama 0 — Ağı doğrula**

- `git init`, proje iskeleti.
- İki cihaza da LocalSend kur; aynı Wi-Fi'te 1 GB'lık bir dosya gönder.
- Başarısızsa sorun uygulamada değil ağdadır: misafir ağından çık ya da yönlendiricideki
  istemci izolasyonunu kapat.
- Çıkış kriteri: iki cihaz birbirini görüyor ve dosya iniyor.

**Aşama 1 — Çekirdek prototip (arayüzsüz)**

- Rust HTTPS sunucusu (axum + rustls) ve arayüzsüz bir Kotlin gönderici.
- Sertifika üretimi, eşleşme, SHA-256 doğrulaması, 1 GB dosya.
- Çıkış kriteri: telefondan bilgisayara 1 GB dosya iniyor, özetler uyuşuyor, kesinti testi geçiliyor.

**Aşama 2 — Telefondan bilgisayara (MVP)**

- Paylaş menüsü hedefi, cihaz seçici ekranı, bildirimle ilerleme.
- Tepsi ikonu, otomatik kabul, bildirim, kurulum programı, otomatik başlangıç.
- Çıkış kriteri: galeriden bir fotoğrafı paylaş → bilgisayarda bildirim; bilgisayar yeniden
  başlatılınca uygulama kendiliğinden geliyor.

**Aşama 3 — Bilgisayardan telefona**

- Telefonda NanoHTTPD HTTPS alıcısı, MediaStore kaydı, kabul bildirimi.
- Bilgisayarda kabul bandı penceresi, sürükle-bırak, "Gönder" menüsü.
- Çıkış kriteri: iki yönde de dosya gidiyor; eşleşmemiş cihazdan gelince kabul bandı çıkıyor.

**Aşama 4 — Xiaomi ve güvenilirlik**

- Kurulum sihirbazı, "Arka planda al" modu, hotspot yedeği, pano.
- Çıkış kriteri: bir günlük bekleme sonrasında servis ayakta; pil ölçümü saatte %1'in altında.

**Aşama 5 (isteğe bağlı) — Uyandırma ve incelikler**

- FCM ya da MiPush ile "telefon uygulaması kapalıyken de bilgisayardan gönder".
  Küçük bir aracı sunucu ve internet gerektirir; bu yüzden sona bırakıldı.
- Paylaş menüsinde doğrudan "Bilgisayar" hedefi (direct share).
- Otomatik güncelleme.

---

## 17. Senin vermen gereken kararlar

1. **Rust mı, C# mı?** Rust öğrenmeye açıksan Rust + Tauri; değilse C# + WPF.
2. **Telefonun uygulaması kapalıyken bilgisayardan dosya almak istiyor musun?**
   Evet ise "Arka planda al" varsayılan olarak açılır ve Xiaomi ayarları zorunlu olur.
3. **Bilgisayar uyurken de göndermek ister misin?** Evet ise güç ayarlarını değiştirmek gerekir;
   Aşama 5'teki uyandırma bu sorunu kısmen çözer.
4. **Proje adı "Ekosistem" mi kalsın?** mDNS hizmet adı `_ekosistem._tcp` bundan türetilir.
5. **İnternet olmadan da çalışmalı mı?** Varsayım: evet. İnternet şartı eklenirse tasarım değişir.

---

## 18. Uygulama notları — verilen kararlar ve gerçekleşen durum

Bu bölüm, plan uygulandıktan sonra 17. bölümdeki soruların nasıl karara bağlandığını ve
gerçekleşen durumu kaydeder.

**Verilen kararlar**

1. **Dil:** Rust + Tauri 2 (önerilen seçenek). Tek ekran arayüzü HTML/CSS/JS; ayrı bir
   ön uç derleme adımı yok. C# seçeneği kullanılmadı.
2. **Telefon kapalıyken alma:** Hayır. Telefon yalnızca uygulamanın ekranı açıkken dinler;
   sabit arka plan servisi, başlangıç alıcısı ve kalıcı bildirim yok. Ekran kapanınca alıcı
   15 saniye içinde tamamen durur. Bunun bedeli: bilgisayardan telefona dosya göndermek için
   telefonda uygulamanın açık olması gerekir.
3. **Bilgisayar uyku modundayken gönderme:** Desteklenmez (plan aynen geçerli).
4. **Ad:** "Ekosistem", hizmet adı `_ekosistem._tcp`.
5. **İnternet:** Gerekmez; her şey yerel ağda.
6. **Arayüz dili:** Varsayılan İngilizce, Türkçe seçenek olarak kalır (her iki uygulamada).
   Çekirdek katmanlar (Rust çekirdeği, Kotlin çekirdeği) yalnızca İngilizce mesaj üretir;
   çeviri arayüz katmanında yapılır: masaüstünde `src-tauri/src/i18n.rs` (hata mesajları,
   tepsi menüsü) ve `ui/app.js` içindeki `STRINGS` tablosu; telefonda `res/values` (İngilizce)
   ve `res/values-tr` dizinleri, seçim `AppLocale` ile etkinlik bağlamına uygulanır.
7. **Gönderimi iptal:** Her iki tarafta da var. İptal edilen aktarımın yarım dosyası alıcıda silinir
   (`/v1/transfer/{id}/cancel`); gönderici başarısızlıkta da aynı uç noktayı çağırır.
8. **Eşleşmiş cihaza ad verme:** Evet; ad yalnızca adı veren cihazda saklanır (`peers.json` içinde
   `alias`), karşı cihaza gönderilmez.
9. **Dağıtım ve güncelleme:** Kaynak kodu MIT lisansıyla GitHub'da açık (`canerztk8/ekosistem`);
   kurulum dosyaları GitHub Releases'te. Windows uygulaması `tauri-plugin-updater` ile `latest.json`'i
   okur, imzayı doğrular ve kendini kurar. Android uygulaması `releases/latest` API'sine bakar, APK'yı
   indirir (GitHub özeti vermişse SHA-256 ile doğrular) ve sistem yükleyicisini açar; Android, mağaza
   dışı kurulum için kullanıcı onayı ister. Her iki uygulamada da kontrol günde bir kez yapılır ve
   kapatılabilir. Play Store, 25 dolarlık tek seferlik geliştirici hesabı gerektirdiği için bu aşamada
   kullanılmadı; ileride geçilirse mevcut APK anahtarıyla eşleşme korunmalıdır.

**Plandan farklılaşan noktalar**

- **Windows'ta mDNS:** Windows'un yerleşik Dnssd API'si yalnızca WinRT yuva dinleyicileriyle
  çalıştığı için Rust `mdns-sd` kütüphanesiyle hem kayıt hem tarama yapılır; UDP yayın
  duyurusu (43111) yedek olarak kalır. Bilgisayar, penceresi kapalıyken bile telefonun
  yayınına yanıt verir; kendi duyurusunu yalnızca pencere açıkken yapar.
- **Güvenlik duvarı:** Windows'un ilk açılışta sorduğu izin kolayca atlanabiliyor. Uygulama
  artık durumu kendisi kontrol ediyor; izin yoksa pencerede uyarı bandı ve tek tıkla
  (yönetici onayıyla) "İzin ver" düğmesi gösteriyor.
- **UDP duyuru alıcısı ayrı iş parçacığında:** Windows'ta tokio/mio ile engellenmesiz UDP okuması,
  "veri yok" sonucunda olay döngüsüyle paylaşılan kilitleri yeniden tutuyor; yoğun yayın trafiği
  sırasında iki yuva aynı kapıyı paylaşırsa bu kalıcı kilitlenmeye yol açıyor (testte yakalandı).
  Alıcı ve gönderici artık kendi iş parçacığında, çekirdekte engellenerek bekliyor: boştayken
  hiç yoklama yapılmaz, olay döngüsüne hiç girmez. Kapanırken mDNS kaydı da "görüşürüz" iletisiyle
  geri çekilir.
- **Android alıcısında gövde okuma:** HTTP keep-alive bağlantıda akış kendiliğinden kapanmaz;
  alıcı `Content-Length` kadar bayt okur (çapraz uyum denemesi bu hatayı yakaladı).
- **Android kütüphane sürümleri:** compileSdk 35 ile uyumlu kararlaşmış sürümler kullanıldı
  (Compose BOM 2025.05.01, activity 1.10.1, core 1.16.0, lifecycle 2.9.1). Daha yenileri
  compileSdk 36+ ve AGP 9 ister.
- **"builder error" (bir dosya gönderilirken):** mDNS bazen cihazı önce IPv6 adresiyle
  döndürüyordu; istemci `https://fe80::…:43110` gibi geçersiz bir URL kuruyor ve reqwest
  "builder error" veriyordu (ikinci denemede adres sırası değiştiği için bağlanıyordu).
  Düzeltme: IPv6 adresleri URL'de köşeli parantezle yazılır; adlar IPv4 → genel IPv6 →
  bağlantı-yerel IPv6 sırasına dizilir ve sırayla 2,5 saniyelik yoklamayla ilk ulaşılana bağlanılır.
  Aynı hata telefondaki `Sender` için de köşeli parantezle giderildi.
- **Hata sessiz kalması:** masaüstü penceresi hataları yalnızca 8 saniyelik bantta gösteriyor,
  ana pencere "Temizle" durumuna dönüyordu; büyük bir film 10 dakika boyunca hiçbir geri bildirim
  vermeden gönderiliyordu. Artık ana alanın üstünde kalıcı bir ilerleme paneli var: yüzde, hız,
  kalan süre ve İptal düğmesi; hata/iptal/başarısızlık aynı panelde görünür kalır.
- **Telefonda uzun aktarım:** ekran kapanınca alıcı 15 saniye sonra duruyordu; film alırken bu
  aktarımı öldürüyordu. Artık dosya alınırken ekran açık tutulur (`FLAG_KEEP_SCREEN_ON`) ve
  alıcı aktarım bitene kadar kapatılmaz. Alıcıya `onFailed` kancası eklendi: karşı taraf iptal
  eder ya da bağlantı koparsa ilerleme çubuğu takılı kalmaz.
- **Telefonda alınanlar listesi:** her dosyanın yanında alınma saati ve kaydedildiği klasör
  görünür; Aç / Paylaş (sistem paylaşım menüsü) / Sil (onaylı) düğmeleri vardır.
- **Gezgin'den gönderme (10.3):** dosyaların sağ tık menüsüne "Ekosistem ile gönder" fiili ve
  "Gönder" menüsüne "Ekosistem" kısayolu, uygulama tarafından her açılışta geçerli kullanıcı için
  kaydedilir (`HKCU\Software\Classes\*\shell\Ekosistem` ve `%APPDATA%\Microsoft\Windows\SendTo`;
  yönetici izni gerekmez, `src-tauri/src/explorer.rs`). Gezgin fiili seçili her dosya için bir kez
  çalıştırır (`--send "<dosya>"`), "Gönder" kısayolunda tüm dosyaları tek komut satırına ekler; tek
  örnek eklentisi bunları çalışan uygulamaya iletir ve pencere dosyalar seçili olarak açılır. Ayarlardan
  kapatılabilir; kaldırıcı da siler (`src-tauri/nsis/hooks.nsh`). Windows 11'in yeni sağ tık menüsü ve
  Windows'un "Paylaş" penceresi yalnızca paketli (MSIX) uygulamaları gösterir; NSIS ile kurulduğu
  için girdi "Daha fazla seçenek göster" (Shift+F10) altındadır. Tepsi menüsüne 10.1'deki
  "Dosya gönder…" (dosya seçici) eklendi.
- **Telefonda metin seçme menüsü:** `ACTION_PROCESS_TEXT` ile herhangi bir uygulamada seçilen metin
  "Ekosistem" seçeneğiyle bilgisayarın panosuna gönderilir (paylaş menüsündeki metinle aynı yol).

**Doğrulama (bu bilgisayarda ölçülenler)**

- Rust çekirdeği: 5 birim + 8 entegrasyon testi geçti (eşleşme, aktarım, ret, yanlış sertifika,
  boyut uyuşmazlığı, iptal edilen aktarımın dosya bırakmaması, kalıcılık, UDP ve mDNS keşfi,
  yayın trafiği altında art arda açılıp kapanma).
  Entegrasyon ikilisi art arda 20 kez koşturuldu; hiçbirinde takılma olmadı.
- Android (JVM): 15 test geçti (2 çapraz uyum denemesi bayrağı gerektirdiği için atlandı). Aralarında
  iptal edilen gönderimin alıcıda dosya bırakmadığı, IPv6 adresinin URL için köşeli parantezlenmesi
  ve cihaz takma adı vardır.
- Masaüstü uygulaması (sürüm derlemesi): pencere açıkken `/v1/info` 200, kimliksiz korumalı
  uçlar 401; pencere kapatılınca WebView2 alt süreçleri kalmıyor, süreç 10 saniyede 0,000 s CPU
  ile tepside bekliyor (çalışma kümesi ~42 MB, özel bellek 6,1 MB); HTTPS alıcısı çalışmaya
  devam ediyor. NSIS kurulum paketi üretildi: `Ekosistem_0.1.0_x64-setup.exe` (2,37 MB).

**Henüz yapılmayanlar**

- Gerçek telefondan uçtan uca deneme: bu oturumda telefona `adb` ile bağlanılamadı
  (cihaz takılı değil, emülatör için sanallaştırma kapalı). APK üretildi; telefona
  yüklenip denenmeli. Telefon arayüzündeki yeni parçalar (dil seçimi, alınanlar satırı,
  iptal düğmesi) yalnızca derlenerek doğrulandı.
- Android sürüm (release) imzası ve R8 ile küçültme; şu an debug APK var.
- Planın 4. ve 5. aşamalarındaki incelikler ("Arka planda al" modu, hotspot yedeği,
  uyandırma, direct share, otomatik güncelleme) bilinçli olarak dışarıda bırakıldı.

---

## 19. Kamera ve belge tarayıcı

Bu planda olmayan iki özellik sonradan istendi: **kamera** (çek → onayla → bilgisayara gönder) ve
**belge tarayıcı** (tara → düzenle → uygulama içindeki kitaplığa kaydet → bilgisayara gönder).
Ayrıntılı plan, kararlar ve doğrulama tablosu: [`docs/CAMERA_SCAN_PLAN.md`](docs/CAMERA_SCAN_PLAN.md).

**Durum:** uygulandı. Bilgisayarda doğrulananlar: hata ayıklama APK'ı derleniyor, 53 birim testin
51'i geçiyor. Telefonda denenmesi gerekenler (kamera izni, önizleme, çekim, canlı kenar çizimi,
Türkçe metin tanıma, bilgisayara indirme) plan belgesinin 8. bölümünün sonunda listelendi.
