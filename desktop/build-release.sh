#!/usr/bin/env bash
# İmzalı Windows kurulum dosyasını ve güncelleme bildirimini (latest.json) üretir.
# İmza anahtarı desktop/.keys altında durur; depoya girmez. Eksikse önce
#   npx tauri signer generate -w .keys/ekosistem.key
# ile oluşturun ve .keys/signing.env içine TAURI_SIGNING_PRIVATE_KEY_PASSWORD yazın.
set -euo pipefail
cd "$(dirname "$0")"
if [ ! -f .keys/ekosistem.key ]; then
  echo "HATA: desktop/.keys/ekosistem.key yok. Güncelleme imzası üretilemez." >&2
  exit 1
fi
set -a
. ./.keys/signing.env
set +a
# CLI anahtarı içerik olarak ister (dosya yolu base64 sanılıp hata verir).
export TAURI_SIGNING_PRIVATE_KEY="$(cat .keys/ekosistem.key)"
npx tauri build
node scripts/make-latest.js
