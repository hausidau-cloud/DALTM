(() => {
  'use strict';

  const state = {
    cfg: { wsPort: 8080, webPort: 8081, tcpPort: 9090, udpPort: 9876, localIp: location.hostname },
    ws: null,
    reqSeq: 1,
    pending: new Map(),
    token: null,
    user: null,
    workspaceId: 1,
    parentDocId: null,
    parentStack: [],
    docs: [],
    allWorkspaceDocs: [],
    registerMode: false,

    // Editor
    edDocId: -1,
    edDocName: '',
    edDocType: 'TEXT',
    edPerm: 'VIEWER',
    edRev: 0,
    edLastText: '',
    edApplyingRemote: false,
    edCursors: new Map(),
    clientId: 'web-' + Math.random().toString(36).slice(2, 8),

    // Local folder (File System Access API / webkitdirectory fallback)
    localFiles: [],
    localFolderName: '',

    // Whiteboard
    wbDocId: -1,
    wbDocName: '',
    wbPerm: 'VIEWER',
    wbTool: 'PEN',
    wbColor: '#1D4ED8',
    wbElements: [],
    wbDragging: false,
    wbStart: null,
    wbCur: null,
    wbPenPts: [],

    // Modals & Admin Alerts
    shareDocId: -1,
    verDocId: -1,
    verSelectedId: -1,
    verSelectedNum: 0,
    verSelectedContent: '',
    verMode: 'diff',
    adminAlerts: [],
    adminUnread: 0,
    memberStats: [],
    memberStatsTimer: null,
  };

  const $ = (id) => document.getElementById(id);

  const ICONS = {
    FOLDER: `<svg viewBox="0 0 20 20" width="16" height="16"><path fill="#F59E0B" d="M2 5.5A1.5 1.5 0 0 1 3.5 4h4l1.5 2H16.5A1.5 1.5 0 0 1 18 7.5v8A1.5 1.5 0 0 1 16.5 17h-13A1.5 1.5 0 0 1 2 15.5z"/><rect x="2" y="7" width="16" height="9" rx="1.5" fill="#FCD34D" opacity=".88"/></svg>`,
    CODE: `<svg viewBox="0 0 20 20" width="16" height="16"><rect x="3" y="2" width="14" height="16" rx="2.5" fill="#3B82F6"/><path d="M8 7.5 6 10l2 2.5M12 7.5l2 2.5-2 2.5" fill="none" stroke="#fff" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"/></svg>`,
    TEXT: `<svg viewBox="0 0 20 20" width="16" height="16"><rect x="3" y="2" width="14" height="16" rx="2.5" fill="#10B981"/><path d="M6 7h8M6 10h8M6 13h5" stroke="#fff" stroke-width="1.4" stroke-linecap="round"/></svg>`,
    WORD: `<svg viewBox="0 0 20 20" width="16" height="16"><rect x="3" y="2" width="14" height="16" rx="2.5" fill="#2563EB"/><text x="10" y="13.8" text-anchor="middle" fill="#fff" font-size="9.5" font-weight="800" font-family="Segoe UI,sans-serif">W</text></svg>`,
    PDF: `<svg viewBox="0 0 20 20" width="16" height="16"><rect x="3" y="2" width="14" height="16" rx="2.5" fill="#DC2626"/><text x="10" y="13" text-anchor="middle" fill="#fff" font-size="6.4" font-weight="800" font-family="Segoe UI,sans-serif">PDF</text></svg>`,
    EXCEL: `<svg viewBox="0 0 20 20" width="16" height="16"><rect x="3" y="2" width="14" height="16" rx="2.5" fill="#059669"/><text x="10" y="13.8" text-anchor="middle" fill="#fff" font-size="9.5" font-weight="800" font-family="Segoe UI,sans-serif">X</text></svg>`,
    POWERPOINT: `<svg viewBox="0 0 20 20" width="16" height="16"><rect x="3" y="2" width="14" height="16" rx="2.5" fill="#EA580C"/><text x="10" y="13.8" text-anchor="middle" fill="#fff" font-size="9.5" font-weight="800" font-family="Segoe UI,sans-serif">P</text></svg>`,
    WHITEBOARD: `<svg viewBox="0 0 20 20" width="16" height="16"><rect x="2" y="3" width="16" height="14" rx="2.5" fill="#8B5CF6"/><circle cx="7.5" cy="8.5" r="2.2" fill="none" stroke="#fff" stroke-width="1.4"/><rect x="11" y="10" width="4" height="4" fill="none" stroke="#fff" stroke-width="1.4"/></svg>`,
    BINARY: `<svg viewBox="0 0 20 20" width="16" height="16"><rect x="3" y="2" width="14" height="16" rx="2.5" fill="#64748B"/><rect x="6" y="10" width="8" height="2" fill="#CBD5E1"/></svg>`
  };

  function isAdmin() {
    return state.user?.roleCode === 'ADMIN';
  }

  function wsUrl() {
    const proto = (state.cfg.tlsEnabled || location.protocol === 'https:') ? 'wss:' : 'ws:';
    if (state.cfg.sameOriginWs) {
      return `${proto}//${location.host}/ws`;
    }
    const host = location.hostname || '127.0.0.1';
    return `${proto}//${host}:${state.cfg.wsPort}`;
  }

  function toast(msg, kind = 'info') {
    const el = document.createElement('div');
    el.className = `toast ${kind}`;
    el.textContent = msg;
    $('toastStack').appendChild(el);
    setTimeout(() => el.remove(), 3500);
  }

  function formatSize(bytes) {
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  }

  function shortTime(iso) {
    if (!iso) return '';
    return iso.length >= 16 ? `${iso.slice(0, 10)} ${iso.slice(11, 16)}` : iso;
  }

  async function loadServerConfig() {
    try {
      const res = await fetch('/api/config');
      if (res.ok) state.cfg = await res.json();
    } catch (_) {}
    if ($('authWsTarget')) $('authWsTarget').textContent = wsUrl();
    $('sfWs').textContent = state.cfg.sameOriginWs ? '/ws' : (':' + state.cfg.wsPort);
    $('sfWeb').textContent = state.cfg.sameOriginWs ? (location.port ? ':' + location.port : '443') : (':' + state.cfg.webPort);
    $('sfTcp').textContent = ':' + state.cfg.tcpPort;
    $('sfUdp').textContent = ':' + state.cfg.udpPort;
    $('kpiWs').textContent = state.cfg.sameOriginWs ? '/ws' : (':' + state.cfg.wsPort);
    $('kpiWeb').textContent = state.cfg.sameOriginWs ? (location.port ? ':' + location.port : '443') : (':' + state.cfg.webPort);
    $('kpiTcp').textContent = ':' + state.cfg.tcpPort;
    $('kpiUdp').textContent = ':' + state.cfg.udpPort;
    const httpScheme = (state.cfg.tlsEnabled || location.protocol === 'https:') ? 'https' : 'http';
    $('lanShareUrl').textContent = state.cfg.sameOriginWs
      ? location.origin
      : `${httpScheme}://${state.cfg.localIp || location.hostname}:${state.cfg.webPort}`;
  }

  function connectWs() {
    if (state.ws && state.ws.readyState === WebSocket.OPEN) return Promise.resolve();
    return new Promise((resolve, reject) => {
      const ws = new WebSocket(wsUrl());
      state.ws = ws;
      ws.onopen = () => {
        setConnStatus(true);
        resolve();
      };
      ws.onerror = () => reject(new Error('Không kết nối được tới ' + wsUrl()));
      ws.onclose = () => {
        setConnStatus(false);
        for (const [, p] of state.pending) p.reject(new Error('Mất kết nối WebSocket'));
        state.pending.clear();
      };
      ws.onmessage = (ev) => {
        let msg;
        try { msg = JSON.parse(ev.data); } catch (_) { return; }
        if (msg.reqId && state.pending.has(msg.reqId)) {
          const p = state.pending.get(msg.reqId);
          state.pending.delete(msg.reqId);
          if (msg.type === 'ERROR') p.reject(new Error(msg.message || 'Lỗi từ Server'));
          else p.resolve(msg);
          return;
        }
        handlePushEvent(msg);
      };
    });
  }

  function setConnStatus(online) {
    const pill = $('connPill');
    if (online) {
      pill.className = 'conn-pill online';
      pill.textContent = '● Trực tuyến';
    } else {
      pill.className = 'conn-pill offline';
      pill.textContent = '● Mất kết nối';
    }
  }

  function request(payload) {
    return new Promise((resolve, reject) => {
      if (!state.ws || state.ws.readyState !== WebSocket.OPEN) {
        return reject(new Error('WebSocket chưa kết nối'));
      }
      const reqId = 'w' + (state.reqSeq++);
      state.pending.set(reqId, { resolve, reject });
      state.ws.send(JSON.stringify({ ...payload, reqId }));
    });
  }

  function sendRaw(payload) {
    if (state.ws && state.ws.readyState === WebSocket.OPEN) {
      state.ws.send(JSON.stringify(payload));
    }
  }

  // ===== PUSH EVENTS =====
  function handlePushEvent(msg) {
    switch (msg.type) {
      case 'DOC_CHANGED':
        toast(`${msg.actor} vừa ${msg.action}: ${msg.name}`, 'ok');
        refreshFiles();
        break;
      case 'SYSTEM_NOTICE':
        toast(msg.message, 'info');
        break;
      case 'PRESENCE_LIST':
        if (msg.topic === `doc:${state.edDocId}`) {
          const users = msg.users || [];
          $('edPresence').textContent = `● Đang cộng tác (${users.length}): ${users.join(', ')}`;
          renderAvatarStack('edAvatarStack', users);
        }
        if (msg.topic === `wb:${state.wbDocId}`) {
          const users = msg.users || [];
          $('wbPresence').textContent = `● Đang cộng tác (${users.length}): ${users.join(', ')}`;
          renderAvatarStack('wbAvatarStack', users);
        }
        break;
      case 'MEMBER_STATUS':
        if (isAdmin()) refreshMemberStats();
        break;
      case 'DOC_STATE':
        if (msg.docId === state.edDocId && state.edDocType !== 'PDF') {
          applyDocState(msg);
          if (msg.rolledBackBy) toast(`${msg.rolledBackBy} đã Rollback về rev ${msg.revision}`, 'info');
        }
        break;
      case 'OT_BROADCAST':
        if (msg.docId === state.edDocId) applyRemoteOps(msg);
        break;
      case 'CURSOR_MOVE':
        if (msg.docId === state.edDocId && msg.username !== state.user?.username) {
          state.edCursors.set(msg.username, {
            caret: msg.caret || 0, line: msg.line || 1, col: msg.col || 1, color: msg.color || '#8B5CF6'
          });
          renderCursors();
        }
        break;
      case 'CHAT_MSG':
        if (msg.docId === state.edDocId) appendChatMsg(msg);
        break;
      case 'NOTIFY':
      case 'ADMIN_NOTIFY':
        // Skip self notifications for own upload/create/edit actions
        if (msg.actor && msg.actor === state.user?.username && ['CREATE', 'UPLOAD', 'EDIT', 'VER_SAVE'].includes(msg.action)) {
          break;
        }
        state.adminAlerts.unshift({ ...msg, unread: true });
        state.adminUnread++;
        renderAdminAlerts();
        toast(msg.message, msg.action === 'EDIT' ? 'info' : 'warn');
        playAlertChime();
        break;
      case 'WB_OP':
        if (msg.docId === state.wbDocId && msg.element) {
          if (msg.element.deleted) {
            state.wbElements = state.wbElements.filter(e => e.elementUuid !== msg.element.elementUuid);
          } else {
            const idx = state.wbElements.findIndex(e => e.elementUuid === msg.element.elementUuid);
            if (idx >= 0) state.wbElements[idx] = msg.element;
            else state.wbElements.push(msg.element);
          }
          redrawWb();
        }
        break;
      case 'WB_CLEAR':
        if (msg.docId === state.wbDocId) {
          state.wbElements = [];
          redrawWb();
          toast(`${msg.author} đã xóa bảng trắng`, 'info');
        }
        break;
    }
  }

  // ===== AUTH =====
  function setAuthStatus(text, color = 'gray') {
    const el = $('authStatus');
    el.innerHTML = text ? `<span class="dot ${color}"></span><span></span>` : '';
    if (text) el.lastChild.textContent = text;
  }

  async function submitAuth(ev) {
    ev.preventDefault();
    const username = $('inpUsername').value.trim();
    const password = $('inpPassword').value;
    setAuthStatus('Đang kết nối WebSocket...', 'blue');
    $('btnAuthSubmit').disabled = true;
    try {
      await connectWs();
      const payload = state.registerMode
        ? { type: 'AUTH_REGISTER', username, password, email: $('inpEmail').value.trim(), fullName: $('inpFullName').value.trim() }
        : { type: 'AUTH_LOGIN', username, password };
      const resp = await request(payload);
      state.token = resp.token;
      state.user = resp.user;
      if (resp.workspaces?.length) state.workspaceId = resp.workspaces[0].workspaceId;
      enterApp();
    } catch (err) {
      setAuthStatus('Lỗi: ' + err.message, 'red');
    } finally {
      $('btnAuthSubmit').disabled = false;
    }
  }

  function enterApp() {
    $('authScreen').classList.add('hidden');
    $('appShell').classList.remove('hidden');
    const u = state.user;
    $('userAvatar').textContent = (u.username || 'U')[0].toUpperCase();
    $('userAvatar').style.background = u.roleCode === 'ADMIN' ? '#10B981' : '#3B82F6';
    $('userFullName').textContent = u.fullName || u.username;
    $('userSub').textContent = `${u.username} • ${u.roleCode}`;

    sendRaw({ type: 'SUBSCRIBE', topic: `dir:${state.workspaceId}` });
    $('btnEdShare').classList.toggle('hidden', !isAdmin());
    $('btnWbShare').classList.toggle('hidden', !isAdmin());
    $('adminBellWrap').classList.remove('hidden');
    $('memberStatsCard').classList.toggle('hidden', !isAdmin());
    state.adminAlerts = [];
    state.adminUnread = 0;
    loadAdminAlerts();
    if (isAdmin()) refreshMemberStats();
    switchView('files');
    refreshFiles();
    refreshAudit();
    toast(`Chào mừng ${u.fullName || u.username}!`, 'ok');
  }

  function logout() {
    try { sendRaw({ type: 'AUTH_LOGOUT' }); } catch (_) {}
    if (state.ws) state.ws.close();
    state.token = null;
    state.user = null;
    state.edDocId = -1;
    state.wbDocId = -1;
    $('adminBellWrap').classList.add('hidden');
    $('adminAlertPanel').classList.add('hidden');
    $('memberStatsCard').classList.add('hidden');
    $('appShell').classList.add('hidden');
    $('authScreen').classList.remove('hidden');
    setAuthStatus('Đã đăng xuất.', 'gray');
  }

  // ===== NAVIGATION =====
  function switchView(name) {
    document.querySelectorAll('.nav-btn').forEach(b => b.classList.toggle('active', b.dataset.view === name));
    document.querySelectorAll('.view').forEach(v => v.classList.toggle('active', v.id === `view-${name}`));
    if (name === 'network') {
      refreshAudit();
      if (isAdmin()) {
        refreshMemberStats();
        if (!state.memberStatsTimer) {
          state.memberStatsTimer = setInterval(() => {
            if ($('view-network').classList.contains('active') && isAdmin()) {
              state.memberStats.forEach(m => { if (m.online) m.activeSeconds = (m.activeSeconds || 0) + 1; });
              renderMemberStats();
            }
          }, 1000);
        }
      }
    }
    if (name === 'editor' && state.edDocId <= 0) {
      const firstDoc = state.allWorkspaceDocs.find(d => ['CODE', 'TEXT', 'WORD', 'PDF'].includes(d.docType));
      if (firstDoc) openEditorDoc(firstDoc.docId);
    }
    if (name === 'whiteboard' && state.wbDocId <= 0) {
      const firstWb = state.allWorkspaceDocs.find(d => d.docType === 'WHITEBOARD');
      if (firstWb) openWbDoc(firstWb.docId);
    }
  }

  // ===== FILES =====
  async function refreshFiles() {
    try {
      const resp = await request({ type: 'DOC_LIST', workspaceId: state.workspaceId, parentDocId: state.parentDocId });
      state.docs = resp.documents || [];
      if (state.parentDocId === null) state.allWorkspaceDocs = state.docs;
      $('remoteBreadcrumb').textContent = state.parentDocId === null
        ? '/Shared Lab CMP180'
        : `/Shared Lab CMP180 / ... (folder #${state.parentDocId})`;
      renderFiles();
      populateDocPickers();
    } catch (err) {
      toast('Lỗi tải danh sách: ' + err.message, 'err');
    }
  }

  function renderFiles() {
    const q = $('inpFileFilter').value.trim().toLowerCase();
    const tbody = $('filesTbody');
    tbody.innerHTML = '';
    const filtered = state.docs.filter(d => !q || d.docName.toLowerCase().includes(q));
    if (!filtered.length) {
      tbody.innerHTML = `<tr><td colspan="6" class="empty-state"><strong>Workspace đang trống</strong>Bấm <b>Chọn thư mục Local</b> để upload file từ máy hoặc bấm <b>+ File cộng tác</b> để tạo tài liệu mới.</td></tr>`;
      return;
    }
    for (const d of filtered) {
      const tr = document.createElement('tr');
      tr.ondblclick = (ev) => {
        if (ev.target.closest('.row-actions')) return;
        onOpenDoc(d);
      };
      const isDir = d.docType === 'FOLDER';
      const icon = ICONS[d.docType] || ICONS.BINARY;

      const tdName = document.createElement('td');
      const openBtn = document.createElement('button');
      openBtn.className = `doc-name-btn ${isDir ? 'folder' : ''}`;
      openBtn.innerHTML = `${icon}<span class="doc-name-label"></span>${isDir ? '' : `<span class="type-tag ${escapeHtml(d.docType)}">${escapeHtml(d.docType)}</span>`}`;
      openBtn.querySelector('.doc-name-label').textContent = d.docName;
      openBtn.title = d.docName;
      openBtn.onclick = (ev) => { ev.stopPropagation(); onOpenDoc(d); };
      tdName.appendChild(openBtn);

      const tdSize = document.createElement('td');
      tdSize.className = 'num muted';
      tdSize.style.fontFamily = 'var(--font-mono)';
      tdSize.textContent = isDir ? '<DIR>' : formatSize(d.fileSize || 0);

      const tdRev = document.createElement('td');
      tdRev.style.fontFamily = 'var(--font-mono)';
      tdRev.style.color = '#93c5fd';
      tdRev.textContent = isDir ? '' : `r${d.currentRevision || 0}`;

      const tdPerm = document.createElement('td');
      tdPerm.innerHTML = `<span class="pill ${d.myPermission}">${d.myPermission}</span>`;

      const tdOwner = document.createElement('td');
      tdOwner.className = 'muted';
      tdOwner.textContent = d.ownerUsername || '';

      const tdAct = document.createElement('td');
      tdAct.className = 'right';
      const acts = document.createElement('div');
      acts.className = 'row-actions';
      const canRename = d.myPermission === 'OWNER' || d.myPermission === 'EDITOR';
      const canDelete = isAdmin() || d.myPermission === 'OWNER';
      if (!isDir) {
        acts.appendChild(makeBtn('Tải', 'btn btn-secondary btn-xs', () => downloadDoc(d)));
      }
      if (isAdmin()) {
        acts.appendChild(makeBtn('Quyền', 'btn btn-secondary btn-xs', () => openShareModal(d.docId, d.docName)));
      }
      if (canRename) {
        acts.appendChild(makeBtn('Đổi tên', 'btn btn-secondary btn-xs', () => renameDoc(d)));
      }
      if (canDelete) {
        acts.appendChild(makeBtn('Xóa', 'btn btn-danger btn-xs', () => deleteDoc(d)));
      }
      tdAct.appendChild(acts);

      tr.append(tdName, tdSize, tdRev, tdPerm, tdOwner, tdAct);
      tbody.appendChild(tr);
    }
  }

  function makeBtn(label, cls, fn) {
    const b = document.createElement('button');
    b.type = 'button'; b.className = cls; b.textContent = label; b.onclick = fn;
    return b;
  }

  function populateDocPickers() {
    const edSel = $('selEditorDoc');
    const wbSel = $('selWbDoc');
    const textDocs = state.allWorkspaceDocs.filter(d => ['CODE', 'TEXT', 'WORD', 'PDF'].includes(d.docType));
    const wbDocs = state.allWorkspaceDocs.filter(d => d.docType === 'WHITEBOARD');
    edSel.innerHTML = textDocs.length
      ? textDocs.map(d => `<option value="${d.docId}">[${d.docType}] ${escapeHtml(d.docName)}</option>`).join('')
      : `<option value="-1">Chưa có tài liệu (Code/Text/Word/PDF)</option>`;
    if (state.edDocId > 0) edSel.value = String(state.edDocId);

    wbSel.innerHTML = wbDocs.length
      ? wbDocs.map(d => `<option value="${d.docId}">${escapeHtml(d.docName)}</option>`).join('')
      : `<option value="-1">Chưa có bảng trắng .wb</option>`;
    if (state.wbDocId > 0) wbSel.value = String(state.wbDocId);
  }

  function escapeHtml(s) {
    return String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  }

  function onOpenDoc(d) {
    if (d.docType === 'FOLDER') {
      if (state.parentDocId !== null) state.parentStack.push(state.parentDocId);
      state.parentDocId = d.docId;
      refreshFiles();
    } else if (['TEXT', 'CODE', 'WORD', 'PDF'].includes(d.docType)) {
      switchView('editor');
      openEditorDoc(d.docId);
    } else if (d.docType === 'WHITEBOARD') {
      switchView('whiteboard');
      openWbDoc(d.docId);
    } else {
      downloadDoc(d);
    }
  }

  function downloadDoc(d) {
    const url = `/api/download?docId=${encodeURIComponent(d.docId)}&token=${encodeURIComponent(state.token)}`;
    const a = document.createElement('a');
    a.href = url; a.download = d.docName;
    document.body.appendChild(a); a.click(); a.remove();
  }

  async function uploadFile(file) {
    if (!file) return;
    try {
      const qs = new URLSearchParams({
        token: state.token,
        workspaceId: String(state.workspaceId),
        parentDocId: state.parentDocId == null ? '' : String(state.parentDocId),
        fileName: file.name
      });
      const res = await fetch('/api/upload?' + qs.toString(), { method: 'POST', body: file });
      const data = await res.json();
      if (!res.ok) throw new Error(data.error || 'Upload lỗi');
      toast(`Upload thành công: ${data.fileName} (SHA-256: ${data.checksumSha256.slice(0, 12)}...)`, 'ok');
      refreshFiles();
    } catch (err) {
      toast('Upload thất bại: ' + err.message, 'err');
    }
  }

  async function createFolder() {
    const name = prompt('Tên thư mục mới:');
    if (!name || !name.trim()) return;
    try {
      await request({
        type: 'DOC_CREATE', workspaceId: state.workspaceId, parentDocId: state.parentDocId,
        docName: name.trim(), docType: 'FOLDER', content: ''
      });
      refreshFiles();
    } catch (err) { toast(err.message, 'err'); }
  }

  async function renameDoc(d) {
    const nn = prompt('Tên mới:', d.docName);
    if (!nn || !nn.trim()) return;
    try {
      await request({ type: 'DOC_RENAME', docId: d.docId, newName: nn.trim() });
      refreshFiles();
    } catch (err) { toast(err.message, 'err'); }
  }

  async function deleteDoc(d) {
    if (!confirm(`Xóa "${d.docName}" trên Server?`)) return;
    try {
      await request({ type: 'DOC_DELETE', docId: d.docId });
      refreshFiles();
    } catch (err) { toast(err.message, 'err'); }
  }

  function setEditorPdfMode(pdfUrl) {
    const isPdf = !!pdfUrl;
    $('edGutter').classList.toggle('hidden', isPdf);
    $('edCodeLayer').classList.toggle('hidden', isPdf);
    const frame = $('edPdfFrame');
    frame.classList.toggle('hidden', !isPdf);
    frame.src = isPdf ? pdfUrl : 'about:blank';
  }

  // ===== COLLAB EDITOR (WebSocket + OT + Word Preview + Embedded PDF) =====
  async function openEditorDoc(docId) {
    if (!docId || docId <= 0) return;
    const meta = state.allWorkspaceDocs.find(d => d.docId === docId) || state.docs.find(d => d.docId === docId);
    if (state.edDocId > 0 && state.edDocId !== docId) {
      sendRaw({ type: 'UNSUBSCRIBE', topic: `doc:${state.edDocId}` });
    }
    state.edCursors.clear();
    renderCursors();
    if (meta && meta.docType === 'PDF') {
      state.edDocId = docId;
      state.edDocName = meta.docName;
      state.edDocType = 'PDF';
      state.edPerm = meta.myPermission || 'VIEWER';
      state.edRev = meta.currentRevision || 0;
      $('selEditorDoc').value = String(docId);
      $('edRevPill').textContent = `REV ${state.edRev}`;
      $('edPermPill').textContent = 'XEM PDF';
      $('edPermPill').className = 'pill PDF';
      $('btnSaveSnap').disabled = true;
      $('btnSaveLocal').disabled = false;
      $('btnVerHistory').disabled = true;
      $('btnEdShare').classList.toggle('hidden', !isAdmin());
      $('btnEdShare').disabled = false;
      $('inpChatText').disabled = false;
      $('btnChatSend').disabled = false;
      setEditorPdfMode(`/api/download?docId=${encodeURIComponent(docId)}&token=${encodeURIComponent(state.token)}&inline=1`);
      sendRaw({ type: 'SUBSCRIBE', topic: `doc:${docId}` });
      renderChatHistory([]);
      request({ type: 'CHAT_HISTORY', docId }).then(r => {
        if (state.edDocId === docId) renderChatHistory(r.messages || []);
      }).catch(() => {});
      toast(`Đang xem PDF "${meta.docName}" ngay trong Collab Editor!`, 'info');
      return;
    }
    setEditorPdfMode(null);
    try {
      const resp = await request({ type: 'SUBSCRIBE', topic: `doc:${docId}` });
      applyDocState(resp);
      $('selEditorDoc').value = String(docId);
    } catch (err) {
      toast('Không mở được tài liệu: ' + err.message, 'err');
    }
  }

  function applyDocState(st) {
    state.edDocId = st.docId;
    state.edDocName = st.docName || state.edDocName;
    state.edDocType = st.docType || state.edDocType;
    if (st.permission) state.edPerm = st.permission;
    state.edRev = st.revision ?? state.edRev;
    const isWordDoc = state.edDocType === 'WORD';
    const writable = !st.readOnlyPreview && (state.edPerm === 'OWNER' || state.edPerm === 'EDITOR');

    $('edRevPill').textContent = `REV ${state.edRev}`;
    $('edPermPill').textContent = isWordDoc ? `WORD • ${state.edPerm}` : state.edPerm;
    $('edPermPill').className = `pill ${state.edPerm}`;
    $('btnSaveSnap').disabled = !writable;
    $('btnSaveLocal').disabled = false;
    $('btnVerHistory').disabled = false;
    $('btnEdShare').disabled = false;
    $('btnEdShare').classList.toggle('hidden', !isAdmin());
    $('inpChatText').disabled = false;
    $('btnChatSend').disabled = false;
    if (Array.isArray(st.chatHistory)) renderChatHistory(st.chatHistory);

    const ta = $('edTextarea');
    state.edApplyingRemote = true;
    const oldPos = Math.min(ta.selectionStart || 0, (st.content || '').length);
    ta.value = st.content || '';
    state.edLastText = ta.value;
    ta.disabled = false;
    ta.readOnly = !writable;
    if (writable) ta.setSelectionRange(oldPos, oldPos);
    state.edApplyingRemote = false;
    updateGutter();
    $('edPresence').textContent = `● Đang cộng tác (${(st.users || []).length}): ${(st.users || []).join(', ')}`;
    renderAvatarStack('edAvatarStack', st.users || []);
    if (isWordDoc) toast('Cộng tác trực tiếp Word (.docx) — sửa xong bấm "Lưu về máy..." để tải file .docx mới nhất!', 'ok');
  }

  function computeOps(oldText, newText) {
    if (oldText === newText) return [];
    let p = 0;
    const minLen = Math.min(oldText.length, newText.length);
    while (p < minLen && oldText[p] === newText[p]) p++;
    let oEnd = oldText.length, nEnd = newText.length;
    while (oEnd > p && nEnd > p && oldText[oEnd - 1] === newText[nEnd - 1]) { oEnd--; nEnd--; }
    const ops = [];
    if (oEnd > p) ops.push({ opType: 'DELETE', pos: p, text: '', length: oEnd - p, clientId: state.clientId });
    if (nEnd > p) ops.push({ opType: 'INSERT', pos: p, text: newText.slice(p, nEnd), length: 0, clientId: state.clientId });
    return ops;
  }

  function applyOp(text, op) {
    const pos = Math.max(0, Math.min(op.pos, text.length));
    if (op.opType === 'INSERT') return text.slice(0, pos) + (op.text || '') + text.slice(pos);
    return text.slice(0, pos) + text.slice(Math.min(text.length, pos + (op.length || 0)));
  }

  async function onEditorInput() {
    if (state.edApplyingRemote || state.edDocId <= 0) return;
    const writable = state.edPerm === 'OWNER' || state.edPerm === 'EDITOR';
    if (!writable) return;
    const ta = $('edTextarea');
    const newText = ta.value.replace(/\r\n/g, '\n');
    const ops = computeOps(state.edLastText, newText);
    state.edLastText = newText;
    updateGutter();
    for (const op of ops) {
      try {
        const ack = await request({ type: 'OT_OP', docId: state.edDocId, baseRevision: state.edRev, op });
        state.edRev = Math.max(state.edRev, ack.revision || state.edRev);
        $('edRevPill').textContent = `REV ${state.edRev}`;
      } catch (err) {
        toast('Từ chối sửa: ' + err.message, 'err');
      }
    }
  }

  function applyRemoteOps(msg) {
    const ta = $('edTextarea');
    let cur = state.edLastText;
    let start = ta.selectionStart || 0;
    let end = ta.selectionEnd || 0;
    for (const op of (msg.ops || [])) {
      cur = applyOp(cur, op);
      if (op.opType === 'INSERT') {
        const len = (op.text || '').length;
        if (op.pos <= start) start += len;
        if (op.pos <= end) end += len;
      } else {
        const dlen = op.length || 0;
        if (op.pos < start) start = Math.max(op.pos, start - dlen);
        if (op.pos < end) end = Math.max(op.pos, end - dlen);
      }
    }
    state.edRev = Math.max(state.edRev, msg.revision || state.edRev);
    $('edRevPill').textContent = `REV ${state.edRev}`;
    state.edApplyingRemote = true;
    ta.value = cur;
    state.edLastText = cur;
    ta.setSelectionRange(Math.min(start, cur.length), Math.min(end, cur.length));
    state.edApplyingRemote = false;
    updateGutter();
  }

  const JAVA_TOKEN_RE = /(\/\/[^\n]*|\/\*[\s\S]*?\*\/)|("(?:\\.|[^"\\])*")|(@[A-Za-z_]\w*)|\b(package|import|public|private|protected|class|interface|record|enum|extends|implements|static|final|void|return|new|try|catch|finally|throw|throws|if|else|for|while|switch|case|break|continue|boolean|int|long|double|float|byte|char|String|var|true|false|null|function|const|let|async|await|SELECT|FROM|WHERE|INSERT|UPDATE|DELETE|JOIN)\b|(\b\d+(?:\.\d+)?\b)/g;

  function highlightCode(text) {
    const isCode = state.edDocType === 'CODE' || /\.(java|js|ts|py|sql|c|cpp|cs|json)$/i.test(state.edDocName || '');
    if (!isCode) return escapeHtml(text) + (text.endsWith('\n') ? ' ' : '');
    let out = '';
    let last = 0;
    JAVA_TOKEN_RE.lastIndex = 0;
    let m;
    while ((m = JAVA_TOKEN_RE.exec(text)) !== null) {
      out += escapeHtml(text.slice(last, m.index));
      const tok = escapeHtml(m[0]);
      if (m[1]) out += `<span class="tok-com">${tok}</span>`;
      else if (m[2]) out += `<span class="tok-str">${tok}</span>`;
      else if (m[3]) out += `<span class="tok-ann">${tok}</span>`;
      else if (m[4]) out += `<span class="tok-kw">${tok}</span>`;
      else if (m[5]) out += `<span class="tok-num">${tok}</span>`;
      else out += tok;
      last = JAVA_TOKEN_RE.lastIndex;
    }
    out += escapeHtml(text.slice(last));
    if (text.endsWith('\n')) out += ' ';
    return out;
  }

  function updateGutter() {
    const lines = (state.edLastText.match(/\n/g) || []).length + 1;
    let out = '';
    for (let i = 1; i <= lines; i++) out += i + (i < lines ? '\n' : '');
    $('edGutter').textContent = out;
    $('edHighlightCode').innerHTML = highlightCode(state.edLastText);
  }

  function caretLineCol(text, pos) {
    const slice = text.slice(0, pos);
    const line = (slice.match(/\n/g) || []).length + 1;
    const col = pos - slice.lastIndexOf('\n');
    return { line, col };
  }

  function sendEditorCursor() {
    if (state.edDocId <= 0) return;
    const ta = $('edTextarea');
    const caret = ta.selectionStart || 0;
    const { line, col } = caretLineCol(ta.value, caret);
    sendRaw({ type: 'CURSOR_MOVE', docId: state.edDocId, caret, line, col });
  }

  function renderCursors() {
    const wrap = $('edCursors');
    if (!state.edCursors.size) {
      wrap.innerHTML = `<span class="muted">Con trỏ: -</span>`;
      return;
    }
    wrap.innerHTML = [...state.edCursors.entries()].map(([u, info]) => {
      const c = typeof info === 'object' ? info.color : '#8B5CF6';
      const label = typeof info === 'object' ? `${u} D${info.line}:${info.col}` : `${u}@${info}`;
      return `<span class="cursor-pill" style="border-color:${escapeHtml(c)}"><i style="background:${escapeHtml(c)}"></i>${escapeHtml(label)}</span>`;
    }).join('');
  }

  function renderChatHistory(messages) {
    const box = $('chatMessages');
    box.innerHTML = '';
    if (!messages || !messages.length) {
      box.innerHTML = `<div class="chat-empty">Chưa có tin nhắn nào cho tài liệu này.</div>`;
      return;
    }
    for (const m of messages) appendChatMsg(m);
  }

  function playAlertChime() {
    try {
      const ctx = new (window.AudioContext || window.webkitAudioContext)();
      const osc = ctx.createOscillator();
      const g = ctx.createGain();
      osc.type = 'sine';
      osc.frequency.setValueAtTime(660, ctx.currentTime);
      osc.frequency.exponentialRampToValueAtTime(880, ctx.currentTime + 0.12);
      g.gain.setValueAtTime(0.06, ctx.currentTime);
      g.gain.exponentialRampToValueAtTime(0.001, ctx.currentTime + 0.25);
      osc.connect(g); g.connect(ctx.destination);
      osc.start(); osc.stop(ctx.currentTime + 0.26);
    } catch (_) {}
  }

  async function loadAdminAlerts() {
    try {
      const r = await request({ type: 'ALERTS_LIST' });
      state.adminAlerts = (r.alerts || []).map(a => ({ ...a, unread: false }));
      renderAdminAlerts();
    } catch (_) {}
  }

  function renderAdminAlerts() {
    const badge = $('adminBellBadge');
    badge.textContent = state.adminUnread > 9 ? '9+' : String(state.adminUnread);
    badge.classList.toggle('hidden', state.adminUnread <= 0);
    const list = $('adminAlertList');
    if (!state.adminAlerts.length) {
      list.innerHTML = `<div class="chat-empty">Chưa có thông báo nào.</div>`;
      return;
    }
    list.innerHTML = state.adminAlerts.slice(0, 30).map(a => {
      const ac = String(a.action || '');
      const ico = ac.includes('UPLOAD') ? '↑' : ac === 'EDIT' ? '✎' : ac.includes('VER_') ? '✓' : ac === 'PERM_SET' ? '⚙' : '+';
      const cls = ac.includes('UPLOAD') ? 'UPLOAD' : '';
      return `<div class="alert-item ${a.unread ? 'unread' : ''}">
        <div class="alert-ico ${cls}">${ico}</div>
        <div class="alert-body">
          <div class="alert-msg">${escapeHtml(a.message || '')}</div>
          <div class="alert-time">${escapeHtml(a.time || '')}</div>
        </div>
      </div>`;
    }).join('');
  }

  function appendChatMsg(msg) {
    const box = $('chatMessages');
    const empty = box.querySelector('.chat-empty');
    if (empty) empty.remove();
    const row = document.createElement('div');
    row.className = 'chat-msg';
    const color = msg.color || '#3B82F6';
    const initial = (msg.username || 'U')[0].toUpperCase();
    row.innerHTML = `
      <div class="chat-av" style="background:${escapeHtml(color)}">${escapeHtml(initial)}</div>
      <div class="chat-bubble">
        <div class="chat-meta"><strong style="color:${escapeHtml(color)}">${escapeHtml(msg.username || '')}</strong><span class="muted">${escapeHtml(msg.time || '')}</span></div>
        <div class="chat-text">${escapeHtml(msg.text || '')}</div>
      </div>`;
    box.appendChild(row);
    box.scrollTop = box.scrollHeight;
  }

  async function pickLocalFolder() {
    if (window.showDirectoryPicker) {
      try {
        const dirHandle = await window.showDirectoryPicker();
        const files = [];
        for await (const [, entry] of dirHandle.entries()) {
          if (entry.kind === 'file') {
            files.push(await entry.getFile());
          }
        }
        state.localFolderName = dirHandle.name;
        state.localFiles = files.sort((a, b) => a.name.localeCompare(b.name));
        showLocalPane();
        return;
      } catch (err) {
        if (err && err.name === 'AbortError') return;
      }
    }
    $('inpLocalDirFallback').click();
  }

  function showLocalPane() {
    $('localFolderName').textContent = `${state.localFolderName} (${state.localFiles.length} file)`;
    $('localPane').classList.remove('hidden');
    $('filesSplit').classList.add('dual');
    renderLocalFiles();
  }

  function renderLocalFiles() {
    const q = $('inpLocalFilter').value.trim().toLowerCase();
    const tbody = $('localTbody');
    tbody.innerHTML = '';
    const list = state.localFiles.filter(f => !q || f.name.toLowerCase().includes(q));
    if (!list.length) {
      tbody.innerHTML = `<tr><td colspan="3" style="text-align:center;color:var(--text-muted);padding:18px;">Không có file nào</td></tr>`;
      return;
    }
    for (const f of list) {
      const tr = document.createElement('tr');
      const tdName = document.createElement('td');
      tdName.textContent = f.name;
      const tdSize = document.createElement('td');
      tdSize.className = 'num muted';
      tdSize.style.fontFamily = 'var(--font-mono)';
      tdSize.textContent = formatSize(f.size);
      const tdAct = document.createElement('td');
      tdAct.className = 'right';
      tdAct.appendChild(makeBtn('Upload →', 'btn btn-primary btn-xs', () => uploadFile(f)));
      tr.append(tdName, tdSize, tdAct);
      tbody.appendChild(tr);
    }
  }

  // ===== WHITEBOARD =====
  async function openWbDoc(docId) {
    if (!docId || docId <= 0) return;
    if (state.wbDocId > 0 && state.wbDocId !== docId) {
      sendRaw({ type: 'UNSUBSCRIBE', topic: `wb:${state.wbDocId}` });
    }
    try {
      const resp = await request({ type: 'SUBSCRIBE', topic: `wb:${docId}` });
      state.wbDocId = resp.docId;
      state.wbDocName = resp.docName;
      state.wbPerm = resp.permission || 'VIEWER';
      state.wbElements = resp.elements || [];
      $('selWbDoc').value = String(docId);
      $('wbPermPill').textContent = state.wbPerm;
      $('wbPermPill').className = `pill ${state.wbPerm}`;
      const writable = state.wbPerm === 'OWNER' || state.wbPerm === 'EDITOR';
      $('btnWbUndo').disabled = !writable;
      $('btnWbClear').disabled = !writable;
      $('btnWbShare').disabled = false;
      $('btnWbShare').classList.toggle('hidden', !isAdmin());
      $('wbPresence').textContent = `● Đang cộng tác (${(resp.users || []).length}): ${(resp.users || []).join(', ')}`;
      renderAvatarStack('wbAvatarStack', resp.users || []);
      redrawWb();
    } catch (err) {
      toast('Không mở được bảng trắng: ' + err.message, 'err');
    }
  }

  function wbWritable() {
    return state.wbDocId > 0 && (state.wbPerm === 'OWNER' || state.wbPerm === 'EDITOR');
  }

  function redrawWb() {
    const canvas = $('wbCanvas');
    const ctx = canvas.getContext('2d');
    ctx.clearRect(0, 0, canvas.width, canvas.height);
    for (const el of state.wbElements) drawShape(ctx, el);
    if (state.wbDragging && state.wbStart && state.wbCur) {
      const width = Number($('wbWidth').value) || 3;
      const geo = state.wbTool === 'PEN'
        ? { pts: state.wbPenPts }
        : { x1: state.wbStart.x, y1: state.wbStart.y, x2: state.wbCur.x, y2: state.wbCur.y };
      drawShape(ctx, { shapeType: state.wbTool, geometryJson: JSON.stringify(geo), strokeColor: state.wbColor, strokeWidth: width });
    }
  }

  function drawShape(ctx, el) {
    let geo = {};
    try { geo = JSON.parse(el.geometryJson || '{}'); } catch (_) {}
    ctx.save();
    ctx.strokeStyle = el.strokeColor || '#1D4ED8';
    ctx.fillStyle = el.strokeColor || '#0F172A';
    ctx.lineWidth = el.strokeWidth || 2;
    ctx.lineCap = 'round';
    ctx.lineJoin = 'round';
    if (el.shapeType === 'PEN') {
      const pts = geo.pts || [];
      if (pts.length > 1) {
        ctx.beginPath();
        ctx.moveTo(pts[0][0], pts[0][1]);
        for (let i = 1; i < pts.length; i++) ctx.lineTo(pts[i][0], pts[i][1]);
        ctx.stroke();
      }
    } else if (el.shapeType === 'LINE') {
      ctx.beginPath();
      ctx.moveTo(geo.x1, geo.y1);
      ctx.lineTo(geo.x2, geo.y2);
      ctx.stroke();
    } else if (el.shapeType === 'RECT') {
      const x = Math.min(geo.x1, geo.x2), y = Math.min(geo.y1, geo.y2);
      const w = Math.abs(geo.x2 - geo.x1), h = Math.abs(geo.y2 - geo.y1);
      ctx.beginPath();
      if (ctx.roundRect) ctx.roundRect(x, y, w, h, 8);
      else ctx.rect(x, y, w, h);
      ctx.stroke();
    } else if (el.shapeType === 'OVAL') {
      const cx = (geo.x1 + geo.x2) / 2, cy = (geo.y1 + geo.y2) / 2;
      const rx = Math.abs(geo.x2 - geo.x1) / 2, ry = Math.abs(geo.y2 - geo.y1) / 2;
      ctx.beginPath(); ctx.ellipse(cx, cy, rx, ry, 0, 0, Math.PI * 2); ctx.stroke();
    } else if (el.shapeType === 'TEXT') {
      ctx.font = 'bold 14px "Segoe UI", sans-serif';
      ctx.fillText(geo.text || '', geo.x1 || 0, geo.y1 || 0);
    }
    ctx.restore();
  }

  function canvasPt(ev) {
    const r = $('wbCanvas').getBoundingClientRect();
    return { x: Math.round(ev.clientX - r.left), y: Math.round(ev.clientY - r.top) };
  }

  function pushWbElement(el) {
    state.wbElements.push(el);
    redrawWb();
    request({ type: 'WB_OP', docId: state.wbDocId, element: el }).catch(err => toast(err.message, 'err'));
  }

  function deleteWbElement(el) {
    if (!el || !wbWritable()) return;
    const tombstone = { ...el, deleted: true };
    state.wbElements = state.wbElements.filter(x => x.elementUuid !== el.elementUuid);
    redrawWb();
    request({ type: 'WB_OP', docId: state.wbDocId, element: tombstone }).catch(err => toast(err.message, 'err'));
  }

  function undoLastWbElement() {
    if (!wbWritable() || !state.wbElements.length) return;
    const last = state.wbElements[state.wbElements.length - 1];
    deleteWbElement(last);
    toast('Đã hoàn tác nét vừa vẽ', 'info');
  }

  function distToSegment(px, py, x1, y1, x2, y2) {
    const dx = x2 - x1, dy = y2 - y1;
    const lenSq = dx * dx + dy * dy;
    if (lenSq === 0) return Math.hypot(px - x1, py - y1);
    const t = Math.max(0, Math.min(1, ((px - x1) * dx + (py - y1) * dy) / lenSq));
    return Math.hypot(px - (x1 + t * dx), py - (y1 + t * dy));
  }

  function hitTestWb(el, px, py) {
    let geo = {};
    try { geo = JSON.parse(el.geometryJson || '{}'); } catch (_) { return false; }
    const pad = Math.max(10, (el.strokeWidth || 2) + 8);
    if (el.shapeType === 'PEN') {
      const pts = geo.pts || [];
      for (let i = 1; i < pts.length; i++) {
        if (distToSegment(px, py, pts[i - 1][0], pts[i - 1][1], pts[i][0], pts[i][1]) <= pad) return true;
      }
      return pts.length === 1 && Math.hypot(px - pts[0][0], py - pts[0][1]) <= pad;
    }
    if (el.shapeType === 'LINE') {
      return distToSegment(px, py, geo.x1, geo.y1, geo.x2, geo.y2) <= pad;
    }
    if (el.shapeType === 'RECT' || el.shapeType === 'OVAL') {
      const x1 = Math.min(geo.x1, geo.x2) - pad, x2 = Math.max(geo.x1, geo.x2) + pad;
      const y1 = Math.min(geo.y1, geo.y2) - pad, y2 = Math.max(geo.y1, geo.y2) + pad;
      return px >= x1 && px <= x2 && py >= y1 && py <= y2;
    }
    if (el.shapeType === 'TEXT') {
      const w = Math.max(60, (geo.text || '').length * 9);
      return px >= (geo.x1 - 6) && px <= (geo.x1 + w) && py >= (geo.y1 - 20) && py <= (geo.y1 + 8);
    }
    return false;
  }

  function eraseAt(px, py) {
    for (let i = state.wbElements.length - 1; i >= 0; i--) {
      if (hitTestWb(state.wbElements[i], px, py)) {
        deleteWbElement(state.wbElements[i]);
        return;
      }
    }
  }

  const AV_COLORS = ['#3B82F6', '#10B981', '#F59E0B', '#EC4899', '#8B5CF6', '#06B6D4', '#F97316', '#22C55E'];
  function colorForUser(name) {
    let h = 0;
    for (let i = 0; i < (name || '').length; i++) h = (h * 31 + name.charCodeAt(i)) | 0;
    return AV_COLORS[Math.abs(h) % AV_COLORS.length];
  }

  function renderAvatarStack(elId, users) {
    const el = $(elId);
    if (!el) return;
    if (!users || !users.length) { el.innerHTML = ''; return; }
    const shown = users.slice(0, 4);
    const more = users.length - shown.length;
    el.innerHTML = shown.map(u => {
      const c = colorForUser(u);
      return `<span class="av-chip" style="background:${c}" title="${escapeHtml(u)} (đang trong file này)">${escapeHtml(String(u)[0].toUpperCase())}</span>`;
    }).join('') + (more > 0 ? `<span class="av-chip av-more" title="${escapeHtml(users.slice(4).join(', '))}">+${more}</span>` : '');
  }

  function formatDuration(totalSec) {
    const s = Math.max(0, Math.floor(totalSec || 0));
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const sec = s % 60;
    const pad = n => String(n).padStart(2, '0');
    return h > 0 ? `${h}g ${pad(m)}p ${pad(sec)}s` : `${pad(m)}p ${pad(sec)}s`;
  }

  async function refreshMemberStats() {
    if (!isAdmin() || !state.token) return;
    try {
      const resp = await request({ type: 'MEMBER_STATS' });
      state.memberStats = resp.members || [];
      renderMemberStats();
    } catch (_) {}
  }

  function renderMemberStats() {
    const tbody = $('memberStatsTbody');
    if (!tbody) return;
    const onlineCnt = state.memberStats.filter(m => m.online).length;
    $('memberOnlineCount').textContent = `${onlineCnt} trực tuyến`;
    tbody.innerHTML = state.memberStats.map(m => {
      const stPill = m.online
        ? `<span class="pill green">● Trực tuyến</span>`
        : `<span class="pill gray">● Ngoại tuyến</span>`;
      return `<tr>
        <td><span class="av-chip" style="background:${escapeHtml(m.color || colorForUser(m.username))};width:24px;height:24px;font-size:10px;margin:0 7px 0 0;vertical-align:middle">${escapeHtml((m.username || 'U')[0].toUpperCase())}</span><strong>${escapeHtml(m.fullName || m.username)}</strong> <span class="muted">(${escapeHtml(m.username)})</span></td>
        <td><span class="pill ${m.roleCode === 'ADMIN' ? 'OWNER' : 'EDITOR'}">${escapeHtml(m.roleCode)}</span></td>
        <td>${stPill}</td>
        <td style="font-family:var(--font-mono);color:#93c5fd">${formatDuration(m.activeSeconds)}</td>
        <td class="muted" style="font-family:var(--font-mono)">${escapeHtml(m.lastIp || '-')}</td>
      </tr>`;
    }).join('');
  }

  // ===== AUDIT LOG =====
  async function refreshAudit() {
    if (!state.token) return;
    try {
      const resp = await request({ type: 'AUDIT_LIST' });
      const tbody = $('auditTbody');
      tbody.innerHTML = '';
      for (const a of (resp.logs || [])) {
        const tr = document.createElement('tr');
        tr.innerHTML = `
          <td class="muted">${escapeHtml(shortTime(a.createdAt))}</td>
          <td><strong>${escapeHtml(a.username)}</strong></td>
          <td><span class="pill ${escapeHtml(a.action)}">${escapeHtml(a.action)}</span></td>
          <td style="font-family:var(--font-mono);color:#93c5fd">${escapeHtml(a.ip)}</td>
          <td class="muted">${escapeHtml(a.detail)}</td>`;
        tbody.appendChild(tr);
      }
    } catch (_) {}
  }

  async function saveTextToLocalFile(suggestedName, content) {
    if (window.showSaveFilePicker) {
      try {
        const handle = await window.showSaveFilePicker({ suggestedName });
        const w = await handle.createWritable();
        await w.write(content);
        await w.close();
        toast(`Đã lưu "${handle.name}" về máy thành công!`, 'ok');
        return;
      } catch (err) {
        if (err && err.name === 'AbortError') return;
      }
    }
    const blob = new Blob([content], { type: 'text/plain;charset=utf-8' });
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = suggestedName;
    document.body.appendChild(a); a.click(); a.remove();
    setTimeout(() => URL.revokeObjectURL(a.href), 1500);
    toast(`Đã tải "${suggestedName}" về thư mục Downloads!`, 'ok');
  }

  // ===== VERSION HISTORY & DIFF MODAL =====
  async function openVersionModal() {
    if (state.edDocId <= 0) return;
    state.verDocId = state.edDocId;
    state.verSelectedId = -1;
    state.verSelectedContent = '';
    $('verModalTitle').textContent = `Lịch sử phiên bản & Diff — ${state.edDocName}`;
    $('verMetaBar').classList.add('hidden');
    $('btnDownloadVer').disabled = true;
    $('btnDoRollback').disabled = true;
    $('diffView').textContent = 'Chọn một phiên bản để xem ghi chú & thay đổi...';
    $('modalVersions').classList.remove('hidden');
    try {
      const resp = await request({ type: 'VER_LIST', docId: state.verDocId });
      const tbody = $('verTbody');
      tbody.innerHTML = '';
      const list = resp.versions || [];
      let firstTr = null, firstV = null;
      for (const v of list) {
        const tr = document.createElement('tr');
        tr.innerHTML = `<td><strong>v${v.versionNumber}</strong></td><td>r${v.revisionNumber}</td><td>${escapeHtml(v.authorName)}</td><td class="muted">${escapeHtml(v.commitMessage)}</td>`;
        tr.onclick = () => selectVersionRow(tr, v);
        tbody.appendChild(tr);
        if (!firstTr) { firstTr = tr; firstV = v; }
      }
      if (firstTr && firstV) selectVersionRow(firstTr, firstV);
    } catch (err) { toast(err.message, 'err'); }
  }

  function renderSelectedVersionView() {
    if (state.verMode === 'full') {
      $('diffView').textContent = state.verSelectedContent || '(Phiên bản trống)';
    } else {
      renderDiffHtml(state.verSelectedContent || '', state.edLastText);
    }
  }

  async function selectVersionRow(tr, v) {
    document.querySelectorAll('#verTbody tr').forEach(r => r.classList.remove('selected'));
    tr.classList.add('selected');
    state.verSelectedId = v.versionId;
    state.verSelectedNum = v.versionNumber;
    const writable = state.edPerm === 'OWNER' || state.edPerm === 'EDITOR';
    $('btnDoRollback').disabled = !writable;
    $('btnDownloadVer').disabled = false;
    $('verMetaBar').classList.remove('hidden');
    $('verMetaNote').textContent = `Ghi chú: "${v.commitMessage || '(không có)'}"`;
    $('verMetaSub').textContent = `Phiên bản v${v.versionNumber} (r${v.revisionNumber}) • Tác giả: ${v.authorName || '?'} • ${shortTime(v.createdAt)}`;
    try {
      const resp = await request({ type: 'VER_GET', versionId: v.versionId });
      state.verSelectedContent = resp.content || '';
      renderSelectedVersionView();
    } catch (err) { $('diffView').textContent = err.message; }
  }

  function renderDiffHtml(oldText, newText) {
    const a = oldText ? oldText.split('\n') : [];
    const b = newText ? newText.split('\n') : [];
    const n = a.length, m = b.length;
    const lines = [];
    if (n * m > 200000) {
      a.forEach(l => lines.push(['rem', l]));
      b.forEach(l => lines.push(['add', l]));
    } else {
      const dp = Array.from({ length: n + 1 }, () => new Int32Array(m + 1));
      for (let i = n - 1; i >= 0; i--) {
        for (let j = m - 1; j >= 0; j--) {
          dp[i][j] = a[i] === b[j] ? dp[i + 1][j + 1] + 1 : Math.max(dp[i + 1][j], dp[i][j + 1]);
        }
      }
      let i = 0, j = 0;
      while (i < n && j < m) {
        if (a[i] === b[j]) { lines.push(['eq', a[i]]); i++; j++; }
        else if (dp[i + 1][j] >= dp[i][j + 1]) lines.push(['rem', a[i++]]);
        else lines.push(['add', b[j++]]);
      }
      while (i < n) lines.push(['rem', a[i++]]);
      while (j < m) lines.push(['add', b[j++]]);
    }
    const dv = $('diffView');
    dv.innerHTML = lines.map(([k, txt]) => {
      const pfx = k === 'add' ? '+ ' : k === 'rem' ? '- ' : '  ';
      return `<div class="diff-line ${k}">${escapeHtml(pfx + txt)}</div>`;
    }).join('');
  }

  async function doRollback() {
    if (state.verSelectedId <= 0) return;
    if (!confirm(`Khôi phục về phiên bản v${state.verSelectedNum}?`)) return;
    try {
      await request({ type: 'VER_ROLLBACK', docId: state.verDocId, versionId: state.verSelectedId });
      $('modalVersions').classList.add('hidden');
      toast(`Đã khôi phục về v${state.verSelectedNum}!`, 'ok');
    } catch (err) { toast(err.message, 'err'); }
  }

  // ===== SHARE MODAL (ADMIN ONLY) =====
  async function openShareModal(docId, docName) {
    if (!isAdmin()) {
      toast('Chỉ tài khoản ADMIN mới được chỉnh phân quyền.', 'err');
      return;
    }
    if (!docId || docId <= 0) return;
    state.shareDocId = docId;
    $('shareModalTitle').textContent = `Phân quyền RBAC — ${docName}`;
    $('modalShare').classList.remove('hidden');
    await loadShareData();
  }

  async function loadShareData() {
    try {
      const resp = await request({ type: 'PERM_LIST', docId: state.shareDocId });
      $('btnSavePerm').disabled = !resp.canShare;
      $('selPermUser').disabled = !resp.canShare;
      $('selPermCode').disabled = !resp.canShare;
      $('permTbody').innerHTML = (resp.permissions || []).map(p =>
        `<tr><td><strong>${escapeHtml(p.username)}</strong></td><td class="muted">${escapeHtml(p.fullName)}</td><td><span class="pill ${p.permCode}">${p.permCode}</span></td></tr>`
      ).join('');
      $('selPermUser').innerHTML = (resp.users || []).map(u =>
        `<option value="${u.userId}">${escapeHtml(u.username)} — ${escapeHtml(u.fullName)}</option>`
      ).join('');
    } catch (err) { toast(err.message, 'err'); }
  }

  async function saveSharePerm() {
    try {
      await request({
        type: 'PERM_SET',
        docId: state.shareDocId,
        userId: Number($('selPermUser').value),
        permCode: $('selPermCode').value
      });
      await loadShareData();
      toast('Đã cập nhật quyền thành công!', 'ok');
    } catch (err) { toast('Từ chối: ' + err.message, 'err'); }
  }

  // ===== WIRE EVENTS =====
  document.addEventListener('DOMContentLoaded', () => {
    loadServerConfig();

    document.querySelectorAll('.chip').forEach(btn => {
      btn.onclick = () => {
        document.querySelectorAll('.chip').forEach(c => c.classList.remove('active'));
        btn.classList.add('active');
        $('inpUsername').value = btn.dataset.user;
        $('inpPassword').value = btn.dataset.pass;
      };
    });

    $('btnToggleAuthMode').onclick = () => {
      state.registerMode = !state.registerMode;
      $('registerFields').classList.toggle('hidden', !state.registerMode);
      $('authTitle').textContent = state.registerMode ? 'Tạo tài khoản mới' : 'Đăng nhập hệ thống';
      $('btnAuthSubmit').textContent = state.registerMode ? 'Đăng ký & Vào' : 'Đăng nhập';
      $('btnToggleAuthMode').textContent = state.registerMode ? 'Quay lại đăng nhập' : 'Tạo tài khoản mới';
    };

    $('authForm').onsubmit = submitAuth;
    $('btnLogout').onclick = logout;
    document.querySelectorAll('.nav-btn').forEach(b => b.onclick = () => switchView(b.dataset.view));

    $('inpFileFilter').oninput = renderFiles;
    $('btnRefreshFiles').onclick = refreshFiles;
    $('btnRemoteUp').onclick = () => { state.parentDocId = state.parentStack.length ? state.parentStack.pop() : null; refreshFiles(); };
    $('btnUploadTrigger').onclick = () => $('inpFileUpload').click();
    $('inpFileUpload').onchange = (e) => { uploadFile(e.target.files[0]); e.target.value = ''; };
    $('btnPickLocalDir').onclick = pickLocalFolder;
    $('inpLocalDirFallback').onchange = (e) => {
      const list = [...(e.target.files || [])];
      if (!list.length) return;
      const rel = list[0].webkitRelativePath || '';
      state.localFolderName = rel.includes('/') ? rel.split('/')[0] : 'Thư mục máy';
      state.localFiles = list.sort((a, b) => a.name.localeCompare(b.name));
      showLocalPane();
      e.target.value = '';
    };
    $('inpLocalFilter').oninput = renderLocalFiles;
    $('btnCloseLocal').onclick = () => {
      $('localPane').classList.add('hidden');
      $('filesSplit').classList.remove('dual');
    };
    $('btnNewFolder').onclick = createFolder;
    $('btnNewCollab').onclick = () => $('modalNewDoc').classList.remove('hidden');

    // Drag-and-drop upload
    const dz = $('dropZone');
    dz.addEventListener('dragover', e => { e.preventDefault(); dz.classList.add('drag-over'); });
    dz.addEventListener('dragleave', () => dz.classList.remove('drag-over'));
    dz.addEventListener('drop', e => {
      e.preventDefault(); dz.classList.remove('drag-over');
      if (e.dataTransfer.files?.length) uploadFile(e.dataTransfer.files[0]);
    });

    const DOC_EXT_MAP = {
      CODE: '.java', TEXT: '.txt', WORD: '.docx', PDF: '.pdf', EXCEL: '.xlsx', POWERPOINT: '.pptx', WHITEBOARD: '.wb'
    };
    $('selNewDocType').onchange = (e) => {
      const ext = DOC_EXT_MAP[e.target.value] || '.txt';
      const cur = $('inpNewDocName').value.trim();
      const base = cur ? cur.replace(/\.[^.]+$/, '') : 'TaiLieu';
      $('inpNewDocName').value = base + ext;
    };
    $('newDocForm').onsubmit = async (e) => {
      e.preventDefault();
      const name = $('inpNewDocName').value.trim();
      const type = $('selNewDocType').value;
      const starter = type === 'CODE' ? '// Code cộng tác thời gian thực\npublic class Demo {\n}\n'
        : type === 'TEXT' ? 'Ghi chú cộng tác nhóm...\n'
        : type === 'WORD' ? 'Tài liệu Word tạo từ CollabCommander (CMP180).'
        : '';
      try {
        await request({ type: 'DOC_CREATE', workspaceId: state.workspaceId, parentDocId: state.parentDocId, docName: name, docType: type, content: starter });
        $('modalNewDoc').classList.add('hidden');
        refreshFiles();
      } catch (err) { toast(err.message, 'err'); }
    };

    // Editor
    $('selEditorDoc').onchange = (e) => openEditorDoc(Number(e.target.value));
    $('edTextarea').addEventListener('input', onEditorInput);
    $('edTextarea').addEventListener('scroll', () => {
      const ta = $('edTextarea');
      $('edGutter').scrollTop = ta.scrollTop;
      $('edHighlight').scrollTop = ta.scrollTop;
      $('edHighlight').scrollLeft = ta.scrollLeft;
    });
    $('edTextarea').addEventListener('keyup', sendEditorCursor);
    $('edTextarea').addEventListener('click', sendEditorCursor);
    $('chatForm').onsubmit = async (e) => {
      e.preventDefault();
      const text = $('inpChatText').value.trim();
      if (!text || state.edDocId <= 0) return;
      $('inpChatText').value = '';
      try {
        await request({ type: 'CHAT_SEND', docId: state.edDocId, text });
      } catch (err) { toast('Gửi chat lỗi: ' + err.message, 'err'); }
    };
    $('edTextarea').addEventListener('keydown', (e) => {
      if (e.key === 'Tab') {
        e.preventDefault();
        const ta = e.target;
        const s = ta.selectionStart, end = ta.selectionEnd;
        ta.value = ta.value.slice(0, s) + '    ' + ta.value.slice(end);
        ta.selectionStart = ta.selectionEnd = s + 4;
        onEditorInput();
      }
    });
    $('btnSaveSnap').onclick = () => {
      if (state.edDocId <= 0) return;
      $('inpSaveNote').value = '';
      $('modalSaveNote').classList.remove('hidden');
      setTimeout(() => $('inpSaveNote').focus(), 40);
    };
    $('saveNoteForm').onsubmit = async (e) => {
      e.preventDefault();
      const note = $('inpSaveNote').value.trim();
      if (!note || state.edDocId <= 0) return;
      $('modalSaveNote').classList.add('hidden');
      try {
        const resp = await request({ type: 'VER_SAVE', docId: state.edDocId, message: note });
        toast(`Đã lưu v${resp.version.versionNumber} — "${note}"`, 'ok');
      } catch (err) { toast(err.message, 'err'); }
    };
    $('btnSaveLocal').onclick = () => {
      if (state.edDocId <= 0) return;
      if (state.edDocType === 'PDF' || state.edDocType === 'WORD') {
        downloadDoc({ docId: state.edDocId, docName: state.edDocName });
        return;
      }
      saveTextToLocalFile(state.edDocName || 'document.txt', state.edLastText);
    };
    $('btnDownloadVer').onclick = () => {
      if (state.verSelectedId <= 0) return;
      const base = (state.edDocName || 'document.txt').replace(/(\.[^.]+)$/, `_v${state.verSelectedNum}$1`);
      saveTextToLocalFile(base === state.edDocName ? `${base}_v${state.verSelectedNum}` : base, state.verSelectedContent);
    };
    $('btnVerHistory').onclick = openVersionModal;
    $('btnVerModeDiff').onclick = () => {
      state.verMode = 'diff';
      $('btnVerModeDiff').classList.add('active-tab');
      $('btnVerModeFull').classList.remove('active-tab');
      renderSelectedVersionView();
    };
    $('btnVerModeFull').onclick = () => {
      state.verMode = 'full';
      $('btnVerModeFull').classList.add('active-tab');
      $('btnVerModeDiff').classList.remove('active-tab');
      renderSelectedVersionView();
    };
    $('btnDoRollback').onclick = doRollback;
    $('btnEdShare').onclick = () => openShareModal(state.edDocId, state.edDocName);

    // Whiteboard
    $('selWbDoc').onchange = (e) => openWbDoc(Number(e.target.value));
    document.querySelectorAll('.tool-btn').forEach(b => b.onclick = () => {
      state.wbTool = b.dataset.tool;
      document.querySelectorAll('.tool-btn').forEach(x => x.classList.toggle('active', x === b));
    });
    document.querySelectorAll('.swatch').forEach(s => s.onclick = () => {
      state.wbColor = s.dataset.color;
      document.querySelectorAll('.swatch').forEach(x => x.classList.toggle('active', x === s));
    });
    $('btnWbUndo').onclick = undoLastWbElement;
    $('btnWbClear').onclick = () => {
      if (!wbWritable()) return;
      if (confirm('Xóa toàn bộ hình vẽ trên bảng trắng?')) {
        request({ type: 'WB_CLEAR', docId: state.wbDocId }).catch(err => toast(err.message, 'err'));
      }
    };
    $('btnWbShare').onclick = () => openShareModal(state.wbDocId, state.wbDocName);

    window.addEventListener('keydown', (e) => {
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'z'
          && $('view-whiteboard').classList.contains('active')
          && document.activeElement.tagName !== 'INPUT'
          && document.activeElement.tagName !== 'TEXTAREA') {
        e.preventDefault();
        undoLastWbElement();
      }
    });

    const canvas = $('wbCanvas');
    let erasing = false;
    canvas.addEventListener('pointerdown', (e) => {
      if (!wbWritable()) return;
      const pt = canvasPt(e);
      if (state.wbTool === 'ERASER') {
        erasing = true;
        eraseAt(pt.x, pt.y);
        return;
      }
      if (state.wbTool === 'TEXT') {
        const text = prompt('Nhập nội dung chữ:');
        if (text && text.trim()) {
          pushWbElement({
            elementUuid: crypto.randomUUID ? crypto.randomUUID() : 'el-' + Date.now() + Math.random(),
            shapeType: 'TEXT',
            geometryJson: JSON.stringify({ x1: pt.x, y1: pt.y, text: text.trim() }),
            strokeColor: state.wbColor,
            strokeWidth: Number($('wbWidth').value) || 3,
            deleted: false
          });
        }
        return;
      }
      state.wbDragging = true;
      state.wbStart = pt;
      state.wbCur = pt;
      state.wbPenPts = [[pt.x, pt.y]];
    });
    canvas.addEventListener('pointermove', (e) => {
      if (erasing && state.wbTool === 'ERASER') {
        const pt = canvasPt(e);
        eraseAt(pt.x, pt.y);
        return;
      }
      if (!state.wbDragging) return;
      state.wbCur = canvasPt(e);
      if (state.wbTool === 'PEN') state.wbPenPts.push([state.wbCur.x, state.wbCur.y]);
      redrawWb();
    });
    window.addEventListener('pointerup', () => {
      erasing = false;
      if (!state.wbDragging) return;
      state.wbDragging = false;
      const geo = state.wbTool === 'PEN'
        ? { pts: state.wbPenPts }
        : { x1: state.wbStart.x, y1: state.wbStart.y, x2: state.wbCur.x, y2: state.wbCur.y };
      pushWbElement({
        elementUuid: crypto.randomUUID ? crypto.randomUUID() : 'el-' + Date.now() + Math.random(),
        shapeType: state.wbTool,
        geometryJson: JSON.stringify(geo),
        strokeColor: state.wbColor,
        strokeWidth: Number($('wbWidth').value) || 3,
        deleted: false
      });
      state.wbPenPts = [];
    });

    // Network tab
    $('btnCopyLan').onclick = async () => {
      try {
        await navigator.clipboard.writeText($('lanShareUrl').textContent);
        toast('Đã copy link LAN: ' + $('lanShareUrl').textContent, 'ok');
      } catch (_) {
        toast('Copy thủ công: ' + $('lanShareUrl').textContent, 'info');
      }
    };
    $('btnRefreshAudit').onclick = () => { refreshAudit(); if (isAdmin()) refreshMemberStats(); };
    $('btnAddMember').onclick = () => {
      if (!isAdmin()) return;
      $('addMemberForm').reset();
      $('modalAddMember').classList.remove('hidden');
      setTimeout(() => $('inpMemUser').focus(), 40);
    };
    $('addMemberForm').onsubmit = async (e) => {
      e.preventDefault();
      const username = $('inpMemUser').value.trim();
      const password = $('inpMemPass').value;
      const fullName = $('inpMemName').value.trim();
      const email = $('inpMemEmail').value.trim();
      const roleCode = $('selMemRole').value;
      const defaultPerm = $('selMemPerm').value;
      try {
        await request({ type: 'ADMIN_CREATE_USER', username, password, fullName, email, roleCode, defaultPerm });
        $('modalAddMember').classList.add('hidden');
        toast(`Đã cấp tài khoản "${username}" (${roleCode} • mặc định ${defaultPerm})!`, 'ok');
        refreshMemberStats();
        refreshAudit();
      } catch (err) {
        toast('Lỗi tạo tài khoản: ' + err.message, 'err');
      }
    };

    // Share modal + close buttons
    $('btnSavePerm').onclick = saveSharePerm;
    $('btnAdminBell').onclick = (e) => {
      e.stopPropagation();
      $('adminAlertPanel').classList.toggle('hidden');
    };
    $('btnMarkAlertsRead').onclick = () => {
      state.adminUnread = 0;
      state.adminAlerts.forEach(a => a.unread = false);
      renderAdminAlerts();
    };
    document.addEventListener('click', (e) => {
      if (!e.target.closest('#adminBellWrap')) $('adminAlertPanel').classList.add('hidden');
    });
    document.querySelectorAll('[data-close]').forEach(el => {
      el.onclick = () => $(el.dataset.close).classList.add('hidden');
    });
  });
})();
