# Ekosistem Protokolü — Sürüm 2

İki taraf (Windows/Rust ve Android/Kotlin) bu sözleşmeyi ayrı ayrı uygular.
Tüm istekler **HTTPS** (TLS 1.2/1.3) üzerindendir. Gövde ve yanıtlar UTF-8 JSON'dur;
`PUT /files/{fid}` gövdesi ise ham bayttır. JSON alan adları camelCase'dir.

> **Sürüm 2'de eşleşme değişti.** Eski (v1) uygulamalar `commit` alanı göndermez; alan taraf
> bunları `400 {"error":"updateRequired"}` ile reddeder. İki uygulama da aynı sürüme güncellenmelidir.

## 1. Kimlik ve sertifika

- Her kurulum bir kez rastgele bir `id` (UUID v4, tireli) ve bir **öz imzalı ECDSA P-256
  sertifikası** üretir; bunlar kalıcı olarak saklanır.
- `certFp` = sertifikanın DER kodlamasının SHA-256 özeti, **küçük harf onaltılık** (64 karakter).
  Eşleşme kayıtlarına yalnızca bu biçim kabul edilir.
- Eşleşmeden sonra her istemci yalnızca eşleşmede kaydedilen `certFp`'ye sahip sertifikaya güvenir
  (sertifika sabitleme; parmak izi yoksa ya da uyuşmazsa bağlantı kurulmaz). Sunucu adı (IP)
  doğrulanmaz.
- `secret` = 64 karakterlik onaltılık Bearer sırrı. **Ağda hiç iletilmez**: iki taraf da eşleşme
  sırasında hesaplanan ortak ECDH sırrından aynı girdilerle türetir (bkz. §5).

## 2. Yetkilendirme

`/v1/info`, `/v1/pair/start`, `/v1/pair` ve `/v1/pair/verify` dışındaki tüm isteklerde başlık:

```
Authorization: Bearer <secret>
```

Geçersiz ya da eksikse yanıt `401 {"error":"unauthorized"}`. Sır karşılaştırması sabit zamanlıdır.

Bir istemci eşleşmiş cihazdan `401` alırsa ya da sertifika kaydedilen parmak iziyle uyuşmazsa,
karşı taraf eşleşmeyi kaybetmiştir: cihaz "Eşleşmiş" yerine "yeniden eşleşme gerekli" olarak
gösterilir. Uygulamalar bunu yetkili `GET /v1/health`
isteğiyle gönderimden önce de denetler (`/v1/info` herkese açıktır, sırrın geçerliliğini göstermez).

## 3. Uç noktalar

| Yöntem ve yol | Yetki | İstek gövdesi | Yanıt |
|---|---|---|---|
| `GET /v1/info?peer=<id>` | yok | — | `200 InfoResponse` |
| `GET /v1/health` | Bearer | — | `200 {"ok":true}` |
| `POST /v1/pair/start` | yok | `PairStartRequest` | `200 {"pinRequired":true}`, `429` sınır aşıldı |
| `POST /v1/pair` | PIN | `PairRequest` | `200 PairResponse`, `400 updateRequired` (commit yok), `401` PIN hatalı, `429` çok fazla hatalı PIN |
| `POST /v1/pair/verify` | taahhüt | `PairVerifyRequest` | `200 {"ok":true}`, `400` taahhüt uyuşmazlığı, `401` kayıt yok/süresi dolmuş, `409` kullanıcı onaylamadı |
| `POST /v1/transfer/prepare` | Bearer | `PrepareRequest` | `200 {"transferId":"...","accepted":true}`, `409` reddedildi, `507 insufficientStorage` yetersiz disk |
| `PUT /v1/transfer/{transferId}/files/{fileId}` | Bearer | ham bayt, `Content-Length` zorunlu | `200 {"sha256":"..."}`, `400` boyut bildirilenle uyuşmuyor |
| `POST /v1/transfer/{transferId}/done` | Bearer | — | `200 {"ok":true}` |
| `POST /v1/transfer/{transferId}/cancel` | Bearer | — | `200 {"ok":true}` |
| `POST /v1/clipboard` | Bearer | `{"text":"..."}` (en fazla 100 000 karakter) | `200 {"ok":true}` |
| `POST /v1/unpair` | Bearer | — | `200 {"ok":true}`; alan taraf gönderenin eşleşme kaydını siler |

Hata yanıtları: `{"error":"<makine adı>", "message":"<insan okur, isteğe bağlı>"}`.

`/v1/unpair` 0.3.0 ile eklendi. Eski sürümler `404` döner; gönderen bunu ve ağ hatalarını yok sayar
(kendi kaydını yine siler).

**Gövde sınırları:** kimlik doğrulamasız uç noktalarda (`info`, `pair/*`) JSON gövdesi en fazla
1 MiB; aşan istek gövde belleğe alınmadan `413` ile reddedilir. Dosya `PUT` gövdesi akış halinde
işlenir ve `Content-Length` **prepare'da bildirilen `size` ile aynı olmak zorundadır**; değilse `400`.

**Sınırlar:** aynı IP 10 dakikada en fazla 6 kez `pair/start` gönderebilir; art arda 6 hatalı PIN
denemesinden sonra eşleşme 10 dakika kapatılır (`429`). En fazla 3 bekleyen PIN ve 3 bekleyen
doğrulama olabilir; ikisi de 2 dakika geçerlidir. Aynı cihazın yeni
`pair/start` isteği o cihazın bekleyen PIN'inin yerine geçer.

## 4. Türler

```jsonc
// InfoResponse
{ "id": "uuid", "name": "Görünen ad", "platform": "windows|android", "version": 2,
  "paired": true }            // paired: ?peer= ile verilen id eşleşmiş listede mi

// PairStartRequest — eşleşmeyi başlatan taraf, kabul eden tarafa gönderir
{ "id": "uuid", "name": "ad", "platform": "android" }   // name en fazla 32 karakter

// PairRequest — PIN'i giren taraf gönderir
{ "id": "uuid", "name": "ad", "platform": "android",
  "pin": "123456", "certFp": "<başlatanın sertifika parmak izi>",
  "commit": "<SHA-256(publicKey ‖ nonce), 64 hex>" }

// PairResponse — kabul eden taraf döner (sır yer almaz)
{ "id": "uuid", "name": "ad", "platform": "windows", "certFp": "<kabul edenin parmak izi>",
  "publicKey": "<kabul edenin anlık P-256 genel anahtarı, 65 bayt, hex>",
  "nonce": "<kabul edenin nonce'ı, 32 bayt, hex>" }

// PairVerifyRequest — başlatan, kendi anahtarını açıklar
{ "id": "uuid", "commit": "<aynı commit>",
  "publicKey": "<başlatanın anlık genel anahtarı, 65 bayt, hex>",
  "nonce": "<başlatanın nonce'ı, 32 bayt, hex>" }

// FileDesc — id: [A-Za-z0-9_-]{1,128}; name en fazla 255 karakter (boş olamaz); mime en fazla 128
{ "id": "dosya-id-1", "name": "foto.jpg", "size": 123456, "mime": "image/jpeg" }

// PrepareRequest — en fazla 2000 dosya
{ "files": [ FileDesc, ... ] }
```

## 5. Eşleşme akışı (sürüm 2)

Amaç, aynı ağdaki araya giren birinin (MITM) eşleşmeyi ele geçirmesini engellemek. Ekranda
gösterilen **6 basamaklı doğrulama kodu** iki tarafın da bildiği bir sırdan türetilir; araya giren
biri iki ekranda aynı kodu gösteremez.

1. Başlatan (I) bir **anlık P-256 anahtarı** ve 32 baytlık `nonceI` üretir;
   `commit = SHA-256(pubI ‖ nonceI)` hesaplar. `POST /v1/pair/start` ile PIN ister.
2. Kabul eden (A) 6 basamaklı bir PIN üretir (2 dakika geçerli, tek kullanım) ve ekranında gösterir.
3. I, kullanıcıdan aldığı PIN ile `POST /v1/pair` gönderir; gövdede `certFpI` ve `commit` yer alır.
   A, PIN'i tüketir, kendi anlık anahtarını üretir ve `PendingVerify{commit, kimlik, certFpI, anahtar}`
   kaydını tutar; yanıtta yalnızca kimliği, `certFpA`, `pubA` ve `nonceA` döner.
   I, bu adımdan sonra bağlantıyı `certFpA`'ya sabitler.
4. I, `shared = ECDH(anahtarI, pubA)` hesaplar ve iki taraf da şu kodu hesaplar:
   `code = int_be(SHA-256("ekosistem-pair-code-v2" ‖ shared ‖ nonceI ‖ nonceA ‖ certFpI ‖ certFpA)[0..8]) mod 1 000 000`,
   altı basamakla yazılır. I kodu ekranında gösterir ve hemen `POST /v1/pair/verify` gönderir
   (`commit`, `pubI`, `nonceI`); yanıtı en az 30 saniye bekler. Böylece iki ekran kodu aynı anda gösterir.
5. A, önce `SHA-256(pubI ‖ nonceI) == commit` denetler (taahhüt; saldırgan karşı tarafın
   anahtarını gördükten sonra kendi anahtarını "oturtamaz"), sonra `shared`'i ve kodu hesaplar,
   **kendi ekranında gösterir ve kullanıcıya sorar** (25 saniye içinde yanıt yoksa reddedilir → `409`).
6. Kullanıcı onaylarsa iki taraf da Bearer sırrını aynı girdilerden türetir:
   `secret = hex(SHA-256("ekosistem-pair-secret-v2" ‖ shared ‖ nonceI ‖ nonceA ‖ certFpI ‖ certFpA
   ‖ u32le(len(idI)) ‖ idI ‖ u32le(len(idA)) ‖ idA))`.
   A, I'ı eşleşmiş listesine kaydeder ve `200 {"ok":true}` döner.
7. I bu yanıttan sonra kendi kullanıcısına da "iki kod aynı mı?" diye sorar ve **yalnızca onaylanırsa**
   kaydeder. Kullanıcı "hayır" derse ya da pencereyi kapatırsa I hiçbir şey kaydetmez ve yeni sırla
   `POST /v1/unpair` göndererek A'daki kaydı da sildirir.

Genel anahtarlar X9.62 sıkıştırılmamış biçimdedir (`04 ‖ x ‖ y`, 65 bayt); alan tarafın eğri
üzerinde olduğunu doğrular. Parmak izleri küçük harf onaltılık olarak (64 ASCII bayt) kullanılır.

Zaten eşleşmiş bir cihaz için yeniden eşleşme gerekmez. Eşleşme bir taraftan kaldırılınca
o taraf `POST /v1/unpair` ile diğerine haber verir. Haber ulaşmazsa (cihaz kapalı) diğer taraf bunu
ilk yetkili istekte `401` ile anlar ve yeniden eşleşme önerir.

## 6. Aktarım akışı

1. Gönderen `prepare` gönderir. Alan taraf dosya kayıtlarını doğrular (ad, mime, boyut) ve
   **diskte en az `toplam boyut + 200 MiB` boş alan** olduğunu denetler; yoksa `507`.
   Eşleşmiş cihazdan gelen aktarım için kullanıcıya sorulur (varsayılan; ayarlardan kapatılabilir);
   reddedilirse ya da 45 saniye içinde yanıt gelmezse `409`.
2. Gönderen her dosya için ayrı `PUT` yapar. Alan taraf dosyayı `<ad>.ekosistem-part` olarak
   yazar (yarım dosya tarayıcıların `.part` dosyalarıyla karışmaz), SHA-256 hesaplar ve bitince
   `ad` olarak yeniden adlandırır. `Content-Length` bildirilen boyuttan farklıysa istek baştan
   reddedilir; gövde bildirilen boyutu aşarsa aktarım kesilir ve dosya silinir.
   Yanıtın `sha256` değeri gönderenin kendi hesapladığı özetle karşılaştırılır; uyuşmazlıkta
   gönderen aynı `fileId` ile bir kez daha `PUT` yapar.
3. Gönderen `done` gönderir; alan taraf bildirimi gösterir.
4. Gönderen `cancel` gönderirse bu aktarıma ait yarım ve tamamlanmış dosyalar silinir.
   **Ağ hatasında** (bağlantı kopması, karşı uygulamanın kapanması) gönderen `cancel` yerine
   `done` göndermeye çalışır: tamamlanan dosyalar alıcıda kalır ve bildirilir.

Ad kuralları: dosya adındaki yol bileşenleri atılır, denetim/bidi/görünmez karakterler ve
Windows'ta geçersiz karakterler `_` olur, ad 255 karakterle sınırlanır; aynı adlı dosya varsa
`ad (2).uzanti` biçiminde yeniden adlandırılır.

## 7. Keşif

- **mDNS/DNS-SD:** hizmet `_ekosistem._tcp.local.`, SRV bağlantı noktası HTTPS portu.
  TXT: `id`, `name` (en fazla 32 karakter), `platform`, `version=2`.
- **UDP yedeği:** kapalı olmayan taraflar 43111/udp'den dinler. Uygulamanın seçici ekranı açıkken
  her 2 saniyede bir `255.255.255.255:43111` adresine duyuru gönderilir:
  `{"t":"hello","id":"...","name":"...","platform":"android","port":43110,"v":2,"reply":false}`
  Alan taraf kendi duyurusunu `reply:true` ile gönderenin adresine tek noktaya yayınlar.
  UDP ile görülen bir cihaz 90 saniye boyunca duyuru yapmazsa listeden düşer.
- Varsayılan HTTPS bağlantı noktası: **43110/tcp**. Meşgulse sıradaki 9 kapı denenebilir;
  gerçek port mDNS SRV kaydında ve UDP duyurusunda iletilir.
