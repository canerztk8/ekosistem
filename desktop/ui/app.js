// Ekosistem ana penceresi. Tauri API'si window.__TAURI__ üzerinden (withGlobalTauri) kullanılır.

const $ = (id) => document.getElementById(id);
let tauri = null;
let devices = [];
let selected = [];
let sending = false;
let refreshTimer = null;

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

function toast(message, isError = false) {
  const el = $('toast');
  el.textContent = message;
  el.className = `toast${isError ? ' err' : ''}`;
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => el.classList.add('hidden'), isError ? 6000 : 3000);
}

function platformLabel(p) {
  return p === 'android' ? 'Android' : p === 'windows' ? 'Windows' : p || 'Cihaz';
}

// ---------- Sekmeler ----------
window.ui = {
  showTab(tab) {
    document.querySelectorAll('.tab').forEach((b) => b.classList.toggle('active', b.dataset.tab === tab));
    document.querySelectorAll('.panel').forEach((p) => p.classList.toggle('active', p.id === `tab-${tab}`));
    if (tab === 'devices') refresh();
  },
};
document.querySelectorAll('.tab').forEach((b) => b.addEventListener('click', () => window.ui.showTab(b.dataset.tab)));

// ---------- Cihaz listesi ----------
async function refresh() {
  try {
    devices = await invoke('list_devices');
    renderDevices();
  } catch (e) {
    toast(`Cihazlar listelenemedi: ${e}`, true);
  }
}

function deviceCard(d, mode) {
  const el = document.createElement('div');
  el.className = `device${d.online ? ' online' : ''}`;
  const info = document.createElement('div');
  info.className = 'info';
  info.innerHTML = `<div class="name">${escapeHtml(d.name)}<span class="badge${d.paired ? ' ok' : ''}">${d.paired ? 'Eşleşmiş' : 'Yeni'}</span></div>
    <div class="meta">${platformLabel(d.platform)} · ${d.online ? 'çevrimiçi' : 'çevrimdışı'}${d.addr ? ' · ' + escapeHtml(d.addr) : ''}</div>`;
  el.appendChild(info);

  if (mode === 'send') {
    const btn = document.createElement('button');
    btn.className = 'primary';
    btn.textContent = 'Gönder';
    btn.disabled = !d.paired || !d.online || selected.length === 0 || sending;
    btn.addEventListener('click', () => send(d));
    el.appendChild(btn);
  } else {
    if (d.paired) {
      const btn = document.createElement('button');
      btn.className = 'primary';
      btn.textContent = 'Gönder';
      btn.disabled = !d.online || selected.length === 0 || sending;
      btn.addEventListener('click', () => send(d));
      el.appendChild(btn);
      const un = document.createElement('button');
      un.className = 'danger';
      un.textContent = 'Eşleşmeyi kaldır';
      un.addEventListener('click', () => unpair(d));
      el.appendChild(un);
    } else {
      const btn = document.createElement('button');
      btn.className = 'primary';
      btn.textContent = 'Eşleş';
      btn.disabled = !d.online;
      btn.addEventListener('click', () => pair(d));
      el.appendChild(btn);
    }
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
      empty.textContent = 'Henüz cihaz bulunamadı. Karşı cihazda uygulamayı açın.';
      box.appendChild(empty);
      continue;
    }
    for (const d of devices) box.appendChild(deviceCard(d, mode));
  }
}

// ---------- Dosya seçimi ----------
function addPaths(paths) {
  for (const p of paths) if (!selected.includes(p)) selected.push(p);
  renderSelected();
}
function renderSelected() {
  const box = $('selected');
  box.classList.toggle('hidden', selected.length === 0);
  $('selected-count').textContent = `${selected.length} dosya seçildi`;
  const list = $('selected-list');
  list.innerHTML = '';
  for (const p of selected) {
    const li = document.createElement('li');
    li.textContent = p.split(/[\\/]/).pop();
    list.appendChild(li);
  }
  renderDevices();
}
async function pickFiles() {
  const paths = await invoke('choose_files');
  if (paths && paths.length) addPaths(paths);
}

// ---------- Eşleşme ----------
function askPin(title, text) {
  return new Promise((resolve) => {
    const modal = $('modal');
    $('modal-title').textContent = title;
    $('modal-text').textContent = text;
    const input = $('modal-input');
    input.value = '';
    $('modal-error').textContent = '';
    modal.classList.remove('hidden');
    input.focus();
    const done = (value) => {
      modal.classList.add('hidden');
      $('modal-ok').onclick = null;
      $('modal-cancel').onclick = null;
      input.onkeydown = null;
      resolve(value);
    };
    $('modal-ok').onclick = () => {
      const v = input.value.trim();
      if (/^\d{6}$/.test(v)) done(v);
      else $('modal-error').textContent = 'Altı basamaklı kodu girin.';
    };
    $('modal-cancel').onclick = () => done(null);
    input.onkeydown = (e) => {
      if (e.key === 'Enter') $('modal-ok').click();
      if (e.key === 'Escape') done(null);
    };
  });
}

async function pair(d) {
  try {
    await invoke('start_pair', { deviceId: d.id });
    const pin = await askPin('Eşleşme kodu', `${d.name} ekranında görünen altı basamaklı kodu girin.`);
    if (!pin) return;
    await invoke('complete_pair', { deviceId: d.id, pin });
    toast(`${d.name} ile eşleşildi`);
  } catch (e) {
    toast(`Eşleşme başarısız: ${e}`, true);
  }
  refresh();
}

async function unpair(d) {
  if (!confirm(`${d.name} ile eşleşme kaldırınsın mı?`)) return;
  try {
    await invoke('unpair', { deviceId: d.id });
    toast('Eşleşme kaldırıldı');
  } catch (e) {
    toast(String(e), true);
  }
  refresh();
}

// ---------- Gönderme ----------
async function send(d) {
  if (!selected.length || sending) return;
  sending = true;
  renderDevices();
  const progress = $('progress');
  progress.classList.remove('hidden');
  $('progress-title').textContent = `${d.name} dosyaya gönderiliyor…`;
  $('progress-fill').style.width = '0%';
  $('progress-pct').textContent = '';
  try {
    await invoke('send_files', { deviceId: d.id, paths: selected });
  } catch (e) {
    sending = false;
    progress.classList.add('hidden');
    toast(`Gönderilemedi: ${e}`, true);
    renderDevices();
  }
}

// ---------- Ayarlar ----------
async function loadSettings() {
  const s = await invoke('get_settings');
  $('s-name').value = s.deviceName;
  $('s-dir').value = s.downloadDir;
  $('s-autostart').checked = s.autostart;
  $('s-ask').checked = s.askBeforeAccept;
  $('s-datadir').textContent = s.dataDir;
  $('s-version').textContent = s.version;
  $('me').textContent = `${s.deviceName} · bu bilgisayar`;
  renderStatic(s.staticAddresses);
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

// ---------- Güvenlik duvarı ----------
function showFirewall(fw) {
  $('fw-banner').classList.toggle('hidden', fw.allowed);
  $('fw-detail').textContent = fw.allowed ? '' : `(${fw.detail})`;
}

async function checkFirewall() {
  try {
    showFirewall(await invoke('firewall_status'));
  } catch (e) {
    // Durum okunamıyorsa kullanıcıyı yanıltma; bandı gizli bırak.
    $('fw-banner').classList.add('hidden');
  }
}

// İlk kontrol, Windows'un kendi izin penceresi hâlâ açıkken yapılıp "izinsiz" görebilir;
// kullanıcı o pencerede izin verip geri döndüğünde band görünürse yeniden kontrol et.
window.addEventListener('focus', () => {
  if (!$('fw-banner').classList.contains('hidden')) checkFirewall();
});

// ---------- Başlat ----------
async function main() {
  await ready();
  $('open-folder').addEventListener('click', () => invoke('open_download_dir_cmd'));
  $('pick').addEventListener('click', pickFiles);
  $('clear').addEventListener('click', () => { selected = []; renderSelected(); });

  const drop = $('drop');
  await listen('tauri://drag-enter', () => drop.classList.add('over'));
  await listen('tauri://drag-leave', () => drop.classList.remove('over'));
  await listen('tauri://drag-drop', (e) => {
    drop.classList.remove('over');
    addPaths(e.payload.paths || []);
  });

  $('settings-form').addEventListener('submit', async (ev) => {
    ev.preventDefault();
    try {
      const s = await invoke('set_settings', {
        deviceName: $('s-name').value,
        downloadDir: $('s-dir').value,
        autostart: $('s-autostart').checked,
        askBeforeAccept: $('s-ask').checked,
      });
      $('me').textContent = `${s.deviceName} · bu bilgisayar`;
      $('s-status').textContent = 'Kaydedildi';
      setTimeout(() => { $('s-status').textContent = ''; }, 2000);
    } catch (e) {
      toast(`Kaydedilemedi: ${e}`, true);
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
  await listen('send-progress', (e) => {
    const p = e.payload;
    const pct = p.totalSize ? Math.round((p.totalSent / p.totalSize) * 100) : 0;
    $('progress-fill').style.width = `${pct}%`;
    $('progress-pct').textContent = `${pct}% · ${formatBytes(p.totalSent)} / ${formatBytes(p.totalSize)}`;
    $('progress-title').textContent = `${p.fileName} (${p.fileIndex + 1}/${p.fileCount})`;
  });
  await listen('send-done', (e) => {
    sending = false;
    $('progress').classList.add('hidden');
    if (e.payload.ok) {
      selected = [];
      renderSelected();
    }
    renderDevices();
  });

  const tab = await invoke('take_initial_tab');
  window.ui.showTab(tab || 'send');
  await invoke('set_announce', { on: true });
  await loadSettings();
  checkFirewall();
  $('fw-fix').addEventListener('click', async () => {
    const button = $('fw-fix');
    button.disabled = true;
    button.textContent = 'Onay bekleniyor…';
    try {
      const fw = await invoke('firewall_fix');
      showFirewall(fw);
      if (fw.allowed) toast('Güvenlik duvarı izni eklendi');
    } catch (e) {
      toast(String(e), true);
    } finally {
      button.disabled = false;
      button.textContent = 'İzin ver';
    }
  });
  await refresh();
}

main().catch((e) => {
  const el = $('toast');
  el.textContent = `Başlatılamadı: ${e}`;
  el.className = 'toast err';
});
