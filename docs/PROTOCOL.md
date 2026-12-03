# Ekosistem Protokolü — Sürüm 1

İki taraf (Windows/Rust ve Android/Kotlin) bu sözleşmeyi ayrı ayrı uygular.
Tüm istekler **HTTPS** (TLS 1.2/1.3) üzerindendir. Gövde ve yanıtlar UTF-8 JSON'dur;
`PUT /files/{fid}` gövdesi ise ham bayttır. JSON alan adları camelCase'dir.

## 1. Kimlik ve sertifika

- Her kurulum bir kez rastgele bir `id` (UUID v4, tireli) ve bir **öz imzalı ECDSA P-256
  sertifikası** üretir; bunlar kalıcı olarak saklanır.
- `certFp` = sertifikanın DER kodlamasının SHA-256 özeti, **küçük harf onaltılık**.
- Eşleşmeden sonra her istemci yalnızca eşleşmede kaydedilen `certFp`'ye sahip sertifikaya güvenir
  (sertifika sabitleme). Sunucu adı (IP) doğrulanmaz.
- `secret` = 64 karakterlik onaltılık (256 bit) rastgele dizgi. Eşleşme sırasında kabul eden taraf
  üretir ve her iki taraf da saklar.

## 2. Yetkilendirme

`/v1/info`, `/v1/pair/start` ve `/v1/pair` dışındaki tüm isteklerde başlık:

```
Authorization: Bearer <secret>
```

Geçersiz ya da eksikse yanıt `401 {"error":"unauthorized"}`.

## 3. Uç noktalar

| Yöntem ve yol | Yetki | İstek gövdesi | Yanıt |
|---|---|---|---|
| `GET /v1/info?peer=<id>` | yok | — | `200 InfoResponse` |
| `GET /v1/health` | Bearer | — | `200 {"ok":true}` |
| `POST /v1/pair/start` | yok | `PairStartRequest` | `200 {"pinRequired":true}` |
| `POST /v1/pair` | PIN | `PairRequest` | `200 PairResponse`, `401` kod hatalı, `404` kod yok/süresi dolmuş |
| `POST /v1/transfer/prepare` | Bearer | `PrepareRequest` | `200 {"transferId":"...","accepted":true}`, `409` reddedildi |
| `PUT /v1/transfer/{transferId}/files/{fileId}` | Bearer | ham bayt, `Content-Length` zorunlu | `200 {"sha256":"..."}` |
| `POST /v1/transfer/{transferId}/done` | Bearer | — | `200 {"ok":true}` |
| `POST /v1/transfer/{transferId}/cancel` | Bearer | — | `200 {"ok":true}` |
| `POST /v1/clipboard` | Bearer | `{"text":"..."}` | `200 {"ok":true}` |

Hata yanıtları: `{"error":"<makine adı>", "message":"<insan okur, isteğe bağlı>"}`.

## 4. Türler

```jsonc
// InfoResponse
{ "id": "uuid", "name": "Görünen ad", "platform": "windows|android", "version": 1,
  "paired": true }            // paired: ?peer= ile verilen id eşleşmiş listede mi

// PairStartRequest — eşleşmeyi başlatan taraf, kabul eden tarafa gönderir
{ "id": "uuid", "name": "ad", "platform": "android" }

// PairRequest — PIN'i giren taraf gönderir
{ "id": "uuid", "name": "ad", "platform": "android",
  "pin": "123456", "certFp": "<başlatanın sertifika parmak izi>" }

// PairResponse — kabul eden taraf döner
{ "secret": "<64 hex>", "id": "uuid", "name": "ad", "platform": "windows",
  "certFp": "<kabul edenin parmak izi>" }

// FileDesc
{ "id": "dosya-id-1", "name": "foto.jpg", "size": 123456, "mime": "image/jpeg" }

// PrepareRequest
{ "files": [ FileDesc, ... ] }
```

## 5. Eşleşme akışı

1. Başlatan taraf, karşı cihazı keşfeder ve `POST /v1/pair/start` gönderir.
2. Kabul eden taraf 6 basamaklı bir PIN üretir (2 dakika geçerli, tek kullanım, en fazla
   5 yanlış deneme), **ekranında gösterir**. Yanıt gövdesinde PIN yer almaz.
3. Başlatan taraf PIN'i kullanıcıdan alır ve `POST /v1/pair` ile gönderir.
4. Kabul eden taraf `secret` üretir, karşı tarafı eşleşmiş listesine kaydeder ve `PairResponse` döner.
5. Başlatan taraf da aynı kaydı yapar. Artık iki yön de Bearer ile çalışır.

Zaten eşleşmiş bir cihaz için yeniden eşleşme gerekmez. Eşleşme tek taraftan kaldırılırsa
diğer taraftaki anahtar geçersiz olur ve yeniden eşleşmek gerekir.

## 6. Aktarım akışı

1. Gönderen `prepare` gönderir. Alan taraf eşleşmiş cihazı otomatik kabul eder
   (ya da kullanıcıya sorar; 15 saniyede yanıt yoksa reddeder → `409`).
2. Gönderen her dosya için ayrı `PUT` yapar. Alan taraf dosyayı `ad.part` olarak yazar,
   SHA-256 hesaplar, boyutu kontrol eder ve bitince `ad` olarak yeniden adlandırır.
   Yanıtın `sha256` değeri gönderenin kendi hesapladığı özetle karşılaştırılır; uyuşmazlıkta
   gönderen aynı `fileId` ile bir kez daha `PUT` yapar (alan taraf dosyanın üzerine yazar).
3. Gönderen `done` gönderir; alan taraf bildirimi gösterir.
4. Gönderen `cancel` gönderirse bu aktarıma ait yarım ve tamamlanmış dosyalar silinir.

Ad kuralları: dosya adındaki yol bileşenleri atılır, geçersiz karakterler `_` olur;
aynı adlı dosya varsa `ad (2).uzanti` biçiminde yeniden adlandırılır.

## 7. Keşif

- **mDNS/DNS-SD:** hizmet `_ekosistem._tcp.local.`, SRV bağlantı noktası HTTPS portu.
  TXT: `id`, `name`, `platform`, `version=1`.
- **UDP yedeği:** kapalı olmayan taraflar 43111/udp'den dinler. Uygulamanın seçici ekranı açıkken
  her 2 saniyede bir `255.255.255.255:43111` adresine duyuru gönderilir:
  `{"t":"hello","id":"...","name":"...","platform":"android","port":43110,"v":1,"reply":false}`
  Alan taraf kendi duyurusunu `reply:true` ile gönderenin adresine tek noktaya yayınlar.
- Varsayılan HTTPS bağlantı noktası: **43110/tcp**. Meşgulse sıradaki 9 kapı denenebilir;
  gerçek port mDNS SRV kaydında ve UDP duyurusunda iletilir.
