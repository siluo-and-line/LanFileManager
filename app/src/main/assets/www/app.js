/* 局域网文件管理 - 网页端逻辑（无依赖） */
(() => {
  'use strict';

  const $ = id => document.getElementById(id);
  const state = {
    cwd: '',
    parent: '',
    roots: [],
    items: [],
    selected: new Set(),
    selectMode: false,
    showHidden: false,
    sort: 'name',
    asc: true,
    search: { active: false, q: '', root: '', items: [], truncated: false, total: 0 },
    meshEnabled: false,
    self: null,
    peers: [],
    // 当前正在统一界面中查看的设备：null 表示入口本机，字符串表示组网内的目标设备 id
    deviceId: null,
  };
  let searchSeq = 0;
  let searchTimer = 0;
  let searchAbort = null;

  const IMG = ['jpg', 'jpeg', 'png', 'gif', 'webp', 'bmp', 'svg', 'ico', 'heic', 'avif'];
  const VIDEO = ['mp4', 'm4v', 'webm', 'mkv', 'mov', '3gp', 'ogv', 'ts'];
  const AUDIO = ['mp3', 'wav', 'ogg', 'flac', 'm4a', 'aac', 'opus', 'ape'];
  const TEXT = ['txt', 'md', 'log', 'json', 'xml', 'csv', 'ini', 'conf', 'cfg', 'yml', 'yaml',
    'js', 'ts', 'css', 'html', 'htm', 'java', 'kt', 'gradle', 'properties', 'py', 'c', 'cpp', 'h',
    'sh', 'bat', 'ps1', 'sql', 'srt', 'ass', 'vtt', 'gitignore'];

  const extOf = name => {
    const n = String(name || '').toLowerCase();
    const i = n.lastIndexOf('.');
    return i > 0 ? n.slice(i + 1) : '';
  };

  function iconFor(item) {
    if (item.dir) return '📁';
    const e = extOf(item.name);
    if (IMG.includes(e)) return '🖼️';
    if (VIDEO.includes(e)) return '🎬';
    if (AUDIO.includes(e)) return '🎵';
    if (['zip', 'rar', '7z', 'tar', 'gz', 'bz2', 'xz'].includes(e)) return '📦';
    if (['apk', 'apks', 'xapk'].includes(e)) return '🤖';
    if (TEXT.includes(e)) return '📄';
    if (['pdf', 'doc', 'docx', 'xls', 'xlsx', 'ppt', 'pptx'].includes(e)) return '📑';
    return '📎';
  }

  function esc(s) {
    return String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  }

  function fmtSize(n) {
    n = Number(n) || 0;
    if (n < 1024) return n + ' B';
    const units = ['KB', 'MB', 'GB', 'TB'];
    let v = n;
    let i = -1;
    do { v /= 1024; i++; } while (v >= 1024 && i < units.length - 1);
    return (v >= 100 ? v.toFixed(0) : v.toFixed(1)) + ' ' + units[i];
  }

  function fmtTime(ms) {
    if (!ms) return '-';
    const d = new Date(ms);
    const p = x => String(x).padStart(2, '0');
    return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
  }

  let toastTimer = 0;
  function toast(msg, ok = true) {
    const t = $('toast');
    t.textContent = msg;
    t.className = 'toast show' + (ok ? '' : ' err');
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { t.className = 'toast'; }, 2800);
  }

  /**
   * 把组网内其他设备的 /api/xxx 地址改写到入口设备的同源代理 /api/peer/<id>/xxx，
   * 这样客户端始终停留在同一个页面、同一个地址，不需要跳转，也不需要再次登录。
   */
  function apiPathFor(deviceId, path) {
    if (!deviceId || typeof path !== 'string') return path;
    if (!path.startsWith('/api/')) return path;
    if (path.startsWith('/api/peers') || path.startsWith('/api/peer/')) return path;
    return '/api/peer/' + encodeURIComponent(deviceId) + '/' + path.slice(5);
  }

  function apiPath(path) {
    return apiPathFor(state.deviceId, path);
  }

  async function apiOn(deviceId, path, opts) {
    let r;
    try {
      r = await fetch(apiPathFor(deviceId, path), opts);
    } catch (e) {
      if (e && e.name === 'AbortError') throw e;
      throw new Error('网络连接失败');
    }
    let data = null;
    try { data = await r.json(); } catch (e) { /* ignore */ }
    if (!r.ok) throw new Error((data && data.error) || ('请求失败：' + r.status));
    return data;
  }

  function api(path, opts) {
    return apiOn(state.deviceId, path, opts);
  }

  const post = path => api(path, { method: 'POST' });

  // ------------------------------------------------------------ 信息 / 存储

  async function loadInfo() {
    const info = await api('/api/info');
    state.roots = info.roots || [];
    $('devName').textContent = info.device || '';
    const st = info.storage || {};
    const total = Number(st.total) || 0;
    const free = Number(st.free) || 0;
    const used = Math.max(0, total - free);
    const pct = total ? Math.min(100, Math.round(used * 1000 / total) / 10) : 0;
    $('storage').innerHTML = `已用 ${fmtSize(used)} / ${fmtSize(total)}<span class="sbar"><i style="width:${pct}%"></i></span>`;
    // 设备电量：显示在容量左边（电量过低变红，充电时绿色 + ⚡）
    const bat = info.battery || {};
    const lvl = Number(bat.level);
    const batEl = $('battery');
    if (Number.isFinite(lvl) && lvl >= 0) {
      const p = Math.max(0, Math.min(100, Math.round(lvl)));
      batEl.classList.remove('hidden');
      batEl.classList.toggle('charging', !!bat.charging);
      $('battText').textContent = (bat.charging ? '⚡' : '') + p + '%';
      const fill = $('battFill');
      fill.style.width = p + '%';
      fill.className = p <= 15 ? 'low' : (p <= 35 ? 'mid' : '');
      batEl.title = '设备电量 ' + p + '%' + (bat.charging ? '（充电中）' : '');
    } else {
      batEl.classList.add('hidden');
    }
  }

  // ------------------------------------------------------------ 局域网多设备组网

  function activePeer() {
    return state.deviceId ? (state.peers.find(p => p.id === state.deviceId) || null) : null;
  }

  function currentDeviceName() {
    const p = activePeer();
    if (p) return p.name;
    return state.self && state.self.name ? state.self.name + '（本机）' : '本机';
  }

  function applyPeersData(d) {
    state.meshEnabled = !!(d && d.enabled);
    state.self = (d && d.self) || null;
    state.peers = (d && Array.isArray(d.peers)) ? d.peers : [];
    // 当前正在使用的组网设备离线时自动回到本机
    if (state.deviceId && !activePeer()) {
      const old = state.deviceId;
      state.deviceId = null;
      toast('当前设备已离线，已返回本机', false);
      setTimeout(() => {
        if (state.deviceId) return;
        loadInfo().catch(() => {});
        load('');
      }, 0);
    }
    const btn = $('meshSwitch');
    if (btn) {
      if (state.meshEnabled) {
        btn.classList.remove('hidden');
        const p = activePeer();
        if (p) {
          btn.textContent = `🖥️ ${p.name} ▾`;
          btn.title = `当前正在同一个页面里使用 ${p.name}（无需跳转或密码），点击切换设备`;
        } else {
          btn.textContent = `🌐 组网 · ${state.peers.length + 1} 台 ▾`;
          btn.title = state.peers.length
            ? `已组网 ${state.peers.length + 1} 台设备，点击在当前页面直接进入其他设备`
            : '已开启组网，等待同一局域网内其他设备加入';
        }
      } else {
        btn.classList.add('hidden');
      }
    }
  }

  async function loadPeers() {
    try {
      const d = await api('/api/peers');
      applyPeersData(d);
    } catch (e) { /* 组网接口异常不影响文件管理 */ }
  }

  /**
   * 在同一个客户端页面内直接进入组网设备：只切换数据源，不跳转 URL、不刷新页面，
   * 目标设备上的接口由入口设备反向代理，访问密码只需在入口设备输入一次。
   */
  async function enterDevice(deviceId) {
    const target = deviceId || null;
    if (target === state.deviceId) return;
    if (target && !state.peers.some(p => p.id === target)) {
      toast('该设备已离线', false);
      return;
    }
    const old = state.deviceId;
    state.deviceId = target;
    state.selected.clear();
    state.selectMode = false;
    try {
      await loadInfo();
      await load('');
      toast(target ? `已进入 ${currentDeviceName()}` : '已返回本机');
      loadPeers();
    } catch (e) {
      state.deviceId = old;
      toast('无法进入设备：' + ((e && e.message) || '连接失败'), false);
      try { await loadInfo(); await load(''); } catch (_) { /* ignore */ }
    }
  }

  /** 打开设备列表：在当前页面直接进入目标设备。 */
  function openPeersSheet(title, note) {
    $('sheetTitle').textContent = title || '局域网组网设备';
    const box = $('sheetList');
    box.innerHTML = '';
    if (note) {
      const n = document.createElement('div');
      n.className = 'sheet-note';
      n.textContent = note;
      box.appendChild(n);
    }
    if (state.self) {
      const localActive = !state.deviceId;
      const b = document.createElement('button');
      b.className = 'peer-item' + (localActive ? ' self current' : '');
      b.innerHTML = `<span class="p-ic">📱</span><span class="p-meta"><span class="p-name">${esc(state.self.name)}（本机）</span><span class="p-sub">${localActive ? '当前设备' : '入口本机'} · ${esc(state.self.ip)}:${state.self.port}</span></span><span class="p-tag">${localActive ? '当前' : '进入'}</span>`;
      b.onclick = () => {
        $('sheet').classList.add('hidden');
        if (!localActive) enterDevice(null);
      };
      box.appendChild(b);
    }
    state.peers.forEach(p => {
      const on = state.deviceId === p.id;
      const b = document.createElement('button');
      b.className = 'peer-item' + (on ? ' self current' : '');
      b.innerHTML = `<span class="p-ic">🖥️</span><span class="p-meta"><span class="p-name">${esc(p.name)}</span><span class="p-sub">${esc(p.ip)}:${p.port}${p.version ? ' · v' + esc(p.version) : ''}</span></span><span class="p-tag">${on ? '当前' : '进入'}</span>`;
      b.onclick = () => {
        $('sheet').classList.add('hidden');
        if (!on) enterDevice(p.id);
      };
      box.appendChild(b);
    });
    if (!state.peers.length) {
      const n = document.createElement('div');
      n.className = 'sheet-note';
      n.textContent = '暂未发现其他开启组网的设备。请确认其他设备已开启「局域网多设备组网模式」、已启动服务，并连接同一个 Wi-Fi / 热点。';
      box.appendChild(n);
    }
    $('sheet').classList.remove('hidden');
  }

  async function openMeshSwitchSheet() {
    try {
      const d = await api('/api/peers');
      applyPeersData(d);
    } catch (e) {
      toast(e.message, false);
      return;
    }
    if (!state.meshEnabled) {
      toast('当前未开启局域网多设备组网模式', false);
      return;
    }
    openPeersSheet('局域网组网设备 · 直接进入', '点击设备即可在当前页面直接管理它的文件，像在同一台设备里一样：不跳转页面、不刷新，也不需要再输入对方密码。');
  }

  // ------------------------------------------------------------ 路径 / 面包屑

  function rootFor(path) {
    let best = null;
    for (const r of state.roots) {
      if (path === r.path || path.startsWith(r.path + '/')) {
        if (!best || r.path.length > best.path.length) best = r;
      }
    }
    return best;
  }

  function crumbsFor(path) {
    const segs = [];
    const root = rootFor(path);
    if (root) {
      segs.push({ label: root.name, path: root.path });
      const rest = path.slice(root.path.length).split('/').filter(Boolean);
      let cur = root.path;
      for (const s of rest) {
        cur += '/' + s;
        segs.push({ label: s, path: cur });
      }
    } else {
      segs.push({ label: path || '/', path: path });
    }
    return segs;
  }

  function renderCrumbs() {
    const box = $('crumbs');
    box.innerHTML = '';
    const segs = crumbsFor(state.cwd);
    segs.forEach((s, i) => {
      if (i > 0) {
        const sep = document.createElement('span');
        sep.className = 'sep';
        sep.textContent = '/';
        box.appendChild(sep);
      }
      const b = document.createElement('button');
      b.className = 'crumb' + (i === segs.length - 1 ? ' cur' : '');
      b.textContent = s.label;
      b.title = s.path;
      b.onclick = () => { if (s.path !== state.cwd) load(s.path); };
      box.appendChild(b);
    });
    // 滚动到最右侧（当前目录）
    requestAnimationFrame(() => { box.scrollLeft = box.scrollWidth; });
  }

  // ------------------------------------------------------------ 列表

  function exitSearch() {
    searchSeq++;
    clearTimeout(searchTimer);
    if (searchAbort) {
      try { searchAbort.abort(); } catch (e) { /* ignore */ }
      searchAbort = null;
    }
    state.search = { active: false, q: '', root: '', items: [], truncated: false, total: 0 };
    const b = $('searchBanner');
    if (b) { b.classList.add('hidden'); b.innerHTML = ''; }
    const c = $('btnSearchClear');
    if (c) c.classList.add('hidden');
    const s = $('btnSearch');
    if (s) s.classList.remove('on');
  }

  function sourceItems() {
    return state.search.active ? state.search.items : state.items;
  }

  async function doSearch() {
    const q = $('searchInput').value.trim();
    if (!q) {
      toast('请输入搜索关键词', false);
      $('searchInput').focus();
      return;
    }
    clearTimeout(searchTimer);
    if (searchAbort) {
      try { searchAbort.abort(); } catch (e) { /* ignore */ }
    }
    const ctrl = new AbortController();
    searchAbort = ctrl;
    const seq = ++searchSeq;
    $('btnSearch').disabled = true;
    try {
      const data = await api(`/api/search?path=${encodeURIComponent(state.cwd)}&q=${encodeURIComponent(q)}&hidden=${state.showHidden ? 1 : 0}`, { signal: ctrl.signal });
      if (seq !== searchSeq) return;
      state.search = {
        active: true,
        q: data.q || q,
        root: data.root || state.cwd,
        items: data.items || [],
        truncated: !!data.truncated,
        total: Number(data.total) || 0,
      };
      state.selected.clear();
      $('btnSearch').classList.add('on');
      $('btnSearchClear').classList.remove('hidden');
      const b = $('searchBanner');
      b.classList.remove('hidden');
      b.innerHTML = `搜索 <b>“${esc(state.search.q)}”</b>：找到 ${state.search.total} 项`
        + (state.search.truncated ? `（显示前 ${state.search.items.length} 项 / 已达扫描上限）` : '')
        + ` <span>· 范围：${esc(state.cwd)} 及子文件夹</span>`;
      render();
      updateSelbar();
    } catch (e) {
      if (e && e.name === 'AbortError') return;
      if (seq === searchSeq) toast(e.message, false);
    } finally {
      if (seq === searchSeq) {
        searchAbort = null;
        $('btnSearch').disabled = false;
      }
    }
  }

  function reloadView() {
    if (state.search.active) doSearch();
    else load(state.cwd);
  }

  async function load(path) {
    exitSearch();
    $('searchInput').value = '';
    let url = '/api/list';
    if (path) url += '?path=' + encodeURIComponent(path);
    try {
      const data = await api(url);
      state.cwd = data.path || '';
      state.parent = data.parent || '';
      state.items = data.items || [];
      state.selected.clear();
      // 本机路径同步到地址栏 hash；查看组网其他设备时保持入口地址不变，避免刷新后把对方路径当成本机路径
      if (!state.deviceId) {
        try { history.replaceState(null, '', '#' + encodeURIComponent(state.cwd)); } catch (e) { /* ignore */ }
      }
      $('btnUp').disabled = !state.parent;
      renderCrumbs();
      render();
      updateSelbar();
    } catch (e) {
      toast(e.message, false);
    }
  }

  function visibleItems() {
    let q = sourceItems().slice();
    if (!state.search.active) q = q.filter(it => state.showHidden || !it.name.startsWith('.'));
    const dir = state.asc ? 1 : -1;
    q.sort((a, b) => {
      if (a.dir !== b.dir) return a.dir ? -1 : 1;
      let r = 0;
      if (state.sort === 'name') {
        r = a.name.localeCompare(b.name, 'zh-CN', { numeric: true, sensitivity: 'base' });
      } else if (state.sort === 'size') {
        r = (a.size || 0) - (b.size || 0);
      } else {
        r = (a.mtime || 0) - (b.mtime || 0);
      }
      if (r === 0) r = a.name.localeCompare(b.name, 'zh-CN');
      return r * dir;
    });
    return q;
  }

  function render() {
    const list = $('list');
    const q = visibleItems();
    if (!q.length) {
      list.innerHTML = state.search.active
        ? `<li class="empty">🔍 未找到匹配“${esc(state.search.q)}”的文件或文件夹</li>`
        : '<li class="empty">📭 这个文件夹是空的</li>';
      return;
    }
    list.innerHTML = q.map(it => {
      const checked = state.selected.has(it.path);
      let sub;
      if (state.search.active) {
        const rel = it.rel || it.name;
        const slash = rel.lastIndexOf('/');
        const relDir = slash > 0 ? rel.slice(0, slash) : '';
        sub = `${it.dir ? '文件夹' : fmtSize(it.size)} · 位置：${esc(relDir || '当前文件夹')} · ${fmtTime(it.mtime)}`;
      } else {
        sub = `${it.dir ? '文件夹' : fmtSize(it.size)} · ${fmtTime(it.mtime)}`;
      }
      return `<li class="row${checked ? ' checked' : ''}" data-path="${esc(it.path)}">
        ${state.selectMode ? `<span class="cb">${checked ? '✓' : ''}</span>` : ''}
        <span class="ic">${iconFor(it)}</span>
        <div class="meta">
          <div class="name">${esc(it.name)}</div>
          <div class="sub">${sub}</div>
        </div>
        ${state.selectMode ? '' : '<button class="more" title="更多操作">⋮</button>'}
      </li>`;
    }).join('');
  }

  function itemByPath(path) {
    return sourceItems().find(it => it.path === path) || null;
  }

  function updateSelbar() {
    const bar = $('selbar');
    if (state.selectMode) {
      bar.classList.remove('hidden');
      $('selCount').textContent = `已选 ${state.selected.size} 项`;
      $('btnSelect').classList.add('on');
    } else {
      bar.classList.add('hidden');
      $('btnSelect').classList.remove('on');
    }
  }

  // ------------------------------------------------------------ 对话框

  function askText(title, initial, onOk) {
    $('dlgTitle').textContent = title;
    const msg = $('dlgMsg');
    msg.style.display = 'none';
    msg.textContent = '';
    const input = $('dlgInput');
    input.style.display = 'block';
    input.value = initial || '';
    $('dlg').classList.remove('hidden');
    setTimeout(() => { try { input.focus(); input.select(); } catch (e) {} }, 30);
    const ok = () => {
      const v = input.value.trim();
      if (!v) { toast('名称不能为空', false); return; }
      $('dlg').classList.add('hidden');
      onOk(v);
    };
    $('dlgOk').onclick = ok;
    $('dlgCancel').onclick = () => $('dlg').classList.add('hidden');
    input.onkeydown = e => { if (e.key === 'Enter') ok(); };
  }

  function confirmBox(message, onOk) {
    $('dlgTitle').textContent = '请确认';
    const msg = $('dlgMsg');
    msg.style.display = 'block';
    msg.textContent = message;
    $('dlgInput').style.display = 'none';
    $('dlg').classList.remove('hidden');
    $('dlgOk').onclick = () => { $('dlg').classList.add('hidden'); onOk(); };
    $('dlgCancel').onclick = () => $('dlg').classList.add('hidden');
  }

  // ------------------------------------------------------------ 操作面板

  function openSheet(it) {
    $('sheetTitle').textContent = it.name;
    const box = $('sheetList');
    box.innerHTML = '';
    const actions = [];
    if (!it.dir) {
      actions.push({ label: '👁️ 在线预览', fn: () => openPreview(it) });
      actions.push({ label: '⬇️ 下载', fn: () => downloadItem(it) });
    } else {
      actions.push({ label: '🗜️ 下载压缩包 (.zip)', fn: () => downloadZip(it) });
    }
    actions.push({ label: '✏️ 重命名', fn: () => promptRename(it) });
    actions.push({ label: '📋 复制到…', fn: () => pickFolder(`复制「${it.name}」到…`, dst => transfer('copy', [it.path], dst)) });
    actions.push({ label: '📦 移动到…', fn: () => pickFolder(`移动「${it.name}」到…`, dst => transfer('move', [it.path], dst)) });
    actions.push({ label: '🗑️ 删除', danger: true, fn: () => promptDelete([it]) });
    actions.forEach(a => {
      const b = document.createElement('button');
      b.className = a.danger ? 'danger' : '';
      b.textContent = a.label;
      b.onclick = () => { $('sheet').classList.add('hidden'); a.fn(); };
      box.appendChild(b);
    });
    $('sheet').classList.remove('hidden');
  }

  function promptRename(it) {
    askText('重命名为', it.name, newName => {
      post(`/api/rename?path=${encodeURIComponent(it.path)}&name=${encodeURIComponent(newName)}`)
        .then(() => { toast('已重命名'); reloadView(); })
        .catch(e => toast(e.message, false));
    });
  }

  function promptDelete(items) {
    const names = items.map(i => `「${i.name}」`).join('、');
    const hasDir = items.some(i => i.dir);
    const msg = items.length === 1
      ? `确定删除${names}吗？${hasDir ? '\n文件夹内的所有内容会一并删除，' : ''}此操作不可恢复。`
      : `确定删除选中的 ${items.length} 项吗？${hasDir ? '\n文件夹内的所有内容会一并删除，' : ''}此操作不可恢复。`;
    confirmBox(msg, () => doDelete(items.map(i => i.path)));
  }

  async function doDelete(paths) {
    let ok = 0;
    let firstErr = '';
    for (const p of paths) {
      try {
        await post('/api/delete?path=' + encodeURIComponent(p));
        ok++;
      } catch (e) {
        if (!firstErr) firstErr = e.message;
      }
    }
    if (ok) toast(`已删除 ${ok} 项`);
    if (firstErr) toast(firstErr, false);
    reloadView();
    loadInfo().catch(() => {});
  }

  async function transfer(op, paths, dst) {
    let ok = 0;
    let firstErr = '';
    const target = dst && typeof dst === 'object' ? dst : { dir: dst, peerId: null, deviceName: '' };
    for (const p of paths) {
      try {
        let url = `/api/${op}?src=${encodeURIComponent(p)}&dstDir=${encodeURIComponent(target.dir)}`;
        if (target.peerId) url += `&dstPeer=${encodeURIComponent(target.peerId)}`;
        await post(url);
        ok++;
      } catch (e) {
        if (!firstErr) firstErr = e.message;
      }
    }
    if (ok) {
      const verb = op === 'move' ? '移动' : '复制';
      const toName = target.peerId && target.deviceName ? `到 ${target.deviceName}` : '';
      toast(`已${verb} ${ok} 项${toName}`);
    }
    if (firstErr) toast(firstErr, false);
    if (op === 'move') state.selected.clear();
    reloadView();
    loadInfo().catch(() => {});
  }

  // ------------------------------------------------------------ 下载 / 预览

  function downloadItem(it) {
    const a = document.createElement('a');
    a.href = apiPath('/api/download?path=' + encodeURIComponent(it.path));
    a.download = it.name;
    document.body.appendChild(a);
    a.click();
    a.remove();
  }

  // 文件夹：服务端边压缩边下载（浏览器原生下载，可在下载管理器中取消）
  function downloadZip(it) {
    toast('正在打包压缩并开始下载…');
    const a = document.createElement('a');
    a.href = apiPath('/api/download?zip=1&path=' + encodeURIComponent(it.path));
    a.download = it.name + '.zip';
    document.body.appendChild(a);
    a.click();
    a.remove();
  }

  function closeViewer() {
    const body = $('viewerBody');
    body.querySelectorAll('video,audio').forEach(m => { try { m.pause(); } catch (e) {} });
    body.innerHTML = '';
    $('viewer').classList.add('hidden');
  }

  async function openPreview(it) {
    const e = extOf(it.name);
    const viewUrl = apiPath('/api/view?path=' + encodeURIComponent(it.path));
    const body = $('viewerBody');
    body.innerHTML = '';
    $('viewerName').textContent = it.name;
    $('viewerDl').href = apiPath('/api/download?path=' + encodeURIComponent(it.path));
    $('viewerDl').setAttribute('download', it.name);
    $('viewer').classList.remove('hidden');

    if (IMG.includes(e)) {
      const img = document.createElement('img');
      img.className = 'pv-img';
      img.src = viewUrl;
      img.alt = it.name;
      img.onerror = () => { body.innerHTML = '<div class="pv-note">图片加载失败，请尝试下载后查看</div>'; };
      body.appendChild(img);
    } else if (VIDEO.includes(e)) {
      const v = document.createElement('video');
      v.className = 'pv-media';
      v.controls = true;
      v.playsInline = true;
      v.preload = 'metadata';
      v.src = viewUrl;
      body.appendChild(v);
    } else if (AUDIO.includes(e)) {
      const a = document.createElement('audio');
      a.className = 'pv-media';
      a.controls = true;
      a.preload = 'metadata';
      a.src = viewUrl;
      body.appendChild(a);
    } else if (TEXT.includes(e)) {
      const note = document.createElement('div');
      note.className = 'pv-note';
      note.textContent = '正在读取文本…';
      body.appendChild(note);
      try {
        const data = await api('/api/text?path=' + encodeURIComponent(it.path));
        body.innerHTML = '';
        const pre = document.createElement('pre');
        pre.className = 'pv-text';
        pre.textContent = data.content + (data.truncated ? '\n\n—— 内容过长，仅显示前一部分，完整内容请下载查看 ——' : '');
        body.appendChild(pre);
      } catch (err) {
        note.textContent = err.message;
      }
    } else {
      body.innerHTML = '<div class="pv-note">该文件类型不支持在线预览<br>点击下方“下载文件”保存到本地</div>';
    }
  }

  // ------------------------------------------------------------ 目标文件夹选择器（支持组网内其他设备）

  const picker = { dir: '', cb: null, deviceId: null, devices: [], title: '', seq: 0 };

  function pickerDeviceChoices() {
    const activeId = state.deviceId; // null 表示入口本机
    const arr = [{ id: activeId, name: currentDeviceName(), tag: '当前设备' }];
    if (state.meshEnabled) {
      if (state.deviceId && state.self && state.self.id) {
        arr.push({ id: null, name: state.self.name || '入口本机', tag: '入口本机' });
      }
      state.peers.forEach(p => {
        if (p.id !== state.deviceId) arr.push({ id: p.id, name: p.name, tag: '组网设备' });
      });
    }
    return arr;
  }

  function pickFolder(title, cb) {
    picker.title = title || '选择目标文件夹';
    picker.devices = pickerDeviceChoices();
    picker.deviceId = state.deviceId;
    picker.dir = state.cwd || '';
    picker.cb = cb;
    $('pickerTitle').textContent = picker.title;
    $('picker').classList.remove('hidden');
    renderPicker();
  }

  function renderPickerDevices() {
    const bar = $('pickerDevices');
    if (!bar) return;
    bar.innerHTML = '';
    if (picker.devices.length <= 1) {
      bar.classList.add('hidden');
      return;
    }
    bar.classList.remove('hidden');
    picker.devices.forEach(d => {
      const b = document.createElement('button');
      b.type = 'button';
      b.className = 'picker-dev-btn' + (d.id === picker.deviceId ? ' active' : '');
      const icon = (d.id === null && state.deviceId !== null) ? '🌐' : '🖥️';
      b.innerHTML = `<span class="pd-ic">${icon}</span><span class="pd-name">${esc(d.name)}</span><span class="pd-tag">${esc(d.tag)}</span>`;
      b.onclick = () => {
        if (d.id === picker.deviceId) return;
        picker.deviceId = d.id;
        picker.dir = d.id === state.deviceId ? (state.cwd || '') : '';
        renderPicker();
      };
      bar.appendChild(b);
    });
  }

  async function renderPicker() {
    renderPickerDevices();
    const seq = ++picker.seq;
    $('pickerPath').textContent = picker.dir || '正在读取目标根目录…';
    const listEl = $('pickerList');
    listEl.innerHTML = '<div class="picker-empty">正在读取…</div>';
    try {
      const url = '/api/list' + (picker.dir ? '?path=' + encodeURIComponent(picker.dir) : '');
      const data = await apiOn(picker.deviceId, url);
      if (seq !== picker.seq) return;
      picker.dir = data.path || '';
      $('pickerPath').textContent = picker.dir || '/';
      $('pickerUp').disabled = !data.parent;
      const dirs = (data.items || []).filter(i => i.dir).sort((a, b) => a.name.localeCompare(b.name, 'zh-CN', { numeric: true }));
      listEl.innerHTML = '';
      if (!dirs.length) {
        const d = document.createElement('div');
        d.className = 'picker-empty';
        d.textContent = '没有子文件夹，可选择当前文件夹';
        listEl.appendChild(d);
      }
      dirs.forEach(d => {
        const row = document.createElement('div');
        row.className = 'picker-row';
        row.innerHTML = `<span class="ic">📁</span><span class="nm">${esc(d.name)}</span>`;
        row.onclick = () => { picker.dir = d.path; renderPicker(); };
        listEl.appendChild(row);
      });
      $('pickerUp').onclick = () => { if (data.parent) { picker.dir = data.parent; renderPicker(); } };
    } catch (e) {
      if (seq !== picker.seq) return;
      listEl.innerHTML = `<div class="picker-empty">${esc(e.message)}</div>`;
    }
  }

  /** 根据当前浏览设备与选择器目标设备，计算后端需要的 dstPeer（省略或 null 表示当前设备本地）。 */
  function pickerTargetInfo() {
    const activeCtx = state.deviceId;
    const targetCtx = picker.deviceId;
    let peerId = null;
    if (targetCtx !== activeCtx) {
      peerId = targetCtx === null ? (state.self ? state.self.id : null) : targetCtx;
    }
    const dev = picker.devices.find(d => d.id === targetCtx);
    return { dir: picker.dir, peerId, deviceName: dev ? dev.name : '' };
  }

  // ------------------------------------------------------------ 上传（可暂停 / 断点续传 / 断线自动重试）

  const uploadQueue = [];
  let uploading = false;

  const sleep = ms => new Promise(r => setTimeout(r, ms));

  // 同一文件（大小+修改时间+文件名）生成稳定的 uploadId，刷新页面后再次上传同一文件也能续传
  function uploadIdFor(file) {
    let h = 0;
    for (let i = 0; i < file.name.length; i++) h = (h * 31 + file.name.charCodeAt(i)) | 0;
    const tail = file.name.slice(-8).replace(/[^A-Za-z0-9]/g, '') || 'f';
    return `up_${file.size.toString(36)}_${file.lastModified.toString(36)}_${(h >>> 0).toString(36)}_${tail}`;
  }

  function renderJob(job) {
    const s = job.state;
    job.btnPause.classList.toggle('hidden', s !== 'uploading');
    job.btnResume.classList.toggle('hidden', s !== 'paused' && s !== 'error');
    job.btnResume.textContent = s === 'error' ? '重试' : '继续';
    job.btnCancel.classList.toggle('hidden', s === 'done');
  }

  function jobProgress(job, sent) {
    job.sent = sent;
    const p = job.file.size ? Math.min(100, Math.floor(sent * 100 / job.file.size)) : 100;
    job.fill.style.width = p + '%';
    job.pct = p;
  }

  function uploadUrl(job, extra) {
    return `/api/upload?path=${encodeURIComponent(job.dir)}&name=${encodeURIComponent(job.file.name)}`
      + `&overwrite=1&uploadId=${encodeURIComponent(job.uploadId)}` + (extra || '');
  }

  // 向服务端询问已经收到的字节数，作为续传起点
  async function serverOffset(job) {
    const r = await fetch(apiPathFor(job.deviceId, `/api/upload?path=${encodeURIComponent(job.dir)}&uploadId=${encodeURIComponent(job.uploadId)}`));
    let d = null;
    try { d = await r.json(); } catch (e) { /* ignore */ }
    if (!r.ok) throw new Error((d && d.error) || '无法获取续传进度');
    return Math.max(0, Number(d && d.offset) || 0);
  }

  function sendChunk(job) {
    return new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      job.xhr = xhr;
      const base = job.offset;
      const size = job.file.size;
      xhr.open('POST', apiPathFor(job.deviceId, uploadUrl(job, `&offset=${base}&total=${size}`)));
      xhr.upload.onprogress = ev => {
        if (!ev.lengthComputable || job.state !== 'uploading') return;
        const sent = base + ev.loaded;
        jobProgress(job, sent);
        if (sent < size) {
          job.st.textContent = `${base > 0 ? '续传中' : '上传中'} ${job.pct}%（${fmtSize(sent)} / ${fmtSize(size)}）`;
        } else {
          job.st.textContent = '正在写入…';
        }
      };
      xhr.onload = () => {
        let data = null;
        try { data = JSON.parse(xhr.responseText); } catch (e) { /* ignore */ }
        if (xhr.status >= 200 && xhr.status < 300) {
          if (data && data.done === false) {
            job.offset = Number(data.offset) || 0;
            resolve(true); // 服务端还没收满，继续发剩余部分
          } else {
            resolve(false);
          }
          return;
        }
        if (xhr.status === 409 && data && typeof data.offset === 'number') {
          job.offset = data.offset; // 偏移被服务端纠正，按实际位置继续
          resolve(true);
          return;
        }
        const err = new Error((data && data.error) || ('上传失败：' + xhr.status));
        err.fatal = xhr.status !== 408 && xhr.status !== 429;
        reject(err);
      };
      xhr.onerror = () => reject(new Error('网络连接中断'));
      xhr.onabort = () => {
        const e = new Error('已暂停');
        e.aborted = true;
        reject(e);
      };
      xhr.send(job.file.slice(base));
    });
  }

  function finishJob(job) {
    job.state = 'done';
    job.offset = job.file.size;
    jobProgress(job, job.file.size);
    job.fill.classList.remove('err');
    job.fill.classList.add('done');
    job.st.textContent = '✓ 上传完成';
    job.row.classList.remove('err');
    renderJob(job);
    setTimeout(() => {
      job.row.remove();
      if (!$('uploads').children.length) $('uploads').classList.add('hidden');
    }, 4000);
  }

  function failJob(job, msg) {
    job.state = 'error';
    job.fill.classList.add('err');
    job.row.classList.add('err');
    job.st.textContent = '✗ ' + msg;
    renderJob(job);
  }

  async function runJob(job) {
    if (job.cancelled || job.state === 'done') return;
    job.state = 'uploading';
    job.attempts = 0;
    job.row.classList.remove('err');
    job.fill.classList.remove('err', 'done');
    renderJob(job);
    try {
      // 每次（重新）开始前向服务端确认已收到的字节数：暂停、断网、刷新页面后再次上传同一文件都能接着传
      job.offset = await serverOffset(job);
      if (job.state !== 'uploading') return;
      if (job.offset > job.file.size) job.offset = 0;
      jobProgress(job, job.offset);
      job.st.textContent = job.offset > 0
        ? `续传中 ${job.pct}%（已传 ${fmtSize(job.offset)} / ${fmtSize(job.file.size)}）`
        : '准备上传…';
      while (job.state === 'uploading') {
        try {
          const more = await sendChunk(job);
          if (!more) {
            finishJob(job);
            return;
          }
          jobProgress(job, job.offset);
        } catch (e) {
          if (job.state === 'paused' || job.cancelled || e.aborted) return;
          if (e.fatal) {
            failJob(job, e.message);
            return;
          }
          job.attempts++;
          if (job.attempts > 5) {
            failJob(job, e.message + '（已自动重试 5 次，可点“重试”断点续传）');
            return;
          }
          job.st.textContent = `连接中断，${job.attempts} 秒后自动续传…`;
          await sleep(job.attempts * 1000);
          if (job.state !== 'uploading') return;
          job.offset = await serverOffset(job);
        }
      }
    } catch (e) {
      if (job.state === 'uploading' && !job.cancelled) {
        failJob(job, e.message || '上传失败');
      }
    }
  }

  function uploadFiles(fileList) {
    const files = Array.from(fileList || []);
    if (!files.length) return;
    const container = $('uploads');
    const dir = state.cwd;
    const deviceId = state.deviceId;
    files.forEach(file => {
      const row = document.createElement('div');
      row.className = 'up-row';
      const top = document.createElement('div');
      top.className = 'up-top';
      const nm = document.createElement('div');
      nm.className = 'up-name';
      nm.textContent = file.name + '  (' + fmtSize(file.size) + ')';
      const acts = document.createElement('div');
      acts.className = 'up-acts';
      const mkBtn = (text, title) => {
        const b = document.createElement('button');
        b.className = 'up-btn';
        b.textContent = text;
        b.title = title;
        b.type = 'button';
        acts.appendChild(b);
        return b;
      };
      const btnPause = mkBtn('暂停', '暂停上传（已传部分保留在服务端）');
      const btnResume = mkBtn('继续', '从断点继续上传');
      const btnCancel = mkBtn('✕', '取消并清除未完成的数据');
      top.append(nm, acts);
      const bar = document.createElement('div');
      bar.className = 'up-bar';
      const fill = document.createElement('div');
      fill.className = 'up-fill';
      bar.appendChild(fill);
      const st = document.createElement('div');
      st.className = 'up-st';
      st.textContent = '排队中…';
      row.append(top, bar, st);
      container.appendChild(row);

      const job = {
        file, dir, row, fill, st, btnPause, btnResume, btnCancel,
        deviceId, uploadId: uploadIdFor(file), offset: 0, sent: 0, pct: 0,
        state: 'queued', attempts: 0, xhr: null, cancelled: false
      };
      btnPause.onclick = () => {
        if (job.state !== 'uploading') return;
        job.state = 'paused';
        if (job.xhr) job.xhr.abort();
        job.st.textContent = `已暂停，已传 ${fmtSize(job.sent)} / ${fmtSize(file.size)}（点“继续”从断点续传）`;
        renderJob(job);
      };
      btnResume.onclick = () => {
        if (job.state !== 'paused' && job.state !== 'error') return;
        job.state = 'queued';
        job.st.textContent = '准备续传…';
        renderJob(job);
        uploadQueue.unshift(job);
        pumpUploads();
      };
      btnCancel.onclick = () => {
        job.cancelled = true;
        job.state = 'cancelled';
        if (job.xhr) job.xhr.abort();
        fetch(apiPathFor(job.deviceId, uploadUrl(job, '&cancel=1')), { method: 'POST' }).catch(() => {});
        job.row.remove();
        if (!container.children.length) container.classList.add('hidden');
      };
      renderJob(job);
      uploadQueue.push(job);
    });
    container.classList.remove('hidden');
    container.scrollTop = container.scrollHeight;
    pumpUploads();
  }

  async function pumpUploads() {
    if (uploading) return;
    uploading = true;
    let anyDone = false;
    while (uploadQueue.length) {
      const job = uploadQueue.shift();
      if (job.cancelled || job.state === 'done') continue;
      await runJob(job);
      if (job.state === 'done') anyDone = true;
    }
    uploading = false;
    if (anyDone) {
      reloadView();
      loadInfo().catch(() => {});
    }
  }

  window.addEventListener('beforeunload', e => {
    if (uploading || uploadQueue.length) {
      e.preventDefault();
      e.returnValue = '';
    }
  });

  // ------------------------------------------------------------ 事件绑定

  function bind() {
    $('btnUp').onclick = () => { if (state.parent) load(state.parent); };
    $('btnRefresh').onclick = () => {
      if (state.search.active) doSearch(); else load(state.cwd);
      loadInfo().catch(() => {});
      loadPeers();
      toast('已刷新');
    };
    $('meshSwitch').onclick = openMeshSwitchSheet;

    $('btnSearch').onclick = () => doSearch();
    $('searchInput').addEventListener('keydown', e => {
      if (e.key === 'Enter') { e.preventDefault(); doSearch(); }
    });
    $('searchInput').addEventListener('input', () => {
      const v = $('searchInput').value;
      $('btnSearchClear').classList.toggle('hidden', !v);
      clearTimeout(searchTimer);
      if (!v.trim()) {
        if (state.search.active) {
          exitSearch();
          state.selected.clear();
          updateSelbar();
          render();
        }
        return;
      }
      // 输入时实时搜索（防抖 220ms，自动取消上一次未完成的请求）
      searchTimer = setTimeout(() => { doSearch(); }, 220);
    });
    $('btnSearchClear').onclick = () => {
      $('searchInput').value = '';
      exitSearch();
      state.selected.clear();
      updateSelbar();
      render();
    };

    $('btnUpload').onclick = () => $('fileInput').click();
    $('fileInput').onchange = e => {
      uploadFiles(e.target.files);
      e.target.value = '';
    };

    $('btnMkdir').onclick = () => {
      askText('新建文件夹', '', name => {
        post(`/api/mkdir?path=${encodeURIComponent(state.cwd)}&name=${encodeURIComponent(name)}`)
          .then(() => { toast('已创建文件夹'); load(state.cwd); })
          .catch(e => toast(e.message, false));
      });
    };

    const sortCycle = ['name', 'size', 'time'];
    const sortLabel = { name: '名称', size: '大小', time: '时间' };
    function updateSortLabel() {
      $('btnSort').textContent = `排序：${sortLabel[state.sort]} ${state.asc ? '↑' : '↓'}`;
    }
    $('btnSort').onclick = () => {
      if (state.asc) {
        state.asc = false;
      } else {
        const i = sortCycle.indexOf(state.sort);
        state.sort = sortCycle[(i + 1) % sortCycle.length];
        state.asc = true;
      }
      updateSortLabel();
      render();
    };
    updateSortLabel();

    $('btnSelect').onclick = () => {
      state.selectMode = !state.selectMode;
      state.selected.clear();
      updateSelbar();
      render();
    };
    $('btnCancelSel').onclick = () => {
      state.selectMode = false;
      state.selected.clear();
      updateSelbar();
      render();
    };
    $('chkHidden').onchange = e => {
      state.showHidden = e.target.checked;
      if (state.search.active) doSearch(); else render();
    };

    $('btnDelSel').onclick = () => {
      const items = sourceItems().filter(i => state.selected.has(i.path));
      if (!items.length) { toast('请先勾选项目', false); return; }
      promptDelete(items);
    };
    $('btnMoveSel').onclick = () => {
      const items = sourceItems().filter(i => state.selected.has(i.path));
      if (!items.length) { toast('请先勾选项目', false); return; }
      pickFolder(`把所选 ${items.length} 项移动到…`, dst => transfer('move', items.map(i => i.path), dst));
    };
    $('btnCopySel').onclick = () => {
      const items = sourceItems().filter(i => state.selected.has(i.path));
      if (!items.length) { toast('请先勾选项目', false); return; }
      pickFolder(`把所选 ${items.length} 项复制到…`, dst => transfer('copy', items.map(i => i.path), dst));
    };

    // 列表点击（事件委托）
    $('list').addEventListener('click', ev => {
      const li = ev.target.closest('li.row');
      if (!li) return;
      const it = itemByPath(li.dataset.path);
      if (!it) return;
      if (ev.target.closest('.more')) {
        ev.stopPropagation();
        openSheet(it);
        return;
      }
      if (state.selectMode) {
        if (state.selected.has(it.path)) state.selected.delete(it.path);
        else state.selected.add(it.path);
        updateSelbar();
        render();
        return;
      }
      if (it.dir) load(it.path);
      else openPreview(it);
    });

    // 预览关闭
    $('viewerClose').onclick = closeViewer;
    $('viewerClose2').onclick = closeViewer;
    $('viewer').addEventListener('click', ev => { if (ev.target === $('viewer')) closeViewer(); });

    // 面板 / 对话框点击遮罩关闭
    $('sheet').addEventListener('click', ev => { if (ev.target === $('sheet')) $('sheet').classList.add('hidden'); });
    $('dlg').addEventListener('click', ev => { if (ev.target === $('dlg')) $('dlg').classList.add('hidden'); });

    // 文件夹选择器按钮
    $('pickerCancel').onclick = () => $('picker').classList.add('hidden');
    $('picker').addEventListener('click', ev => { if (ev.target === $('picker')) $('picker').classList.add('hidden'); });
    $('pickerOk').onclick = () => {
      const cb = picker.cb;
      const target = pickerTargetInfo();
      $('picker').classList.add('hidden');
      if (cb) cb(target);
    };

    // 拖拽上传
    let dragDepth = 0;
    const hasFiles = ev => ev.dataTransfer && Array.from(ev.dataTransfer.types || []).includes('Files');
    window.addEventListener('dragenter', ev => {
      if (!hasFiles(ev)) return;
      ev.preventDefault();
      dragDepth++;
      $('dropOverlay').classList.remove('hidden');
    });
    window.addEventListener('dragover', ev => { if (hasFiles(ev)) ev.preventDefault(); });
    window.addEventListener('dragleave', ev => {
      if (!hasFiles(ev)) return;
      dragDepth = Math.max(0, dragDepth - 1);
      if (dragDepth === 0) $('dropOverlay').classList.add('hidden');
    });
    window.addEventListener('drop', ev => {
      if (!hasFiles(ev)) return;
      ev.preventDefault();
      dragDepth = 0;
      $('dropOverlay').classList.add('hidden');
      if (ev.dataTransfer.files && ev.dataTransfer.files.length) uploadFiles(ev.dataTransfer.files);
    });

    // Esc 关闭弹层
    window.addEventListener('keydown', ev => {
      if (ev.key !== 'Escape') return;
      if (!$('viewer').classList.contains('hidden')) closeViewer();
      $('sheet').classList.add('hidden');
      $('picker').classList.add('hidden');
      $('dlg').classList.add('hidden');
    });
  }

  // ------------------------------------------------------------ 启动

  (async function boot() {
    bind();
    try { await loadInfo(); } catch (e) { toast(e.message, false); }
    await loadPeers();
    let start = '';
    if (location.hash.length > 1) {
      try { start = decodeURIComponent(location.hash.slice(1)); } catch (e) { start = ''; }
    }
    await load(start);
    setInterval(() => { loadInfo().catch(() => {}); }, 60000);
    setInterval(() => { loadPeers(); }, 4000);
  })();
})();