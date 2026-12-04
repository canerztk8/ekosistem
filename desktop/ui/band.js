// Ekosistem notification band: pairing code, accept/decline and transfer notices.
// UI strings follow the language stored in the app settings (English by default, Turkish optional).

const band = document.getElementById('band');
let invoke = null;
let timer = null;
let lang = 'en';
let last = null;
let visible = false;

const STRINGS = {
  en: {
    wantsToPair: '{name} wants to pair', enterCode: 'Enter this code on the device',
    codeNote: 'The code is valid for two minutes. If you did not start this request, close it.',
    verifyTitle: 'Is this code shown on {name} too?', verifySub: 'Pairing check',
    verifyNote: 'Pair only if both devices show the same code.',
    verifyYes: 'Yes, same code', verifyNo: 'No',
    wantsToSend: '{name} wants to send files', filesCount: '{n} files · {size}', oneFile: '1 file · {size}',
    decline: 'Decline', accept: 'Accept', sentFiles: '{name} sent files', receivedCount: '{n} files received',
    oneReceived: '1 file received', openFolder: 'Open folder', transferDone: '{name}: transfer complete',
    sentCount: '{n} files sent', oneSent: '1 file sent', sentText: '{name} sent text',
    sentLink: '{name} sent a link', openLink: 'Open link', linkCopied: 'The link is also copied to the clipboard',
    copiedToClipboard: 'Text copied to the clipboard', problem: 'Something went wrong', transferCancelled: 'Transfer cancelled',
  },
  tr: {
    wantsToPair: '{name} eşleşmek istiyor', enterCode: 'Bu kodu cihaza girin',
    codeNote: 'Kod iki dakika geçerlidir. Bu isteği siz başlatmadıysanız kapatın.',
    verifyTitle: '{name} ekranında da bu kod mı var?', verifySub: 'Eşleşme doğrulaması',
    verifyNote: 'Yalnızca iki cihazda da aynı kod görünüyorsa eşleşin.',
    verifyYes: 'Evet, aynı kod', verifyNo: 'Hayır',
    wantsToSend: '{name} dosya göndermek istiyor', filesCount: '{n} dosya · {size}', oneFile: '1 dosya · {size}',
    decline: 'Reddet', accept: 'Kabul et', sentFiles: '{name} dosya gönderdi', receivedCount: '{n} dosya alındı',
    oneReceived: '1 dosya alındı', openFolder: 'Klasörü aç', transferDone: '{name}: aktarım tamam',
    sentCount: '{n} dosya gönderildi', oneSent: '1 dosya gönderildi', sentText: '{name} metin gönderdi',
    sentLink: '{name} bir bağlantı gönderdi', openLink: 'Bağlantıyı aç', linkCopied: 'Bağlantı panoya da kopyalandı',
    copiedToClipboard: 'Metin panoya kopyalandı', problem: 'Bir sorun oluştu', transferCancelled: 'Gönderim iptal edildi',
  },
};

function t(key, vars) {
  let text = (STRINGS[lang] || STRINGS.en)[key] ?? STRINGS.en[key] ?? key;
  if (vars) {
    for (const [k, v] of Object.entries(vars)) text = text.replaceAll(`{${k}}`, String(v));
  }
  return text;
}

function formatBytes(n) {
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(0)} KB`;
  if (n < 1024 * 1024 * 1024) return `${(n / 1024 / 1024).toFixed(1)} MB`;
  return `${(n / 1024 / 1024 / 1024).toFixed(2)} GB`;
}
function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}
function hide() { visible = false; invoke('hide_band'); }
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
  visible = true;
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
      head.querySelector('.title').textContent = t('wantsToPair', { name: msg.peerName });
      head.querySelector('.sub').textContent = t('enterCode');
      const pin = document.createElement('div');
      pin.className = 'pin';
      pin.textContent = msg.pin;
      const text = document.createElement('div');
      text.className = 'text';
      text.textContent = t('codeNote');
      band.append(head, pin, text, close);
      schedule(115000);
      break;
    }
    case 'pairVerify': {
      // İki ekranda da aynı olan kod: kullanıcı "Evet" demeden eşleşme tamamlanmaz.
      head.querySelector('.title').textContent = t('verifyTitle', { name: msg.peerName });
      head.querySelector('.sub').textContent = t('verifySub');
      const code = document.createElement('div');
      code.className = 'pin';
      code.textContent = String(msg.code ?? '').replace(/^(\d{3})(\d{3})$/, '$1 $2');
      const text = document.createElement('div');
      text.className = 'text';
      text.textContent = t('verifyNote');
      actions.append(
        button(t('verifyNo'), 'ghost', () => { invoke('band_result', { requestId: msg.requestId, value: false }); hide(); }),
        button(t('verifyYes'), 'primary', () => { invoke('band_result', { requestId: msg.requestId, value: true }); hide(); }),
      );
      band.append(head, code, text, actions, close);
      // Sunucu 20 saniyede vazgeçer; bant ondan önce kapanır.
      schedule(19000);
      break;
    }
    case 'accept': {
      const total = (msg.files || []).reduce((s, f) => s + (f.size || 0), 0);
      head.querySelector('.title').textContent = t('wantsToSend', { name: msg.peerName });
      head.querySelector('.sub').textContent = msg.files.length === 1
        ? t('oneFile', { size: formatBytes(total) })
        : t('filesCount', { n: msg.files.length, size: formatBytes(total) });
      const names = document.createElement('div');
      names.className = 'names';
      names.textContent = msg.files.map((f) => f.name).join(', ');
      actions.append(
        button(t('decline'), 'ghost', () => { invoke('band_result', { requestId: msg.requestId, value: false }); hide(); }),
        button(t('accept'), 'primary', () => { invoke('band_result', { requestId: msg.requestId, value: true }); hide(); }),
      );
      band.append(head, names, actions, close);
      schedule(14000);
      break;
    }
    case 'received': {
      head.querySelector('.title').textContent = t('sentFiles', { name: msg.peerName });
      head.querySelector('.sub').textContent = msg.count === 1 ? t('oneReceived') : t('receivedCount', { n: msg.count });
      const names = document.createElement('div');
      names.className = 'names';
      names.textContent = msg.names.join(', ');
      actions.append(button(t('openFolder'), 'ghost', () => { invoke('open_path', { path: msg.dir }); hide(); }));
      band.append(head, names, actions, close);
      schedule(8000);
      break;
    }
    case 'sent': {
      head.querySelector('.title').textContent = t('transferDone', { name: msg.peerName });
      head.querySelector('.sub').textContent = msg.count === 1 ? t('oneSent') : t('sentCount', { n: msg.count });
      band.append(head, close);
      schedule(4000);
      break;
    }
    case 'clipboard': {
      // Karşı cihazdan gelen metin panoya kopylanır; içinde web bağlantısı varsa tek tıkla açılır.
      const link = typeof msg.link === 'string' ? msg.link : null;
      head.querySelector('.title').textContent = link ? t('sentLink', { name: msg.peerName }) : t('sentText', { name: msg.peerName });
      head.querySelector('.sub').textContent = link ? t('linkCopied') : t('copiedToClipboard');
      band.appendChild(head);
      if (msg.text) {
        const preview = document.createElement('div');
        preview.className = 'names';
        preview.textContent = msg.text;
        band.appendChild(preview);
      }
      if (link) {
        actions.appendChild(button(t('openLink'), 'primary', () => { invoke('open_url', { url: link }); hide(); }));
        band.appendChild(actions);
      }
      band.appendChild(close);
      schedule(link ? 15000 : 6000);
      break;
    }
    case 'error': {
      head.querySelector('.title').textContent = 'Ekosistem';
      head.querySelector('.sub').textContent = t('problem');
      const text = document.createElement('div');
      text.className = 'text err';
      text.textContent = msg.message;
      band.append(head, text, close);
      schedule(8000);
      break;
    }
    default:
      visible = false;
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
  try {
    const s = await invoke('get_settings');
    lang = s.language || 'en';
  } catch (e) {
    lang = 'en';
  }
  await tauri.event.listen('band', (e) => { last = e.payload; render(e.payload); });
  await tauri.event.listen('language-changed', (e) => {
    lang = (e.payload && e.payload.language) || 'en';
    // Ekranda duran mesaj yeni dille yeniden çizilir.
    if (last && visible) render(last);
  });
  // Pencere ilk kez açıldığında olay kaçmış olabilir; son içeriği iste.
  invoke('band_ready');
}

main();
