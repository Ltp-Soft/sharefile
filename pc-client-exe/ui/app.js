const invoke = window.__TAURI__.core.invoke;
const listen = window.__TAURI__.event.listen;

const els = {
  statusBadge: document.getElementById('statusBadge'),
  serverUrl: document.getElementById('serverUrl'),
  deviceId: document.getElementById('deviceId'),
  deviceName: document.getElementById('deviceName'),
  pinInput: document.getElementById('pinInput'),
  authMsg: document.getElementById('authMsg'),
  sandboxDir: document.getElementById('sandboxDir'),
  pollInterval: document.getElementById('pollInterval'),
  chkContextMenu: document.getElementById('chkContextMenu'),
  chkAutoStart: document.getElementById('chkAutoStart'),
  logsBox: document.getElementById('logsBox'),
};

function renderConfig(cfg) {
  els.serverUrl.value = cfg.server_url || 'https://void.ltp-soft.com';
  els.deviceId.value = cfg.device_id || '';
  els.deviceName.value = cfg.device_name || '';
  els.sandboxDir.value = cfg.sandbox_dir || '';
  els.pollInterval.value = cfg.poll_interval_secs || 15;
  els.chkContextMenu.checked = Boolean(cfg.context_menu_enabled);
  els.chkAutoStart.checked = Boolean(cfg.auto_start);

  if (cfg.jwt) {
    els.statusBadge.textContent = `Connected: ${cfg.device_name}`;
    els.statusBadge.className = 'badge badge-ok';
  } else {
    els.statusBadge.textContent = 'Chưa kết nối';
    els.statusBadge.className = 'badge badge-warn';
  }
}

async function refreshAll() {
  const [cfg, logs] = await Promise.all([invoke('get_config'), invoke('get_sync_logs')]);
  renderConfig(cfg);
  els.logsBox.textContent = logs.join('\n') || 'Ready.';
}

document.getElementById('btnRegister').addEventListener('click', async () => {
  els.authMsg.textContent = 'Đang xác thực...';
  try {
    const cfg = await invoke('register_device', {
      serverUrl: els.serverUrl.value,
      pin: els.pinInput.value,
      deviceId: els.deviceId.value,
      deviceName: els.deviceName.value,
    });
    els.pinInput.value = '';
    els.authMsg.textContent = 'Đã cấp JWT thành công!';
    renderConfig(cfg);
    refreshAll();
  } catch (err) {
    els.authMsg.textContent = String(err);
  }
});

document.getElementById('btnSaveSettings').addEventListener('click', async () => {
  try {
    const cfg = await invoke('save_settings', {
      serverUrl: els.serverUrl.value,
      deviceName: els.deviceName.value,
      sandboxDir: els.sandboxDir.value,
      pollIntervalSecs: Number(els.pollInterval.value || 15),
    });
    renderConfig(cfg);
    refreshAll();
  } catch (err) {
    alert(String(err));
  }
});

document.getElementById('btnBrowseSandbox').addEventListener('click', async () => {
  const picked = await invoke('pick_sandbox_folder');
  if (picked) {
    els.sandboxDir.value = picked;
    refreshAll();
  }
});

document.getElementById('btnOpenSandbox').addEventListener('click', async () => {
  await invoke('open_sandbox_folder');
});

els.chkContextMenu.addEventListener('change', async (e) => {
  try {
    await invoke('toggle_context_menu', { enabled: e.target.checked });
    refreshAll();
  } catch (err) {
    alert(String(err));
    e.target.checked = !e.target.checked;
  }
});

els.chkAutoStart.addEventListener('change', async (e) => {
  try {
    await invoke('toggle_auto_start', { enabled: e.target.checked });
    refreshAll();
  } catch (err) {
    alert(String(err));
    e.target.checked = !e.target.checked;
  }
});

document.getElementById('btnSyncNow').addEventListener('click', async () => {
  try {
    await invoke('trigger_sync_now');
    refreshAll();
  } catch (err) {
    alert(String(err));
  }
});

document.getElementById('btnUploadFile').addEventListener('click', async () => {
  try {
    await invoke('pick_and_upload_file');
    refreshAll();
  } catch (err) {
    alert(String(err));
  }
});

listen('voidsync://updated', () => {
  refreshAll();
});

refreshAll();
