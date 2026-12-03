// Windows güncelleme bildirimi (latest.json) üretir: tauri-plugin-updater bunu okur,
// imzayı tauri.conf.json'daki genel anahtarla doğrular ve kurulum dosyasını indirir.
// Kullanım: node desktop/scripts/make-latest.js  (npx tauri build'den sonra)
const fs = require('fs');
const path = require('path');

const desktop = path.resolve(__dirname, '..');
const conf = JSON.parse(fs.readFileSync(path.join(desktop, 'src-tauri/tauri.conf.json'), 'utf8'));
const version = conf.version;
const bundle = path.join(desktop, 'target/release/bundle/nsis');
const installer = `Ekosistem_${version}_x64-setup.exe`;
const sigPath = path.join(bundle, `${installer}.sig`);
if (!fs.existsSync(sigPath)) {
  console.error(`İmza dosyası yok: ${sigPath}\nÖnce desktop/build-release.sh ile imzalı derleme yapın.`);
  process.exit(1);
}
const notesFile = path.resolve(desktop, '../RELEASE_NOTES.md');
const latest = {
  version,
  notes: fs.existsSync(notesFile) ? fs.readFileSync(notesFile, 'utf8').trim() : '',
  pub_date: new Date().toISOString(),
  platforms: {
    'windows-x86_64': {
      signature: fs.readFileSync(sigPath, 'utf8').trim(),
      url: `https://github.com/canerztk8/ekosistem/releases/download/v${version}/${installer}`,
    },
  },
};
const out = path.join(desktop, 'target/release/bundle/latest.json');
fs.writeFileSync(out, JSON.stringify(latest, null, 2) + '\n');
console.log(`Yazıldı: ${out} (v${version})`);
