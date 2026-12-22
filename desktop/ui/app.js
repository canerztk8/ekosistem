// Ekosistem main window. The Tauri API is used through window.__TAURI__ (withGlobalTauri).
// UI strings: English by default, Turkish as an option (see STRINGS). The choice is stored
// in the app settings and also drives the tray menu and the notification band.

const $ = (id) => document.getElementById(id);
let tauri = null;
let devices = [];
let selected = [];
let sending = false;
let sendingText = false;
let pairingBusy = false;
let refreshSeq = 0;
let refreshTimer = null;
let lang = 'en';

const STRINGS = {
  en: {
    openFolder: 'Received files', tabSend: 'Send', tabDevices: 'Devices', tabSettings: 'Settings',
    fwTitle: 'The phone may not be able to see this computer.',
    fwText: 'Windows Firewall has not been given permission for this app.',
    fwFix: 'Allow', fwAllowed: 'Firewall permission added', fwWaiting: 'Waiting for approval…',
    fwPublic: 'This network is marked "Public" in Windows. Ekosistem accepts connections on Private networks only: Settings > Network & internet > Wi-Fi > this network > Network profile type > Private.',
    dropHint: 'Drag files here', or: 'or', pickFiles: 'Choose files', clear: 'Clear',
    sendTo: 'Send to',
    sendTextTitle: 'Or send text or a link', sendTextPlaceholder: 'Type or paste text or a link',
    sendTextHint: 'Click "Send text" next to a device below. The text is copied to the clipboard there; a link can be opened with one click.',
    paste: 'Paste', clipboardEmpty: 'The clipboard is empty', sendText: 'Send text',
    textSent: 'Text sent to {name} ✓', textSendFailed: 'Could not send the text',
    sendHint: 'The Ekosistem app must be open on the other device and both devices must be on the same Wi-Fi.',
    devicesHint: 'If a device is missing, open the app on it; it appears in the list within a few seconds.',
    addByIpTitle: 'Add a device by IP address',
    addByIpHint: 'If discovery does not work, enter the address shown in the phone app.',
    add: 'Add', thisDeviceName: "This device's name", language: 'Language',
    downloadFolder: 'Folder for received files', chooseFolder: 'Choose folder',
    autostart: 'Start at login', askBeforeAccept: 'Ask before every transfer',
    explorerMenu: 'Add "Send with Ekosistem" to the right-click menu',
    explorerHint: 'Right-click a file in File Explorer and choose Ekosistem (in Windows 11, under "Show more options"). The "Send to" menu lists Ekosistem as well.',
    save: 'Save', saved: 'Saved', dataFolder: 'Data folder', version: 'Version',
    thisComputer: 'this computer', device: 'Device', paired: 'Paired', new: 'New',
    online: 'online', offline: 'offline', send: 'Send', unpair: 'Unpair', rename: 'Rename', pair: 'Pair',
    noDevices: 'No devices found yet. Open the app on the other device.',
    filesSelected: '{n} files selected', fileSelected: '1 file selected',
    pairCodeTitle: 'Pairing code', pairCodeText: 'Enter the six-digit code shown on {name}.',
    pairWaitTitle: 'Compare the codes', pairWaitText: '{name} now shows a code. If it is identical to this one, accept it there.',
    pairVerifyTitle: 'Was it the same code?', pairVerifyText: 'Finish only if {name} showed exactly this code.',
    pairVerifyYes: 'Yes, same code', pairNotSaved: 'The codes differed, so the devices were not paired.',
    pairAgain: 'Pair again', needsPairing: 'Pairing lost',
    needsPairingHint: '{name} no longer recognizes this computer. Pair again to send files.',
    foldersSkipped: 'Folders cannot be sent; only files were added.',
    pairCodeInvalid: 'Enter the six-digit code.', pairedWith: 'Paired with {name}',
    pairFailed: 'Pairing failed', unpairConfirm: 'Remove the pairing with {name}?',
    unpaired: 'Pairing removed', devicesListFailed: 'Could not list devices',
    ok: 'OK', cancel: 'Cancel', sendFailed: 'Could not send',
    preparing: 'Preparing…', sendingTo: 'Sending to {name}…', sentTo: 'Sent to {name} ✓',
    sentOne: '1 file sent', sentMany: '{n} files sent', cancelled: 'Transfer cancelled',
    remove: 'Remove',
    cancelNote: 'The other device discards the unfinished file.',
    tryAgain: 'Try again', dismiss: 'Dismiss', cancelSend: 'Cancel transfer',
    remaining: 'about {time} left', fileOf: '{file} ({i}/{n})',
    couldNotSave: 'Could not save', renameTitle: 'Rename device',
    renameText: 'This name is shown only on this computer.',
    namePlaceholder: 'Device name', nameRequired: 'Enter a name.',
    checkUpdates: 'Check for updates', installUpdate: 'Install update', later: 'Later',
    checkingUpdates: 'Checking…', upToDate: 'You have the latest version',
    updateAvailable: 'Version {v} available', updateFailed: 'Update failed: {m}',
    downloadingUpdate: 'Downloading update… {p}%',
  },
  tr: {
    openFolder: 'Alınan dosyalar', tabSend: 'Gönder', tabDevices: 'Cihazlar', tabSettings: 'Ayarlar',
    fwTitle: 'Telefon bu bilgisayarı göremeyebilir.',
    fwText: "Windows Güvenlik Duvarı'ndan bu uygulamaya izin verilmedi.",
    fwFix: 'İzin ver', fwAllowed: 'Güvenlik duvarı izni eklendi', fwWaiting: 'Onay bekleniyor…',
    fwPublic: 'Bu ağ Windows\'ta "Ortak ağ" olarak işaretli. Ekosistem yalnızca Özel (Private) ağlarda bağlantı kabul eder: Ayarlar > Ağ ve internet > Wi-Fi > bu ağ > Ağ profili türü > Özel.',
    dropHint: 'Dosyaları buraya sürükleyin', or: 'ya da', pickFiles: 'Dosya seç', clear: 'Temizle',
    sendTo: 'Gönderilecek cihaz',
    sendTextTitle: 'Metin ya da bağlantı gönder', sendTextPlaceholder: 'Bir metin ya da bağlantı yazın',
    sendTextHint: 'Aşağıdaki cihazın yanındaki "Metin gönder" düğmesine basın. Metin karşı cihazda panoya kopyalanır; bağlantı tek tıkla açılır.',
    paste: 'Yapıştır', clipboardEmpty: 'Pano boş', sendText: 'Metin gönder',
    textSent: '{name} cihazına metin gönderildi ✓', textSendFailed: 'Metin gönderilemedi',
    sendHint: "Karşı cihazda Ekosistem uygulamasının açık ve iki cihazın aynı Wi-Fi'te olması gerekir.",
    devicesHint: 'Bir cihaz görünmüyorsa karşı cihazda uygulamayı açın; cihaz birkaç saniye içinde listelenir.',
    addByIpTitle: 'IP adresiyle cihaz ekle',
    addByIpHint: 'Keşif çalışmazsa telefon uygulamasında gösterilen adresi elle girebilirsiniz.',
    add: 'Ekle', thisDeviceName: 'Bu cihazın adı', language: 'Dil',
    downloadFolder: 'İndirilen dosyaların klasörü', chooseFolder: 'Klasör seç',
    autostart: 'Oturum açılışında başlat', askBeforeAccept: 'Her aktarım öncesi onay iste',
    explorerMenu: '"Ekosistem ile gönder" seçeneğini sağ tık menüsüne ekle',
    explorerHint: 'Dosya Gezgini\'nde bir dosyaya sağ tıklayıp Ekosistem\'i seçin (Windows 11\'de "Daha fazla seçenek göster" altında). "Gönder" menüsünde de Ekosistem vardır.',
    save: 'Kaydet', saved: 'Kaydedildi', dataFolder: 'Veri klasörü', version: 'Sürüm',
    thisComputer: 'bu bilgisayar', device: 'Cihaz', paired: 'Eşleşmiş', new: 'Yeni',
    online: 'çevrimiçi', offline: 'çevrimdışı', send: 'Gönder', unpair: 'Eşleşmeyi kaldır',
    rename: 'Yeniden adlandır', pair: 'Eşleş',
    noDevices: 'Henüz cihaz bulunamadı. Karşı cihazda uygulamayı açın.',
    filesSelected: '{n} dosya seçildi', fileSelected: '1 dosya seçildi',
    pairCodeTitle: 'Eşleşme kodu', pairCodeText: '{name} ekranında görünen altı basamaklı kodu girin.',
    pairWaitTitle: 'Kodları karşılaştırın', pairWaitText: '{name} şimdi bir kod gösteriyor. Bu kodla aynıysa orada onaylayın.',
    pairVerifyTitle: 'Kod aynı mıydı?', pairVerifyText: 'Yalnızca {name} tam olarak bu kodu gösterdiyse tamamlayın.',
    pairVerifyYes: 'Evet, aynı kod', pairNotSaved: 'Kodlar farklı olduğu için eşleşme yapılmadı.',
    pairAgain: 'Yeniden eşleş', needsPairing: 'Eşleşme geçersiz',
    needsPairingHint: '{name} bu bilgisayarı artık tanımıyor. Göndermek için yeniden eşleşin.',
    foldersSkipped: 'Klasörler gönderilemez; yalnızca dosyalar eklendi.',
    pairCodeInvalid: 'Altı basamaklı kodu girin.', pairedWith: '{name} ile eşleşildi',
    pairFailed: 'Eşleşme başarısız', unpairConfirm: '{name} ile eşleşme kaldırılsın mı?',
    unpaired: 'Eşleşme kaldırıldı', devicesListFailed: 'Cihazlar listelenemedi',
    ok: 'Tamam', cancel: 'Vazgeç', sendFailed: 'Gönderilemedi',
    preparing: 'Hazırlanıyor…', sendingTo: '{name} cihazına gönderiliyor…', sentTo: '{name} cihazına gönderildi ✓',
    sentOne: '1 dosya gönderildi', sentMany: '{n} dosya gönderildi', cancelled: 'Gönderim iptal edildi',
    remove: 'Kaldır',
    cancelNote: 'Karşı cihaz yarım dosyayı siler.',
    tryAgain: 'Yeniden dene', dismiss: 'Kapat', cancelSend: 'Gönderimi iptal et',
    remaining: 'yaklaşık {time} kaldı', fileOf: '{file} ({i}/{n})',
    couldNotSave: 'Kaydedilemedi', renameTitle: 'Cihazı yeniden adlandır',
    renameText: 'Bu ad yalnızca bu bilgisayarda gösterilir.',
    namePlaceholder: 'Cihaz adı', nameRequired: 'Bir ad girin.',
    checkUpdates: 'Güncellemeleri kontrol et', installUpdate: 'Güncellemeyi kur', later: 'Daha sonra',
    checkingUpdates: 'Kontrol ediliyor…', upToDate: 'En son sürümü kullanıyorsunuz',
    updateAvailable: '{v} sürümü hazır', updateFailed: 'Güncelleme başarısız: {m}',
    downloadingUpdate: 'Güncelleme indiriliyor… {p}%',
  },
};

function t(key, vars) {
  let text = (STRINGS[lang] || STRINGS.en)[key] ?? STRINGS.en[key] ?? key;
  if (vars) {
    for (const [k, v] of Object.entries(vars)) text = text.replaceAll(`{${k}}`, String(v));
  }
  return text;
}

async function ready() {
  for (let i = 0; i < 50 && !window.__TAURI__; i++) {
    await new Promise((r) => setTimeout(r, 100));
  }
  tauri = window.__TAURI__;
  if (!tauri) throw new Error('Tauri API bulunamadı');
}
const invoke = (cmd, args) => tauri.core.invoke(cmd, args);
const listen = (name, handler) => tauri.event.listen(name, handler);

function formatBytes(n) {
  if (n < 1024) return `${n} B`;
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(0)} KB`;
  if (n < 1024 * 1024 * 1024) return `${(n / 1024 / 1024).toFixed(1)} MB`;
  return `${(n / 1024 / 1024 / 1024).toFixed(2)} GB`;
}

function formatDuration(seconds) {
  if (!Number.isFinite(seconds) || seconds < 0) return '';
  if (seconds < 60) return `${Math.ceil(seconds)} s`;
  if (seconds < 3600) return `${Math.ceil(seconds / 60)} min`;
  const h = Math.floor(seconds / 3600);
  const m = Math.ceil((seconds % 3600) / 60);
  return m ? `${h} h ${m} min` : `${h} h`;
}

function toast(message, isError = false) {
  const el = $('toast');
  el.textContent = message;
  el.className = `toast${isError ? ' err' : ''}`;
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => el.classList.add('hidden'), isError ? 6000 : 3000);
}

function platformLabel(p) {
  if (p === 'android') return 'Android';
  if (p === 'windows') return 'Windows';
  return p || t('device');
}

// ---------- Language ----------
// ---------- Güncelleme (GitHub Releases; imza tauri-plugin-updater ile doğrulanır) ----------

let pendingUpdate = null;

function renderUpdateNotice() {
  const notice = $('update-notice');
  if (!pendingUpdate) {
    notice.classList.add('hidden');
    return;
  }
  notice.classList.remove('hidden');
  $('update-notice-text').textContent = t('updateAvailable').replace('{v}', pendingUpdate.version);
  $('update-notes').textContent = pendingUpdate.notes || '';
}

/** Yeni sürüm varsa üstte bildirim açar; `silent` ise sonucu yalnızca sürüm bulunca gösterir. */
async function checkForUpdate(silent) {
  const status = $('s-update-status');
  if (!silent) status.textContent = t('checkingUpdates');
  try {
    const info = await invoke('check_update');
    pendingUpdate = info || null;
    renderUpdateNotice();
    if (!silent) {
      status.textContent = info
        ? t('updateAvailable').replace('{v}', info.version)
        : t('upToDate');
    }
  } catch (e) {
    if (!silent) status.textContent = t('updateFailed').replace('{m}', String(e));
  }
}

async function installUpdate() {
  const button = $('update-install');
  const bar = $('update-bar');
  button.disabled = true;
  bar.classList.remove('hidden');
  button.textContent = t('downloadingUpdate').replace('{p}', 0);
  try {
    // Windows'ta kurulum bitince uygulama yeniden başlatılır; bu satır geri dönmeyebilir.
    await invoke('install_update');
  } catch (e) {
    $('s-update-status').textContent = t('updateFailed').replace('{m}', String(e));
  }
  button.disabled = false;
  button.textContent = t('installUpdate');
  bar.classList.add('hidden');
  $('update-fill').style.width = '0';
}

function applyLanguage() {
  document.documentElement.lang = lang;
  document.querySelectorAll('[data-i18n]').forEach((el) => { el.textContent = t(el.dataset.i18n); });
  $('modal-ok').textContent = t('ok');
  $('modal-cancel').textContent = t('cancel');
  $('s-lang').value = lang;
  $('text-input').placeholder = t('sendTextPlaceholder');
  renderDevices();
  renderSelected();
  renderProgress();
  renderUpdateNotice();
}

// ---------- Tabs ----------
window.ui = {
  showTab(tab) {
    document.querySelectorAll('.tab').forEach((b) => b.classList.toggle('active', b.dataset.tab === tab));
    document.querySelectorAll('.panel').forEach((p) => p.classList.toggle('active', p.id === `tab-${tab}`));
    if (tab === 'devices') refresh();
  },
};
document.querySelectorAll('.tab').forEach((b) => b.addEventListener('click', () => window.ui.showTab(b.dataset.tab)));

// ---------- Device list ----------
async function refresh() {
  const seq = ++refreshSeq;
  try {
    const list = await invoke('list_devices');
    // Daha yeni bir istek varsa eski yanıt listeyi geri almasın.
    if (seq !== refreshSeq) return;
    devices = list;
    renderDevices();
  } catch (e) {
    toast(`${t('devicesListFailed')}: ${e}`, true);
  }
}

function deviceCard(d, mode) {
  const el = document.createElement('div');
  el.className = `device${d.online ? ' online' : ''}`;
  const info = document.createElement('div');
  info.className = 'info';
  const renamed = d.reportedName && d.reportedName !== d.name;
  const badge = d.needsPairing ? ['warn', t('needsPairing')] : d.paired ? ['ok', t('paired')] : ['', t('new')];
  info.innerHTML = `<div class="name">${escapeHtml(d.name)}<span class="badge ${badge[0]}">${escapeHtml(badge[1])}</span></div>
    <div class="meta">${escapeHtml(platformLabel(d.platform))} · ${d.online ? t('online') : t('offline')}${d.addr ? ' · ' + escapeHtml(d.addr) : ''}${renamed ? ` · ${escapeHtml(d.reportedName)}` : ''}</div>`;
  if (d.needsPairing) {
    const hint = document.createElement('div');
    hint.className = 'meta warn';
    hint.textContent = t('needsPairingHint', { name: d.name });
    info.appendChild(hint);
  }
  el.appendChild(info);

  // Eşleşmemiş ya da karşı tarafın artık tanımadığı cihaza gönderilemez: tek yol eşleşmektir.
  if (!d.paired || d.needsPairing) {
    const btn = document.createElement('button');
    btn.className = 'primary';
    btn.textContent = d.paired ? t('pairAgain') : t('pair');
    btn.disabled = pairingBusy;
    btn.addEventListener('click', () => pair(d));
    el.appendChild(btn);
  } else if (mode === 'send') {
    const btn = document.createElement('button');
    btn.className = 'primary';
    btn.textContent = t('send');
    // Çevrimdışı görünen cihaza da denenebilir: gönderirken adres yeniden aranır.
    btn.disabled = selected.length === 0 || sending || sendingText;
    btn.addEventListener('click', () => send(d));
    el.appendChild(btn);
    // Dosya seçmeden de yazılan metin ya da bağlantı tek tıkla gider.
    const txt = document.createElement('button');
    txt.className = 'ghost';
    txt.textContent = t('sendText');
    txt.disabled = !hasText() || sending || sendingText;
    txt.addEventListener('click', () => sendText(d));
    el.appendChild(txt);
  } else {
    const btn = document.createElement('button');
    btn.className = 'primary';
    btn.textContent = t('send');
    btn.disabled = selected.length === 0 || sending;
    btn.addEventListener('click', () => send(d));
    el.appendChild(btn);
    const ren = document.createElement('button');
    ren.className = 'ghost';
    ren.textContent = t('rename');
    ren.disabled = sending;
    ren.addEventListener('click', () => rename(d));
    el.appendChild(ren);
  }
  if (mode !== 'send' && d.paired) {
    const un = document.createElement('button');
    un.className = 'danger';
    un.textContent = t('unpair');
    un.addEventListener('click', () => unpair(d));
    el.appendChild(un);
  }
  return el;
}

function renderDevices() {
  for (const [id, mode] of [['send-devices', 'send'], ['device-list', 'all']]) {
    const box = $(id);
    box.innerHTML = '';
    if (!devices.length) {
      const empty = document.createElement('div');
      empty.className = 'empty';
      empty.textContent = t('noDevices');
      box.appendChild(empty);
      continue;
    }
    for (const d of devices) box.appendChild(deviceCard(d, mode));
  }
}

// ---------- File selection ----------
function addPaths(paths) {
  for (const p of paths) if (!selected.includes(p)) selected.push(p);
  renderSelected();
}
function renderSelected() {
  const box = $('selected');
  box.classList.toggle('hidden', selected.length === 0);
  $('selected-count').textContent = selected.length === 1 ? t('fileSelected') : t('filesSelected', { n: selected.length });
  // Gönderim sürerken seçim değiştirilemez: iptal düğmesi tek çıkıştır.
  $('clear').disabled = sending;
  const list = $('selected-list');
  list.innerHTML = '';
  for (const p of selected) {
    const li = document.createElement('li');
    li.textContent = p.split(/[\\/]/).pop();
    list.appendChild(li);
  }
  renderDevices();
}
/** Klasörler ayıklanır; yoksa bütün gönderim "dosya değil" hatasıyla dururdu. */
async function addDropped(paths) {
  const files = await invoke('only_files', { paths });
  if (files.length < paths.length) toast(t('foldersSkipped'), true);
  addPaths(files);
}
async function pickFiles() {
  const paths = await invoke('choose_files');
  if (paths && paths.length) addPaths(paths);
}

// ---------- Dialogs ----------
/** Modal with a text field. `kind` 'pin' (six digits) or 'text'. Resolves to the value or null. */
function askInput({ title, text, kind, value = '', placeholder = '', errorText = '', error = '' }) {
  return new Promise((resolve) => {
    const modal = $('modal');
    const input = $('modal-input');
    resetModal();
    $('modal-title').textContent = title;
    $('modal-text').textContent = text;
    input.value = value;
    input.placeholder = placeholder;
    input.maxLength = kind === 'pin' ? 6 : 32;
    input.inputMode = kind === 'pin' ? 'numeric' : 'text';
    input.classList.toggle('pin', kind === 'pin');
    $('modal-error').textContent = error;
    modal.classList.remove('hidden');
    input.focus();
    const done = (result) => {
      modal.classList.add('hidden');
      $('modal-ok').onclick = null;
      $('modal-cancel').onclick = null;
      input.onkeydown = null;
      resolve(result);
    };
    $('modal-ok').onclick = () => {
      const v = input.value.trim();
      const valid = kind === 'pin' ? /^\d{6}$/.test(v) : v.length > 0;
      if (valid) done(v);
      else $('modal-error').textContent = errorText;
    };
    $('modal-cancel').onclick = () => done(null);
    input.onkeydown = (e) => {
      if (e.key === 'Enter') $('modal-ok').click();
      if (e.key === 'Escape') done(null);
    };
  });
}

function resetModal() {
  $('modal-input').classList.remove('hidden');
  $('modal-code').classList.add('hidden');
  $('modal-actions').classList.remove('hidden');
  $('modal-ok').textContent = t('ok');
  $('modal-ok').className = 'primary';
  $('modal-cancel').textContent = t('cancel');
  $('modal-error').textContent = '';
}

/**
 * Yes/no question inside the page. window.confirm must not be used: the Tauri dialog plugin
 * replaces it with an async function, so `if (!confirm(...))` never stops anything.
 */
function askConfirm({ title, text, code = '', yes, danger = false }) {
  return new Promise((resolve) => {
    resetModal();
    $('modal-title').textContent = title;
    $('modal-text').textContent = text;
    $('modal-input').classList.add('hidden');
    $('modal-code').textContent = code;
    $('modal-code').classList.toggle('hidden', !code);
    $('modal-ok').textContent = yes;
    $('modal-ok').className = danger ? 'primary destructive' : 'primary';
    $('modal').classList.remove('hidden');
    const done = (result) => {
      closeModal();
      document.removeEventListener('keydown', onKey);
      resolve(result);
    };
    const onKey = (e) => { if (e.key === 'Escape') done(false); };
    document.addEventListener('keydown', onKey);
    $('modal-ok').onclick = () => done(true);
    $('modal-cancel').onclick = () => done(false);
    // Yıkıcı işlemde Enter yanlışlıkla onaylamasın.
    (danger ? $('modal-cancel') : $('modal-ok')).focus();
  });
}

/** Shows a message without buttons while the other device is being waited for. */
function showWaiting({ title, text, code }) {
  resetModal();
  $('modal-title').textContent = title;
  $('modal-text').textContent = text;
  $('modal-input').classList.add('hidden');
  $('modal-code').textContent = code;
  $('modal-code').classList.remove('hidden');
  $('modal-actions').classList.add('hidden');
  $('modal').classList.remove('hidden');
}

function closeModal() {
  $('modal').classList.add('hidden');
  $('modal-ok').onclick = null;
  $('modal-cancel').onclick = null;
}

// ---------- Pairing ----------
/** Six digits as two groups (`123 456`) so that they can be compared with the other screen. */
function formatCode(code) {
  const c = String(code).replace(/\D/g, '');
  return c.length === 6 ? `${c.slice(0, 3)} ${c.slice(3)}` : c;
}

async function pair(d) {
  if (pairingBusy) return;
  pairingBusy = true;
  renderDevices();
  try {
    await invoke('start_pair', { deviceId: d.id });
    let code = null;
    let error = '';
    while (!code) {
      const pin = await askInput({
        title: t('pairCodeTitle'),
        text: t('pairCodeText', { name: d.name }),
        kind: 'pin',
        errorText: t('pairCodeInvalid'),
        error,
      });
      if (!pin) return;
      try {
        code = formatCode(await invoke('complete_pair', { deviceId: d.id, pin }));
      } catch (e) {
        // Yanlış yazılan kod eşleşmeyi bitirmez; aynı pencerede düzeltilebilir.
        error = String(e);
      }
    }
    // Kod önce iki ekranda birden görünür; kullanıcı ancak bundan sonra karşılaştırabilir.
    showWaiting({ title: t('pairWaitTitle'), text: t('pairWaitText', { name: d.name }), code });
    await invoke('confirm_pair', { deviceId: d.id });
    const sameCode = await askConfirm({
      title: t('pairVerifyTitle'),
      text: t('pairVerifyText', { name: d.name }),
      code,
      yes: t('pairVerifyYes'),
    });
    await invoke('finish_pair', { deviceId: d.id, sameCode });
    if (sameCode) toast(t('pairedWith', { name: d.name }));
    else toast(t('pairNotSaved'), true);
  } catch (e) {
    toast(`${t('pairFailed')}: ${e}`, true);
  } finally {
    closeModal();
    pairingBusy = false;
    renderDevices();
    refresh();
  }
}

async function unpair(d) {
  const sure = await askConfirm({
    title: t('unpair'),
    text: t('unpairConfirm', { name: d.name }),
    yes: t('unpair'),
    danger: true,
  });
  if (!sure) return;
  try {
    await invoke('unpair', { deviceId: d.id });
    toast(t('unpaired'));
  } catch (e) {
    toast(String(e), true);
  }
  refresh();
}

async function rename(d) {
  const name = await askInput({
    title: t('renameTitle'),
    text: t('renameText'),
    kind: 'text',
    value: d.name,
    placeholder: t('namePlaceholder'),
    errorText: t('nameRequired'),
  });
  if (name === null || name === d.name) return;
  try {
    await invoke('rename_peer', { deviceId: d.id, name });
  } catch (e) {
    toast(String(e), true);
  }
  refresh();
}

// ---------- Sending ----------
// The panel at the top of the window shows the state of the current transfer so that a
// long upload is never silent: percent, bytes, speed, time left and a cancel button.
const progress = { state: 'idle', target: null, message: '', pct: 0, detail: '', hideTimer: null };
let speed = 0;
let lastSample = null;

function showProgress(state, target, message = '') {
  clearTimeout(progress.hideTimer);
  progress.state = state;
  progress.target = target;
  progress.message = message;
  progress.needsPairing = false;
  if (state === 'sending') {
    progress.pct = 0;
    progress.detail = t('preparing');
    speed = 0;
    lastSample = null;
  }
  renderProgress();
}

function renderProgress() {
  const panel = $('progress');
  if (progress.state === 'idle') {
    panel.classList.add('hidden');
    return;
  }
  panel.classList.remove('hidden');
  const target = progress.target;
  panel.className = `progress ${progress.state}`;
  const title = $('progress-title');
  const pct = $('progress-pct');
  const detail = $('progress-detail');
  const actions = $('progress-actions');
  actions.innerHTML = '';
  $('progress-fill').style.width = `${progress.pct}%`;

  if (progress.state === 'sending') {
    title.textContent = t('sendingTo', { name: target.name });
    pct.textContent = progress.pct ? `${progress.pct}%` : '';
    detail.textContent = progress.detail;
    const cancel = document.createElement('button');
    cancel.className = 'danger';
    cancel.textContent = t('cancelSend');
    cancel.addEventListener('click', async () => {
      cancel.disabled = true;
      await invoke('cancel_send');
    });
    actions.appendChild(cancel);
  } else if (progress.state === 'sent') {
    title.textContent = t('sentTo', { name: target.name });
    pct.textContent = '100%';
    $('progress-fill').style.width = '100%';
    detail.textContent = progress.detail;
  } else if (progress.state === 'cancelled') {
    title.textContent = t('cancelled');
    pct.textContent = '';
    detail.textContent = t('cancelNote');
    actions.appendChild(dismissButton());
  } else if (progress.state === 'error') {
    title.textContent = t('sendFailed');
    pct.textContent = '';
    detail.textContent = progress.message;
    const retry = document.createElement('button');
    retry.className = 'primary';
    retry.textContent = t('tryAgain');
    if (progress.needsPairing) {
      retry.textContent = t('pairAgain');
      retry.disabled = pairingBusy;
      retry.addEventListener('click', () => { showProgress('idle', null); pair(target); });
    } else {
      retry.disabled = !selected.length;
      retry.addEventListener('click', () => send(target));
    }
    actions.append(retry, dismissButton());
  }
}

function dismissButton() {
  const b = document.createElement('button');
  b.className = 'ghost';
  b.textContent = t('dismiss');
  b.addEventListener('click', () => showProgress('idle', null));
  return b;
}

function scheduleHide(ms) {
  clearTimeout(progress.hideTimer);
  progress.hideTimer = setTimeout(() => showProgress('idle', null), ms);
}

async function send(d) {
  if (!selected.length || sending) return;
  sending = true;
  showProgress('sending', d);
  renderDevices();
  try {
    await invoke('send_files', { deviceId: d.id, paths: selected });
  } catch (e) {
    sending = false;
    progress.state = 'error';
    progress.message = String(e);
    renderProgress();
    renderDevices();
  }
}

function onSendProgress(p) {
  if (progress.state !== 'sending') return;
  const pct = p.totalSize ? Math.floor((p.totalSent / p.totalSize) * 100) : 0;
  progress.pct = Math.min(100, pct);
  // Speed from the change in bytes since the previous event (smoothed).
  const now = performance.now();
  if (lastSample && p.totalSent >= lastSample.sent) {
    const instant = ((p.totalSent - lastSample.sent) / (now - lastSample.at)) * 1000;
    speed = speed ? speed * 0.7 + instant * 0.3 : instant;
  }
  lastSample = { sent: p.totalSent, at: now };
  const parts = [t('fileOf', { file: p.fileName, i: p.fileIndex + 1, n: p.fileCount }),
    `${formatBytes(p.totalSent)} / ${formatBytes(p.totalSize)}`];
  if (speed > 0) {
    parts.push(`${formatBytes(speed)}/s`);
    const left = formatDuration((p.totalSize - p.totalSent) / speed);
    if (left) parts.push(t('remaining', { time: left }));
  }
  progress.detail = parts.join(' · ');
  renderProgress();
}

function onSendDone(e) {
  sending = false;
  clearTimeout(progress.hideTimer);
  const target = progress.target;
  if (e.payload.ok) {
    // Gönderim sürerken eklenen dosyalar seçimde kalır.
    const sent = e.payload.paths || [];
    const count = sent.length;
    progress.state = 'sent';
    progress.pct = 100;
    progress.detail = count === 1 ? t('sentOne') : t('sentMany', { n: count });
    selected = selected.filter((p) => !sent.includes(p));
    scheduleHide(5000);
  } else if (e.payload.cancelled) {
    progress.state = 'cancelled';
    scheduleHide(5000);
  } else {
    progress.state = 'error';
    progress.message = e.payload.message || '';
    progress.needsPairing = !!e.payload.needsPairing;
  }
  renderProgress();
  renderSelected();
}

// ---------- Text and links ----------
function hasText() {
  return $('text-input').value.trim().length > 0;
}

/** Metni karşı cihazın panosuna gönderir; dosya gönderiminden bağımsızdır ve hızla biter. */
async function sendText(d) {
  const box = $('text-input');
  const text = box.value.trim();
  if (!text || sending || sendingText) return;
  sendingText = true;
  renderDevices();
  try {
    await invoke('send_clipboard', { deviceId: d.id, text });
    box.value = '';
    toast(t('textSent', { name: d.name }));
  } catch (e) {
    toast(`${t('textSendFailed')}: ${e}`, true);
  }
  sendingText = false;
  renderDevices();
}

/** Panodaki metni kutuya ekler; uzun metinler kutunun sınırında kesilir. */
async function pasteIntoText() {
  const box = $('text-input');
  let text;
  try {
    text = await invoke('read_clipboard');
  } catch (e) {
    toast(String(e), true);
    return;
  }
  if (!text) {
    toast(t('clipboardEmpty'));
    return;
  }
  const limit = Number(box.maxLength) || 20000;
  const joined = box.value.trim() ? `${box.value}\n${text}` : text;
  box.value = joined.slice(0, limit);
  box.focus();
  renderDevices();
}

// ---------- Settings ----------
async function loadSettings() {
  const s = await invoke('get_settings');
  lang = s.language || 'en';
  $('s-name').value = s.deviceName;
  $('s-lang').value = lang;
  $('s-dir').value = s.downloadDir;
  $('s-autostart').checked = s.autostart;
  $('s-ask').checked = s.askBeforeAccept;
  $('s-explorer').checked = s.explorerMenu;
  $('s-datadir').textContent = s.dataDir;
  $('s-version').textContent = s.version;
  $('me').textContent = `${s.deviceName} · ${t('thisComputer')}`;
  renderStatic(s.staticAddresses);
  applyLanguage();
}
function renderStatic(list) {
  const ul = $('static-list');
  ul.innerHTML = '';
  for (const a of list) {
    const li = document.createElement('li');
    li.textContent = a;
    const b = document.createElement('button');
    b.className = 'danger';
    b.textContent = '×';
    b.title = t('remove');
    b.addEventListener('click', async () => {
      const s = await invoke('remove_static_address', { address: a });
      renderStatic(s.staticAddresses);
      refresh();
    });
    li.appendChild(b);
    ul.appendChild(li);
  }
}

function escapeHtml(s) {
  return String(s).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}

// ---------- Firewall ----------
function showFirewall(fw) {
  $('fw-banner').classList.toggle('hidden', fw.allowed);
  // Ortak (Public) ağda izin kuralı işe yaramaz: uygulama bilinçli olarak orada dinlemez.
  $('fw-detail').textContent = fw.allowed ? '' : fw.publicNetwork ? t('fwPublic') : `(${fw.detail})`;
  $('fw-fix').classList.toggle('hidden', !!fw.publicNetwork);
}

async function checkFirewall() {
  try {
    showFirewall(await invoke('firewall_status'));
  } catch (e) {
    // Durum okunamıyorsa kullanıcıyı yanıltma; bandı gizli bırak.
    $('fw-banner').classList.add('hidden');
    $('fw-fix').classList.remove('hidden');
  }
}

// İlk kontrol, Windows'un kendi izin penceresi hâlâ açıkken yapılıp "izinsiz" görebilir;
// kullanıcı o pencerede izin verip geri döndüğünde band görünürse yeniden kontrol et.
window.addEventListener('focus', () => {
  if (!$('fw-banner').classList.contains('hidden')) checkFirewall();
});

// ---------- Start ----------
async function main() {
  await ready();
  $('open-folder').addEventListener('click', () => invoke('open_download_dir_cmd'));
  $('pick').addEventListener('click', pickFiles);
  $('clear').addEventListener('click', () => { selected = []; renderSelected(); });
  $('text-paste').addEventListener('click', pasteIntoText);
  $('text-input').addEventListener('input', renderDevices);

  const drop = $('drop');
  await listen('tauri://drag-enter', () => drop.classList.add('over'));
  await listen('tauri://drag-leave', () => drop.classList.remove('over'));
  await listen('tauri://drag-drop', (e) => {
    drop.classList.remove('over');
    addDropped(e.payload.paths || []);
  });

  $('settings-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    try {
      const s = await invoke('set_settings', {
        deviceName: $('s-name').value,
        downloadDir: $('s-dir').value,
        autostart: $('s-autostart').checked,
        askBeforeAccept: $('s-ask').checked,
        explorerMenu: $('s-explorer').checked,
      });
      $('me').textContent = `${s.deviceName} · ${t('thisComputer')}`;
      $('s-status').textContent = t('saved');
      setTimeout(() => { $('s-status').textContent = ''; }, 2000);
    } catch (e) {
      toast(`${t('couldNotSave')}: ${e}`, true);
    }
  });
  // Dil hemen uygulanır (kaydet düğmesi gerekmez); tepsi menüsü ve band da yenilenir.
  $('s-lang').addEventListener('change', async (ev) => {
    const next = ev.target.value;
    if (next === lang) return;
    try {
      const s = await invoke('set_settings', { language: next });
      lang = s.language || 'en';
      $('me').textContent = `${s.deviceName} · ${t('thisComputer')}`;
      applyLanguage();
    } catch (e) {
      toast(`${t('couldNotSave')}: ${e}`, true);
      ev.target.value = lang;
    }
  });
  $('s-dir-pick').addEventListener('click', async () => {
    const dir = await invoke('choose_download_dir');
    if (dir) $('s-dir').value = dir;
  });
  $('static-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    try {
      const s = await invoke('add_static_address', { address: $('static-input').value });
      $('static-input').value = '';
      renderStatic(s.staticAddresses);
      refresh();
    } catch (e) {
      toast(String(e), true);
    }
  });

  await listen('devices-changed', () => {
    clearTimeout(refreshTimer);
    refreshTimer = setTimeout(refresh, 400);
  });
  await listen('send-progress', (e) => onSendProgress(e.payload));
  await listen('send-done', (e) => onSendDone(e));
  // Pencere gönderim sürerken kapatılıp açıldıysa gösterge kaldığı yerden devam eder.
  const running = await invoke('current_send');
  if (running) {
    sending = true;
    showProgress('sending', { id: running.deviceId, name: running.name });
    if (running.totalSize) onSendProgress(running);
  }
  // Gezgin'den (sağ tık menüsü, "Gönder") ya da tepsi menüsünden gelen dosyalar seçime eklenir.
  // Dinleyici kaydedildikten sonra açılışta bekletilenler alınır; ikisi aynı dosyayı verirse
  // addPaths tekrarı atar.
  await listen('share-paths', (e) => {
    addPaths(e.payload || []);
    window.ui.showTab('send');
  });
  addPaths(await invoke('take_initial_paths'));
  await listen('language-changed', async () => {
    const s = await invoke('get_settings');
    lang = s.language || 'en';
    $('me').textContent = `${s.deviceName} · ${t('thisComputer')}`;
    applyLanguage();
  });
  await listen('update-progress', (e) => {
    const fraction = Number(e.payload);
    const pct = Math.max(0, Math.min(100, Math.round(fraction * 100)));
    $('update-fill').style.width = pct + '%';
    $('update-install').textContent = t('downloadingUpdate').replace('{p}', pct);
  });
  $('s-update-check').addEventListener('click', () => checkForUpdate(false));
  $('update-install').addEventListener('click', installUpdate);
  $('update-later').addEventListener('click', () => {
    pendingUpdate = null;
    renderUpdateNotice();
  });
  // Açılışta günde bir kez sessiz kontrol; yeni sürüm varsa üstte bildirim görünür.
  const lastCheck = Number(localStorage.getItem('lastUpdateCheck') || 0);
  if (Date.now() - lastCheck > 24 * 60 * 60 * 1000) {
    localStorage.setItem('lastUpdateCheck', String(Date.now()));
    checkForUpdate(true);
  }

  const tab = await invoke('take_initial_tab');
  window.ui.showTab(tab || 'send');
  await invoke('set_announce', { on: true });
  await loadSettings();
  checkFirewall();
  $('fw-fix').addEventListener('click', async () => {
    const button = $('fw-fix');
    button.disabled = true;
    button.textContent = t('fwWaiting');
    try {
      const fw = await invoke('firewall_fix');
      showFirewall(fw);
      if (fw.allowed) toast(t('fwAllowed'));
    } catch (e) {
      toast(String(e), true);
    } finally {
      button.disabled = false;
      button.textContent = t('fwFix');
    }
  });
  await refresh();
}

main().catch((e) => {
  const el = $('toast');
  el.textContent = `${e}`;
  el.className = 'toast err';
});
