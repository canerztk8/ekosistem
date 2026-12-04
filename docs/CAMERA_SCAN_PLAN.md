# Kamera ve Belge Tarayıcı — Uygulama Planı

> Hedef: Ekosistem Android uygulamasına **kamera** ve **belge tarayıcı (PDF)** özelliği eklemek.
> Fotoğraf: çek → onayla → bilgisayara gönder.
> Belge: tara → düzenle → onayla → uygulamanın içindeki kitaplığa kaydet → tek dokunuşla bilgisayara gönder.
> Tarih: 2026-12-03 · Durum: plan; uygulama bu belgeye göre yapılır.

---

## 1. Kullanıcının göreceği

### 1.1 Fotoğraf

1. Ana ekranda **Kamera** düğmesi. İlk kullanımda kamera izni istenir; kamera uygulamanın içinde açılır
   (arka kamera, **Kamerayı çevir** ile ön kamera, flaş anahtarı, deklanşör).
2. Deklanşöre basılınca fotoğraf **onay ekranında** büyük gösterilir:
   **Yeniden çek · Gönder: \<bilgisayar adı\> · Vazgeç**.
3. **Gönder**'e basınca fotoğraf mevcut aktarım yoluyla (ilerleme bildirimi, iptal, özet denetimi)
   bilgisayara gider ve `Downloads\Ekosistem\IMG_2026-12-03_19-30-12.jpg` olarak kaydedilir.
4. Birden çok eşleşmiş bilgisayar varsa göndermeden önce cihaz seçilir. Hiçbiri bulunamazsa
   "Bilgisayar bulunamadı — aynı Wi-Fi'te mi?" mesajı ile **Yeniden dene / IP ekle** gösterilir.
   Bulunan cihaz henüz eşleşmemişse mevcut eşleşme penceresi açılır; eşleşince gönderim başlar.

Fotoğraf telefona kalıcı olarak kaydedilmez; yalnızca gönderilir (istenen davranış). Vazgeçilince
ya da gönderim bitince geçici dosya silinir. İstenirse sonraya "Galeriye de kaydet" anahtarı eklenebilir.

### 1.2 Belge tarama

1. Ana ekranda **Belge tara** düğmesi → kamera **belge modunda** açılır. Kağıdın kenarları algılanınca
   canlı olarak çerçevelenir.
2. Deklanşör → kağıt otomatik kırpılır ve **düzenleme** ekranı açılır: dört köşe parmakla sürüklenir,
   **Döndür** (90°'lik adımlar), **efekt şeridi** (Orijinal · Canlı renk · Aydınlat · Gri · Siyah-beyaz · Sepya).
   Düğmeler: **Yeniden çek · Sayfa ekle · Bitti**.
3. **Sayfa ekle** ile aynı belgeye çok sayfa eklenir (kamera ya da galeriden). Her sayfa sonra yeniden
   düzenlenebilir.
4. **Bitti** → **inceleme** ekranı: sayfa şeridi (yeri değiştir, sil), belge adı.
   **Kaydet** ve **Bilgisayara gönder** (gönderirken belgeyi kaydeder).
5. **Taramalarım** (ana ekranda): kayıtlı belgeler. Her belge için **Aç · Bilgisayara gönder · Paylaş ·
   Yeniden adlandır · Sil**. "Aç" PDF'i telefondaki bir PDF uygulamasında açar, "Paylaş" sistem
   paylaşım menüsünü açar (e-posta, WhatsApp vb.).

### 1.3 PDF tarayıcılarının temel özellikleri — karşı kontrol listesi

| Özellik | Bu planda | Nerede |
|---|---|---|
| Kamera ile tarama, önizleme | ✔ | Bölüm 6 |
| Otomatik kenar algılama ve kırpma | ✔ | 4.1 |
| Elle kırpma (dört köşe) | ✔ | 4.2, 6 |
| Perspektif düzeltme (eğik çekilen sayfa düz olur) | ✔ | 4.2 |
| Döndürme | ✔ | 6 |
| Görüntü iyileştirme / filtreler | ✔ | 4.3 |
| Çok sayfalı belge; sayfa ekleme, silme, sıralama | ✔ | 5, 6 |
| Galeriden resim içe aktarma | ✔ | 6 |
| PDF olarak kaydetme ve paylaşma | ✔ | 4.4, 6 |
| Belgeyi adlandırma ve arşivde tutma | ✔ | 5, 6 |
| Bilgisayara doğrudan gönderme | ✔ | 1.1, 1.2 |
| Metin tanıma (OCR), aranabilir PDF | ✔ | 4.4, 4.5 |

Dışında bırakılanlar: imza/ek açıklama, klasörler, bulut yedekleme, sayfa boyutu seçimi (A4 kullanılır).

---

## 2. Kararlar

| Konu | Karar | Neden |
|---|---|---|
| Kamera | **CameraX** ile uygulama içi kamera | Belge modunda canlı kenar çizimi ve tek ekranda çok sayfa toplamak için gereklidir; sistem kamera uygulaması bunlara izin vermez. APK yaklaşık 1,5 MB büyür. |
| Kenar algılama | **Saf Kotlin** (OpenCV ya da ML Kit yok) | OpenCV 20 MB'tan büyüktür; ML Kit Document Scanner Google Play Services ister ve ekranı Google'ın arayüzü olur. Oturum, tek bir Kotlin dosyasında kalan (yaklaşık 800 satır) bir algoritma ve her zaman eliyle düzeltme var. |
| Görüntü işleme | **Saf Kotlin**, piksel dizileri üzerinde | Bu makinede telefon bağlı değil; bu sayede algoritmalar bilgisayarda birim testleriyle doğrulanır. |
| PDF | **PDFBox-Android** ile üretilir: sayfa başına bir JPEG + görünmez metin katmanı | Metin katmanı için Türkçe karakterleri de kapsayan gömülü bir yazı tipi gerekir; bu kütüphane bunu sağlar. Görüntü JPEG olarak olduğu gibi gömülür (yaklaşık 2,5 MB). |
| Metin tanıma | **ML Kit** (Latin alfabeleri, model uygulamanın içinde; çevrimdışı, Play Services gerekmez) | Kullanım sırasında internet ve hesap gerekmez; Türkçe dahil. Birkaç MB. |
| Yazı tipi (metin katmanı) | APK içinde gömülü **Roboto Regular** (`assets/fonts`, Apache 2.0, 0,5 MB). Yazı tipi okunamazsa metin katmanı atlanır, PDF yine de yazılır | Telefonun sistem yazı tipi kullanılıyordu; PDFBox her telefon yazı tipini okuyamıyor ve Xiaomi'de kaydetme hatasına yol açıyordu (bölüm 12). Gömülü yazı tipi her telefonda aynı davranışı verir ve Türkçe karakterleri kapsar. |
| Depolama | `filesDir/scans/<belge kimliği>/` | İstek: "uygulamanın içindeki yere kaydetsin". Depolama izni gerekmez. Diğer uygulamalarla paylaşım `FileProvider` ile yapılır. |
| Bilgisayara gönder | Mevcut **`UploadService` + `Sender`** | Protokol ve masaüstü uygulaması değişmez; bilgisayar fotoğrafı ve PDF'i bugünkü gibi `Downloads\Ekosistem` klasörüne alır. |
| Çözünürlük | Yakalama yaklaşık 1920×2560; işlenmiş sayfanın uzun kenarı en çok 2400 piksel | A4 için yaklaşık 200 DPI (yazı okunur), bellek güvenli kalır, PDF sayfası 0,5–1,5 MB olur. |
| Dil | Yeni metinler İngilizce ve Türkçe | Projenin kuralı: varsayılan İngilizce, Türkçe seçilebilir. |

---

## 3. Mimari

```text
android/app/src/main/kotlin/com/caner/ekosistem/
├── core/scan/            Saf Kotlin; Android çağrısı yok → bilgisayarda test edilir
│   ├── Geometry.kt       Dörtgen, homografi (dört nokta → dikdörtgen), çokgen sadeleştirme
│   ├── EdgeDetector.kt   Kağıt kenarlarının bulunması
│   ├── Warp.kt           Perspektif düzeltme
│   ├── Filters.kt        Orijinal / Canlı renk / Aydınlat / Gri / Siyah-beyaz / Sepya
│   ├── PdfExporter.kt    PDFBox ile PDF: sayfa JPEG'i + OCR satırlarından görünmez metin katmanı
│   └── ScanStore.kt      Belge/sayfa modeli, klasörde saklama, silme, küçük resim (thumbnail) üretme
├── scan/
│   ├── PageRenderer.kt   Orijinal + parametre → sayfa bitmap'i (kırpma, perspektif, filtre)
│   └── Ocr.kt            ML Kit ile metin tanıma; sonuç satır kutuları (0–1 arası) olarak döner
├── ui/
│   ├── CameraActivity.kt     Kamera önizlemesi + akış: Çek → Fotoğraf onayı / Düzenle → İncele
│   ├── PhotoConfirm.kt       Fotoğraf onay ekranı ve bilgisayara gönderme
│   ├── ScanEdit.kt           Köşe tutamaçları, döndürme, filtre
│   ├── ScanReview.kt         Sayfa şeridi, ad, Kaydet / Gönder
│   ├── ScanLibraryActivity.kt  Taramalarım: liste ve belge görünümü
│   └── Bitmaps.kt            Android Bitmap ↔ piksel dizisi, JPEG okuma/yazma, EXIF döndürme
├── service/UploadService.kt  (değişiklik) dosya gönderme: ad, tür ve sonrasında silme
├── EkosistemApp.kt           (değişiklik) belge deposu uygulama geneli duruma eklenir
└── ui/MainActivity.kt        (değişiklik) Kamera / Belge tara düğmeleri, Taramalarım kartı
```

Ayrıca değişir: `AndroidManifest.xml` (kamera izni, iki yeni ekran), `res/xml/update_paths.xml`
(paylaşım yolları), `app/build.gradle.kts` (bağımlılıklar), `res/values*/strings.xml`.

Yeni dosya: `android/app/src/main/assets/fonts/` (gömülü yazı tipi `Roboto-Regular.ttf` ve lisansı).

Testler: `android/app/src/test/.../core/scan/` altında her modül için bir test sınıfı.

---

## 4. Görüntü işleme

Tümü `core/scan` içinde, `IntArray` (ARGB pikseller) üzerinde çalışır; Android tarafı yalnızca
JPEG'i `Bitmap` olarak okuyup piksel dizisine çevirir ve sonucu tekrar JPEG yazar.

### 4.1 Kenar algılama (`EdgeDetector`)

Girdi: uzun kenarı 480 piksele küçültülmüş gri tonlama. Adımlar:

1. **İki parlaklık haritası:** 5×5 kutu bulanıklığı; ayrıca onun *kapatılmış* hâli (7×7 genişletme +
   aşındırma). Kapatma yazı ve kare çizgilerini siler, geriye yalnız nesne sınırları kalır: kağıda
   yakın parlaklıkta bir zeminde (masa) zayıf kalan kağıt kenarı bu haritada öne çıkar; ince bir gölge
   çizgisi ise ilk haritada kalır.
2. **Kenar gücü:** her iki haritada Sobel gradyan büyüklüğü. Her pikselin gücü, haritanın kendi
   eşiğine (en güçlü %12) göre oranıyla ölçülür; iki haritadan büyük olan kullanılır.
3. **Adaylar** üç yerden gelir: (a) en güçlü kenarların genişletilip bağlantılı bölgelere ayrılması ve
   büyük bölgelerin dış bükey örtükleri; (b) Otsu eşiğinin (ve daha yüksek bir eşiğin) üstündeki en
   büyük parlak bölgelerin örtükleri; (c) Hough dönüşümüyle bulunan uzun düz çizgilerin dörtlü
   kesişimleri.
4. **Ölçüm ve seçim:** her aday kenarları boyunca gerçek kenar gücü, içe doğru parlaklık basamağı ve
   iç parlaklıkla puanlanır; tekrarlar elenir, en iyi sekizi kenar yakalamaya gönderilir: her kenar,
   dik yönünde en çok kenar ve basamak izleyen yere kaydırılır, bitişik kenarları zayıf kalan köşeler
   yakınında yeniden aranır. Kenarlarının çoğu çizgi izlemeyen ya da içi karanlık adaylar elenir;
   kalanlardan kenar desteği, iç parlaklık ve alan en iyi olan seçilir.
5. Sonuç, **0–1 arası normalleştirilmiş dört köşe** (sol üst, sağ üst, sağ alt, sol alt) ya da
   "bulunamadı". Bulunamadığında sayfa olduğu gibi (tam çerçeve) alınır ve kullanıcı köşeleri elle
   ayarlar; bu yüzden algılama hiçbir zaman akışı engellemez.

Aynı algoritma canlı çizim için kamera önizlemesinden yarım çözünürlüklü (uzun kenar ~320 piksel)
karelerde çalıştırılır; asıl kırpma çekimden sonra 480 piksellik karede yapılır. Köşeler önizleme
görünümüne `Geometry` içindeki saf bir dönüşümle eşlenir.

### 4.2 Perspektif düzeltme (`Warp`)

Dört köşeden bir homografi hesaplanır ve çıktıdaki her piksel için kaynak konum bulunup çift doğrusal
örnekleme yapılır. Çıktı boyutu: karşı kenarların uzunluklarının büyüğü; uzun kenar 2400 pikseli
geçmez. Dörtgenin dışında kalan yerler beyaz kabul edilir.

### 4.3 Filtreler (`Filters`)

| Filtre | Ne yapar |
|---|---|
| Orijinal | Değişiklik yok. |
| Canlı renk | Kağıdı beyazlatır: parlaklığı yüzde 0,5–92 aralığına gerer, en parlak %8'lik kısma göre beyaz dengesi uygular, doygunluğu 1,2 katına çıkarır. Sararmış kağıt beyaz olur, mürekkep koyu kalır. |
| Aydınlat | Kağıdı (parlaklığın %90'lık yüzdeliği) 250'ye taşır, gama 0,8 ile ara tonları açar; soluk ve gölgeli çekimler için. |
| Gri | Gri tonlama. |
| Siyah-beyaz | Uyarlanabilir eşik (ayrıntı bölüm 13'te): parlaklık, kağıt haritasına bölünerek gölgeden arındırılır; sonra çizgiler kalınlık ve koyulukla değerlendirilir. Tohum (kalın ya da koyu mürekkep) taşıyan çizgiler bütünüyle siyahtır, soluk ve bulanık yazının kenarı da tutulur; kareli kâğıdın ince çizgileri ve gürültü beyaz kalır. Boyutlar kısa kenara orantılıdır; şerit küçük resmi, önizleme ve kaydedilen sayfa aynı görünümü verir. |
| Sepya | Gerilmiş gri tonlara sıcak kahverengi renk verir. |

Efektler, düzenleme ekranının altındaki kaydırılabilir şeritten seçilir; her efektin kırpılmış sayfadaki
küçük resmi şeritte görünür. Bir efekte dokununca düzeltilmiş sayfa büyük önizlemede açılır,
"Düzenle" ile köşelere geri dönülür.

### 4.4 PDF (`PdfExporter`)

Her sayfa bir JPEG görüntü olarak sayfaya çizilir. Sayfa boyutu: sayfanın en/boy oranı A4'e yakınsa
(±%8) A4; değilse oranı koruyan özel boyut. Görüntü sayfayı kaplar; JPEG doğrudan gömüldüğü için
dosya küçük kalır. Çıktı bilgisayarda PDFBox'ın okuyucusuyla doğrulanır (sayfa sayısı, boyutlar, görüntü).

### 4.5 Metin tanıma ve aranabilir katman

Kaydetme sırasında her sayfanın son hâli küçültülerek ML Kit'e verilir. Tanınan her sözcük için
kaynak görüntüdeki kutusu (0–1 arası) saklanır. PDF yazılırken her sözcük, kendi kutusuna tam
oturacak biçimde **görünmez** (çizilmez) metin olarak sayfaya yazılır. Sonuç: PDF'te görünen yalnca
taranmış sayfa olur; ama bilgisayarda açınca yazı aranabilir, seçilip kopyalanabilir. Tanınan metin
ayrıca belgenin yanında saklanır ve uygulamada gösterilir (kopyalanabilir).

Belge akışından bağımsız olduğu için `PdfExporter` tamamen bilgisayarda test edilir: yapay sözcük
kutuları verilir, üretilen PDF'in metni PDFBox ile geri okunur ve kutuların konumları denetlenir.
ML Kit'in kendisi yalnız telefonda çalışır; oradaki doğrulama telefonda yapılacak.

---

## 5. Veri modeli ve depolama

```text
filesDir/scans/<kimlik>/
├── doc.json       belge adı, oluşturma/değiştirme zamanı, sayfa listesi
├── p0.jpg         ilk çekimin düz (döndürülmüş) hâli
├── p0.thumb.jpg   liste ve şerit için küçük resim
├── p1.jpg …
├── p0.txt         tanınan metin (satır sonları korunur)
└── document.pdf   kaydetme sırasında üretilir; her düzenlemede yeniden yazılır
```

Sayfa kaydı *yıkıcı olmayan*dır: orijinal çekim saklanır; kırpma köşeleri, dönüş açısı ve filtre
parametre olarak tutulur. Böylece kaydedilmiş bir sayfa sonra yeniden düzenlenebilir.

```text
ScanPage(id, köşeler? (yok = tam çerçeve), dönüş (0/90/180/270), filtre)
ScanDocument(kimlik, ad, oluşturulma, değiştirilme, sayfalar)
```

Silme belge klasörünü bütünüyle kaldırır. Uygulama açılışında `doc.json`'ı olmayan yarım klasörler
temizlenir. Varsayılan ad: "Tarama 3 Ara 19:30" (dile göre); dosya adı `<ad>.pdf`.

---

## 6. Ekran akışları

**CameraActivity** tek bir durum makinesi:

```text
Çek (fotoğraf modu)
  └─ deklanşör → Fotoğraf onayı → Gönder → mevcut gönderim (ilerleme) → "Gönderildi ✓" → kapat

Çek (belge modu)  ←──────────── Sayfa ekle (kamera ya da galeri) ────────────┐
  └─ deklanşör → otomatik kırpma → Düzenle ── Bitti ──→ İncele → Kaydet / Bilgisayara gönder
                 ↑                    │ Yeniden çek                        (ikisi de kaydeder)
                 └────────────────────┘                                     ↓
                                                                     Taramalarım
```

- **Çek:** CameraX `Preview` + `ImageCapture`; varsayılan arka kamera, **Kamerayı çevir** düğmesi ön kamera
  arasında geçer (tek kameralı cihazda gösterilmez; flaşı olmayan kameredayken flaş kapalıdır). Flaş anahtarı.
  Belge modunda algılanan dörtgen Compose `Canvas` ile önizlemenin üstüne çizilir; ön kamerada önizleme
  CameraX tarafından aynalandığı için çizim de yatay çevrilir.
- **Düzenle:** orijinal görüntü tam ekranda; yeşil köşeler sürüklenir. Tutamaçlar `Canvas`'ta
  köşelerin kendisine çizilir (ayrı düğüm değildir), dokunma görüntünün tamamını kaplayan tek yüzeyde
  karşılanır: sürükleme başlarken parmağa en yakın köşe (36 dp) seçilir, köşeler parmağı ofsetiyle
  izler ve sürüklenen köşenin çevresi üstte büyüteçte gösterilir. Köşenin öteki köşeleri geçirdiği ya
  da bir kenarı %4'ten kısalttığı hareketler reddedilir (`Geometry.moveCorner`). "Uygula" düzeltilmiş
  sayfayı gösterir. **Döndür** görüntüyü 90° çevirir, köşeler birlikte döner.
- **İncele:** yatay sayfa şeridi; her sayfada Sola/Sağa (sırala), Düzenle, Sil. Üstte belge adı alanı.
- **Fotoğraf onayı:** fotoğraf, **Yeniden çek**, **Gönder: \<ad\>**. Gönderim sırasında yüzde ve
  **İptal**; hata olursa sebep ve **Yeniden dene**.

**Cihaz listesi:** MainActivity arka plana geçince 15 saniye sonra keşif listesi temizlenir (mevcut
tasarım). Bu yüzden kamera ve kitaplık ekranları, Paylaş ekranı gibi kendi keşiflerini başlatır ve
kapanırken durdurur. IP ile eklenmiş adresler de yoklanır.

**Bilgisayara gönderme:** `UploadService` bugün yalnızca `content://` adreslerini tanıyor. Küçük bir
ekleme yapılır: `startFile(bağlam, cihaz, dosya, ad, tür, sonrasındaSil)` — geçici fotoğraf gönderimden
sonra silinir, PDF ise kitaplıkta kalır. Gönderim mevcut `Sender` ile sürer: hazırlık, akış, SHA-256
doğrulaması, iptal.

---

## 7. İzinler, bildirim listesi (manifest), bağımlılıklar

| Öğe | Değişiklik |
|---|---|
| `AndroidManifest.xml` | `CAMERA` izni; `camera.any` özelliği `required="false"` (kamerasız cihaza kurulabilir); `CameraActivity`, `ScanLibraryActivity` (dışa kapalı) |
| `res/xml/update_paths.xml` | `files-path scans/` (PDF paylaşımı) ve `cache-path camera/` |
| `app/build.gradle.kts` | `androidx.camera:camera-core`, `camera-camera2`, `camera-lifecycle`, `camera-view` **1.4.2** (compileSdk 35 ile uyumlu; doğrulandı); `androidx.exifinterface:exifinterface:1.3.7`; `com.tom-roush:pdfbox-android:2.0.27.0` (PDF); `com.google.mlkit:text-recognition-latin:16.0.0` (OCR, çevrimdışı) |
| Çalışma zamanı izni | Kamera: düğmeye basınca istenir; reddedilirse "Ayarlardan izin ver" açıklanır. Depolama izni gerekmez. |

Derleme ortamı: bu makinede Gradle yalnızca **JDK 21** ile çalışır (`~/.gradle/jdks/temurin-21`);
varsayılan JDK 25 ile derleme başlamaz. Doğrulama komutları:

```text
JAVA_HOME=~/.gradle/jdks/temurin-21/jdk-21.0.13.1+2 ./gradlew :app:assembleDebug :app:testDebugUnitTest
```

---

## 8. Doğrulama

**Bilgisayarda (bu oturumda yapılacak):**

| Ne | Nasıl |
|---|---|
| Kenar algılama | Koyu zemin üzerine parlak dikdörtgen çizilmiş yapay görüntü: köşeler gerçekten ±%3 içinde bulunur; boş görüntüde "bulunamadı" döner. |
| Perspektif | Yapay olarak eğriltilmiş renkli dörtgen düzleştirilir: içi renkle dolar, köşeler beyaz kalır. |
| Filtreler | Gri: R=G=B. Siyah-beyaz: yalnız iki renk; ince çizgiler soldan sağa değişen ışıkta ve gürültüde siyah kalır, kağıt beyaz kalır; keskin bir gölge kenarında kağıt siyaha dönmez; geniş koyu blok deliksiz kalır; tek nokta ayıklanır. Soluk ve bulanık yazı çizgileri bütün kalır, açık renkli ince kareli çizgiler kâğıtla birlikte beyaz kalır (bölüm 13); bugünkü eşik telefonun gerçek fotoğraflarıyla da karşılaştırılır. Canlı renk: sararmış kağıt beyazlanır, mürekkep koyu kalır, düz görüntü değişmez. Aydınlat: kağıt açılır, mürekkep okunur kalır. Sepya: sıcak gri. |
| PDF | Üretilen dosya PDFBox'ın okuyucusuyla açılır: sayfa sayısı ve sayfa boyutları doğru, her sayfada doğru boyutta bir JPEG görüntü var. Gömülü yazı tipi Türkçe karakterleri kapsar; okunamayan bir yazı tipi verilince de sayfalar görüntüleriyle yazılır (yalnızca metin katmanı atlanır). |
| Aranabilir metin | Yapay sözcük kutularıyla üretilen PDF'ten metin geri okunur (Türkçe karakterler dahil) ve sözcüklerin konumları kutularla aynı çıkar. |
| Depo | Kaydet → oku → yeniden adlandır → sil; yarım klasör temizlenir. |
| Mevcut davranış | Mevcut 20 birim testi geçmeye devam eder; `assembleDebug` hatasız derlenir. |

**Telefonda (senin yapacağın — burada cihaz yok):** kamera izni ve önizleme, çekim, canlı kenar
çizimi, tutamaçlarla kırpma, metin tanımanın Türkçe sayfada çalışması, PDF'in telefonunda açılması,
fotoğraf ve PDF'in bilgisayara inmesi ve PDF içinde arama yapılması.

---

## 9. Riskler

| Risk | Çözüm |
|---|---|
| Kenar algılama her kağıdı bulamayabilir (aynı renk zemin, düzensiz ışık) | Her zaman elle düzeltme var; algılama yoksa tam çerçeveyle devam edilir. |
| Büyük bitmap bellek tüketimi | Yakalama çözünürlüğü sınırlı; işlenmiş sayfa 2400 pikseli geçmez; bitince `recycle()`. |
| Xiaomi'de arka planda servis sonlanması | Gönderim zaten ön plan servisi; mevcut aktarım gibi. |
| Yeni bağımlılıkların indirilememesi | Google Maven ve Maven Central'a erişim bu makinede doğrulandı. |

---

## 10. Aşamalar

1. **Temel:** bağımlılıklar, izinler, kamera önizlemesi, fotoğraf çek → onayla → bilgisayara gönder.
2. **Tarama çekirdeği:** `core/scan` modülleri ve testleri (bölüm 8'deki tablo).
3. **Belge ekranları:** belge modu, düzenleme, çok sayfalı inceleme, kitaplığa kaydet.
4. **Taramalarım:** liste ve belge görünümü; aç, paylaş, gönder, yeniden adlandır, sil; galeriden içe aktarma.
5. **Metin tanıma:** ML Kit entegrasyonu, aranabilir PDF, tanınan metnin uygulamada gösterilmesi.
6. **Kapanış:** dizeler, README ve sürüm notları, PLAN.md notu, tam derleme ve test koşusu.

**Durum (2026-12-04):** altı aşama da yazıldı. `assembleDebug` hatasız derlenir; 65 birim testin
63'ü geçer, 2'si masaüstü ikili dosyası istediği için atlanır (mevcut durum). İlk telefon testinde
çıkan iki sorun (kaydetme hatası ve siyah-beyaz kalitesi) giderildi; bkz. bölüm 12. İkinci testte çıkan
iki sorun (fotoğrafın ters dönmesi ve siyah-beyazda yazının silinmesi) giderildi; bkz. bölüm 13. Telefonda
yapılacak denetimler bölüm 8'in sonunda listelenmiştir; telefon bağlıyken hata ayıklama derlemesinin
kurulması engellendiği için henüz yapılamadı.

Kodun yerleri: çekim ve düzenleme akışı `ui/CameraActivity.kt`, kitaplık `ui/ScanLibraryActivity.kt`,
cihaz seçme ve gönderim durumu `ui/SendTo.kt`, kaydetme `scan/ScanSaver.kt`, sayfa üretimi
`scan/PageRenderer.kt`, metin tanıma `scan/Ocr.kt`, saf Kotlin görüntü işleme ve PDF `core/scan/`.

---

## 11. Verilen karar: metin tanıma (OCR)

Adobe Scan, Microsoft Lens ve CamScanner'da olduğu için "temel" sayılabilecek metin tanıma için
üç seçenek sunuldu: aranabilir PDF, yalnız metin kopyalama, OCR yok.

**Verilen karar (2026-12-03): aranabilir PDF.** Uygulama yaklaşık 7–8 MB büyür (PDFBox ve ML Kit
modeli). Planın geri kalanı olduğu gibi onaylandı; uygulanmaya bu belgeye göre başlandı.

**Not (uygulamadan sonra):** büyüme tahmin edilenden fazla çıktı. Hata ayıklama APK'ı 36 MB'dan
89 MB'a çıktı, çünkü paketin içindeki metin tanıma motoru dört işlemci mimarisi için de bir yerel
kitaplık getiriyor (toplam yaklaşık 41 MB). Sürüm derlemesinde mimari başına ayrı APK çıkarsa
telefona inen dosya yaklaşık 30 MB olur. Modelin Google Play servisleriyle indirildiği "paket dışı"
sürümü (APK'yi küçültür, ilk kullanımda indirme ve Play servislerini gerektirir) istenirse sonra
değiştirilebilir.

---

## 12. İlk telefon testinden sonra: kaydetme hatası ve siyah-beyaz eşik

Telefonda (Xiaomi) siyah-beyaz efekt seçiliyken **Kaydet ve gönder** `Could not save: unknown substFormat 0`
veriyordu ve siyah-beyaz efekt kâğıdı beyazlatırken yazıyı zayıf bırakıyordu.

**Kaydetme hatası.** Görünmez metin katmanı için telefonun sistem yazı tipi kullanılıyordu. PDFBox-Android
yazı tipinin tablolarını okurken bazı telefon yazı tiplerinde desteklemediği bir biçime rastlıyor ve özel
durum fırlatıyordu; bu, belge klasörünün silinmesine ve kaydetmenin başarısız olmasına yol açıyordu.
Çözüm iki katlı:

* Yazı tipi artık APK'nın içinde: `assets/fonts/Roboto-Regular.ttf` (Apache 2.0, lisans dosyası yanında).
  Türkçe karakterleri ve sık kullanılan simgeleri kapsar; her telefonda aynıdır.
* `PdfExporter` yazı tipini okuyamadığında kaydetmeyi durdurmaz: metin katmanını atlar ve PDF'i sayfa
  görüntüleriyle yazar. Aranabilirlik bir kolaylıktır, kaydetme ondan önemli değildir.

Bilinen küçük sınırlama: PDFBox'ın glif araması tırnak, uzun tire ve `€`/`₺` gibi bazı işaretleri görmüyor;
bu işaretler metin katmanında atlanır (sözcüğün geri kalanı aranır).

**Siyah-beyaz eşik.** Bu eşik yerini bölüm 13'teki ikinci eşiğe bıraktı; aşağıda ilk adımın kaydı vardır.

Eski eşik 20 piksellik blokların ortalamasının %88'ini kullanıyordu. Blok boyu yazı
satırıyla aynı boyda olduğundan eşik satırdan satıra oynuyor, ince çizgiler kopuyor ya da birbirine
yapışıyordu; eşikte kontrast terimi yoktu, bu yüzden soluk yazı kayboluyordu. Yeni eşik beş adımdan
oluşur (boyutlar görüntünün kısa kenarının kesri):

1. **Kağıt haritası:** parlaklığın morfolojik kapanması (genişletme sonra aşındırma, kare eleman, kısa
   kenarın %0,9'u). Yazı çizgileri gibi ince koyulukları siler, gölge kenarlarını korur.
2. **Oran:** parlaklık / kağıt haritası. Kâğıt gölgede de olsa her yerde 1'e yakın olur; eşik artık gölgeden
   etkilenmez.
3. **Sauvola eşiği** oran üzerinde, kısa kenarın %6,25'i genişliğinde bir pencerede:
   T = m·(1 + k·(s/R − 1)), k = 0,16, R = 0,5. Yazı arasında kontrast yüksek olduğundan eşik yükselir ve
   soluk (kurşun kalem) yazı da siyah olur; tekdüze alanda eşik düşer, gürültü beyaz kalır.
4. **Kurtarma eşiği:** sayfa genişliğindeki (kısa kenarın %50'si) pencerenin ortalamasının %60'ından koyu
   her şey siyahtır. Kapanmanın dolduramadığı geniş koyu bloklar (logo, fotoğraf, karekod) deliksiz kalır.
   Pencere çok geniş olduğundan gölge içindeki kâğıt bu eşiğin üstünde kalır; tüm sayfaya tek bir eşik
   uygulanıyor olsaydı derin gölgedeki kâğıt lekelenir, gölgedeki soluk yazı siyah bloğa dönüşürdü.
5. **Ayıklama:** sekiz komşusundan en çok biri siyah olan siyah noktalar beyaz yapılır.

Her adım tam sayılarla ve kayan pencerelerle çalışır (integral görüntüsü için ek bellek ayrılmaz); tam
sayfa (1697×2400) bilgisayarda yaklaşık 0,2 saniye sürer. Sonuç, aynı aritmetiği kullanan Python
referansıyla dokuz görüntüde piksel piksel doğrulandı; yapay fotoğraflarda (gölge, sert ışık, gürültü,
bulanıklık, fiş, kart) esneklikle karşılaştırıldı.

**Hazır açık kaynak model/uygulama arayışı.** Doğrudan eklenebilecek, izinli ve küçük bir kütüphane ya da
model bulunamadı: OpenCV tabanlı tarayıcılar NDK derlemesi ve 13 MB'lık bir ikili gerektiriyor (planda
OpenCV'den bu yüzden vazgeçilmişti), ~150–180 MB'lık görüntü iyileştirme modelleri (SBB, DocRes) telefondaki
kullanım için çok büyük, DE-GAN GPL lisanslı, ML Kit Document Scanner Play servisleri istiyor. Sauvola
ailesi eşikler (BoofCV `ThresholdNiblackFamily`, Apache 2.0; Doxa, CC0) bu iş için standarttır ve 2023'te
68 algoritmanın telefon fotoğrafları üzerinde karşılaştırıldığı bir çalışmada en iyiler arasında yer alır;
bu yüzden aynı algoritma familiesi sıfır bağımlılıkla Kotlin'e yazıldı.

**Telefonda hâlâ kontrol edilecekler:** siyah-beyaz kaydetmenin artık çalıştığı, PDF'in telefonda
açılıp içinde arama yapılabildiği, yeni siyah-beyaz görünümün gerçek çekimlerde beğenildiği.

---

## 13. İkinci telefon testinden sonra: fotoğrafın yönü ve siyah-beyazda yazı kaybı

Telefondan iki şikâyet geldi: **fotoğraf modunda** çekilen ve bilgisayara gönderilen fotoğraf baş aşağı
çıkıyordu; **siyah-beyaz** efektte yazının bir kısmı siliniyordu (Genius Scan'de olmazken).

**Fotoğrafın yönü.** Eski akış çekimi CameraX'e dosyaya yazdırıyordu. CameraX, dönüşü kameranın
donanımından ister (`JPEG_ORIENTATION`) ve EXIF yön etiketi yazmaz. Bilgisayara inen dosyada pikseller 180°
ters dönmüş, EXIF yön etiketi ise geçersiz (0) idi: ne telefon ne bilgisayar bu dosyayı doğru
gösterebilirdi. Yeni akış dönüşü ne donanıma ne EXIF'e bırakmaz:

1. Kamera bağlanırken çekimin hedef dönüşü, algılayıcı dönüşünün sıfır kaldığı yön seçilir
   (`cameraInfo.getSensorRotationDegrees(r) == 0`). Böylece CameraX donanımdan JPEG'i döndürmesini
   istemez; kare algılayıcının kendi yönünde gelir.
2. Çekim her iki modda da bellekte alınır (`takePicture` + `OnImageCapturedCallback`).
3. Uygulama kareyi kendisi döndürür: algılayıcının dikey ekrana göre dönüşü
   (`getSensorRotationDegrees(ROTATION_0)`; bu telefonda arka kamerada 90°, ön kamerada 270°) piksellere
   uygulanır (`PageRenderer.normalizeCapture`). Etkinlik dikey kilitli olduğu için bu dönüş her zaman doğru.

Sonuç JPEG'in piksellerinde dik durur; EXIF'e bakmayan bilgisayar uygulaması da telefondaki önizleme de
aynı yönü görür. Galeriden içe aktarılan görüntüler EXIF yönüne göre döndürülmeye devam eder (orada
dosya kameradan gelmez, EXIF'e güvenilir).

**Siyah-beyaz yazı kaybı.** Bölüm 12'deki Sauvola eşiği kâğıdı güzel beyazlatıyordu ama soluk ve bulanık
yazıyı, özellikle ışığın zayıf düştüğü yerlerde siliyordu. Bunun yerine beş adımlı bir seçim yazıldı
(boyutlar kısa kenarın kesri):

1. **Kağıt haritası ve oran** (bölüm 12'deki gibi): parlaklık / kağıt. Gölge etkisi kalkar.
2. **Kalınlık:** oranın 3×3 açılması (`thick`) ve 5×5 aşınması (`deep`). Bir–iki piksellik çizgiler (kareli
   kâğıt) kâğıt değerine döner; üç pikselden kalın çizgiler kalır.
3. **Yerel düzey:** oranın birkaç yazı satırı genişliğindeki penceredeki en küçük değeri. Eşikler yerel
   düzey ile kağıt arasındaki yola oranlanır; çevrede yazı yoksa düzey 150 ile sınırlanır (küçük resimde
   209), böylece açık lekeler mürekkep olmaz.
4. **İşaretler:** beş piksel kalın ve yeterince koyu çizgilerin içi, oranı 179'dan koyu her piksel ve kâğıdın
   parlaklığının %35'inden koyu her şey **tohum**dur; tohuma bağlı üç piksel kalın çizgiler **çekirdek**
   (kesin mürekkep) olur. Tohumsuz bileşenler yalnız noktalama büyüklüğünün üstünde bir alana
   ulaşınca kalır (elle çizilmiş uzun ince çizgi). Böylece harflerin ince kısımları kopmaz.
5. **Zayıf kenar ve ayıklama:** yerel düzeyden kâğıda doğru yolun %80'ine kadar açık pikseller, kesin
   mürekkebin 3 piksel komşuluğundaysa tutulur (yazının bulanık kenarı). En son noktadan küçük
   bileşenler ayıklanır.

**Ölçülen sınırlama.** Telefonun gerçek fotoğrafında (kareli defter) kareli çizgiler mürekkebe neredeyse
eşit koyuluktadır: kâğıda göre parlaklık oranları (1 = kâğıt) keskin yerde 0,81–0,88, bulanık yerde
0,76–0,88; bulanık yerdeki yazı da 0,74–0,87 aralığındadır. Çizgiler açılmadan sonra da üç pikselden
kalındır. Yani çizgileri yazıdan koyuluk ya da kalınlıkla ayırmak her zaman soluk yazıyı da götürür.
Yazının bütünlüğü seçildi: yazı her yerde dolgun kalır; keskin çekimlerde (tarama) kareli çizgiler büyük
ölçüde kalkar, bulanık çekimde görünür kalır.

**Doğrulama.** İki yeni birim testi (`blackAndWhiteKeepsLightBlurredStrokes`,
`blackAndWhiteDropsLightThinGridLines`) ve gerçek fotoğraflar: tam sayfa, küçük resim ve önizleme aynı
görünümü verir. Tam sayfanın telefonda işlenme süresi telefonda ölçülecektir.

**Telefonda kontrol edilecekler:** fotoğraf modunda çekilen fotoğrafın telefonda ve bilgisayarda dik
durduğu; tarama modunda sayfanın da dik olduğu; siyah-beyaz görünümün beğenildiği. Bu oturumda telefon
üzerine kurulum ve dokunma girişi engellendiği için (hata ayıklama derlemesi kurulamadı) bu denetimler
yapılamadı.
