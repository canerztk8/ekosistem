// Ekosistem bildirim bandı: eşleşme kodu gösterme, onay isteme ve bildirimler.

const band = document.getElementById('band');
let invoke = null;
let timer = null;

function formatBytes(n) {
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(0)} KB`;
  return `${(n / 1024 / 1024).toFixed(1)} MB`;
}
function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}
function hide() { invoke('hide_band'); }
function schedule(ms) {
  clearTimeout(timer);
  timer = setTimeout(hide, ms);
}
function button(label, cls, onClick) {
  const b = document.createElement('button');
  b.className = cls;
  b.textContent = label;
  b.addEventListener('click', onClick);
  return b;
}

function render(msg) {
  clearTimeout(timer);
  band.innerHTML = '';
  const head = document.createElement('div');
  head.className = 'head';
  head.innerHTML = `<img src="logo.png" alt=""><div><div class="title"></div><div class="sub"></div></div>`;
  const close = document.createElement('button');
  close.className = 'close';
  close.textContent = '×';
  close.addEventListener('click', hide);
  const actions = document.createElement('div');
  actions.className = 'actions';

  switch (msg.mode) {
    case 'pairShow': {
      head.querySelector('.title').textContent = `${msg.peerName} eşleşmek istiyor`;
      head.querySelector('.sub').textContent = 'Bu kodu cihaza girin';
      const pin = document.createElement('div');
      pin.className = 'pin';
      pin.textContent = msg.pin;
      const text = document.createElement('div');
      text.className = 'text';
      text.textContent = 'Kod iki dakika geçerlidir. Bu isteği siz başlatmadıysanız kapatın.';
      band.append(head, pin, text, close);
      schedule(115000);
      break;
    }
    case 'accept': {
      const total = (msg.files || []).reduce((s, f) => s + (f.size || 0), 0);
      head.querySelector('.title').textContent = `${msg.peerName} dosya göndermek istiyor`;
      head.querySelector('.sub').textContent = `${msg.files.length} dosya · ${formatBytes(total)}`;
      const names = document.createElement('div');
      names.className = 'names';
      names.textContent = msg.files.map((f) => f.name).join(', ');
      actions.append(
        button('Reddet', 'ghost', () => { invoke('band_result', { requestId: msg.requestId, value: false }); hide(); }),
        button('Kabul et', 'primary', () => { invoke('band_result', { requestId: msg.requestId, value: true }); hide(); }),
      );
      band.append(head, names, actions, close);
      schedule(14000);
      break;
    }
    case 'received': {
      head.querySelector('.title').textContent = `${msg.peerName} dosya gönderdi`;
      head.querySelector('.sub').textContent = `${msg.count} dosya alındı`;
      const names = document.createElement('div');
      names.className = 'names';
      names.textContent = msg.names.join(', ');
      actions.append(button('Klasörü aç', 'ghost', () => { invoke('open_path', { path: msg.dir }); hide(); }));
      band.append(head, names, actions, close);
      schedule(8000);
      break;
    }
    case 'sent': {
      head.querySelector('.title').textContent = `${msg.peerName} aktarım tamam`;
      head.querySelector('.sub').textContent = `${msg.count} dosya gönderildi`;
      band.append(head, close);
      schedule(4000);
      break;
    }
    case 'clipboard': {
      head.querySelector('.title').textContent = `${msg.peerName} metin gönderdi`;
      head.querySelector('.sub').textContent = 'Metin panoya kopyalandı';
      band.append(head, close);
      schedule(4000);
      break;
    }
    case 'error': {
      head.querySelector('.title').textContent = 'Ekosistem';
      head.querySelector('.sub').textContent = 'Bir sorun oluştu';
      const text = document.createElement('div');
      text.className = 'text err';
      text.textContent = msg.message;
      band.append(head, text, close);
      schedule(8000);
      break;
    }
    default:
      hide();
  }
}

async function main() {
  for (let i = 0; i < 50 && !window.__TAURI__; i++) {
    await new Promise((r) => setTimeout(r, 100));
  }
  const tauri = window.__TAURI__;
  if (!tauri) return;
  invoke = (cmd, args) => tauri.core.invoke(cmd, args);
  await tauri.event.listen('band', (e) => render(e.payload));
  // Pencere ilk kez açıldığında olay kaçmış olabilir; son içeriği iste.
  invoke('band_ready');
}

main();
