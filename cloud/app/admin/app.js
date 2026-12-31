(() => {
  const $ = (id) => document.getElementById(id);
  const loginScreen = $('login');
  const appEl = $('app');
  const loginForm = $('login-form');
  const codeInput = $('code-input');
  const loginError = $('login-error');
  const publicEnterBtn = $('public-enter-btn');
  const logoutBtn = $('logout-btn');
  const searchInput = $('search-input');
  const searchBtn = $('search-btn');
  const meetingGrid = $('meeting-grid');
  const cabinetList = $('cabinet-list');
  const detailPanel = $('detail-panel');
  const detailBody = $('detail-body');
  const detailActions = $('detail-actions');
  const toastEl = $('toast');
  const statusPill = $('status-pill');

  let token = localStorage.getItem('meeting_console_token') || '';
  let guestMode = false;
  let profile = null;
  let cabinets = [];
  let meetings = [];
  let publicMeetings = [];
  let activeView = 'all'; // all | public | cabinet | search
  let activeCabinetId = null;
  let searchQuery = '';
  let searchMeta = null;
  let currentDetail = null;
  let detailTab = 'summary';
  let toastTimer = null;

  const STATUS_LABELS = {
    created: '已创建', recording: '录音中', finalizing: '整理中',
    completed: '已完成', interrupted: '已中断', failed: '失败',
  };
  const SUMMARY_LABELS = {
    ready: '纪要已生成', generating: '纪要生成中', not_configured: '未配置纪要模型',
    empty_transcript: '无转写内容', failed: '纪要失败', not_started: '尚未生成',
  };
  const MATCH_LABELS = { keyword: '关键词', semantic: '语义', all: '全部' };

  function escapeHtml(value) {
    return String(value ?? '')
      .replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;')
      .replaceAll('"', '&quot;').replaceAll("'", '&#39;');
  }

  function formatDuration(ms) {
    const total = Math.max(0, Math.floor((ms || 0) / 1000));
    const h = Math.floor(total / 3600);
    const m = Math.floor((total % 3600) / 60);
    const s = total % 60;
    const pad = (n) => String(n).padStart(2, '0');
    return h > 0 ? `${h}:${pad(m)}:${pad(s)}` : `${pad(m)}:${pad(s)}`;
  }

  function formatTime(value) {
    if (!value) return '-';
    const date = new Date(value);
    if (Number.isNaN(date.getTime())) return value;
    return date.toLocaleString('zh-CN', { hour12: false });
  }

  function statusBadge(status) {
    const cls = status === 'completed' ? 'ok' : status === 'failed' ? 'err' : 'warn';
    return `<span class="badge ${cls}">${escapeHtml(STATUS_LABELS[status] || status || '-')}</span>`;
  }

  function summaryBadge(status) {
    const cls = status === 'ready' ? 'ok' : status === 'failed' ? 'err' : 'warn';
    return `<span class="badge ${cls}">${escapeHtml(SUMMARY_LABELS[status] || status || '-')}</span>`;
  }

  function toast(message) {
    toastEl.textContent = message;
    toastEl.classList.remove('hidden');
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(() => toastEl.classList.add('hidden'), 2800);
  }

  function renderMarkdown(markdown) {
    const source = String(markdown || "");
    if (window.marked) {
      const html = window.marked.parse(source, { gfm: true, breaks: true });
      const clean = window.DOMPurify ? window.DOMPurify.sanitize(html) : html;
      return clean
        .replace(/<table>/g, '<div class="table-scroll"><table>')
        .replace(/<\/table>/g, '</table></div>');
    }
    return escapeHtml(source).replace(/\n/g, "<br>");
  }

  function plainPreview(markdown) {
    const source = String(markdown || "").trim();
    if (!source) return "";
    if (window.marked) {
      const html = window.marked.parse(source, { gfm: true, breaks: true });
      const clean = window.DOMPurify ? window.DOMPurify.sanitize(html) : html;
      const container = document.createElement("div");
      container.innerHTML = clean;
      return (container.textContent || "").replace(/\s+/g, " ").trim();
    }
    return source.replace(/[#*`|>\-]/g, " ").replace(/\s+/g, " ").trim();
  }

  async function api(path, options = {}) {
    const headers = Object.assign({}, options.headers || {});
    if (token) headers.Authorization = `Bearer ${token}`;
    if (options.body && !headers['Content-Type']) headers['Content-Type'] = 'application/json';
    const response = await fetch(path, Object.assign({}, options, { headers }));
    if (response.status === 401) {
      logout();
      throw new Error('登录已过期，请重新输入验证码');
    }
    if (!response.ok) {
      let message = `HTTP ${response.status}`;
      try { const body = await response.json(); message = body.detail || message; } catch (_) {}
      throw new Error(message);
    }
    const text = await response.text();
    return text ? JSON.parse(text) : {};
  }

  function renderModeChrome() {
    const searchWrap = document.querySelector('.search-wrap');
    if (searchWrap) searchWrap.style.display = guestMode ? 'none' : '';
    $('new-cabinet-btn').style.display = guestMode ? 'none' : '';
    $('cabinet-nav-section').style.display = guestMode ? 'none' : '';
    $('nav-all-btn').style.display = guestMode ? 'none' : '';
    $('profile-card').style.display = guestMode ? 'none' : '';
    $('nav-title').textContent = guestMode ? '空间' : '会议';
    logoutBtn.textContent = guestMode ? '设备码登录' : '退出';
    statusPill.textContent = guestMode ? '公共空间' : '已连接';
  }

  function showLogin(message = '') {
    guestMode = false;
    renderModeChrome();
    appEl.classList.add('hidden');
    loginScreen.classList.remove('hidden');
    loginError.textContent = message;
    codeInput.focus();
  }

  function logout() {
    token = '';
    profile = null;
    guestMode = false;
    localStorage.removeItem('meeting_console_token');
    detailPanel.classList.add('hidden');
    currentDetail = null;
    showLogin();
  }

  async function enterGuest() {
    token = '';
    profile = null;
    guestMode = true;
    cabinets = [];
    meetings = [];
    publicMeetings = [];
    currentDetail = null;
    localStorage.removeItem('meeting_console_token');
    loginError.textContent = '';
    codeInput.value = '';
    detailPanel.classList.add('hidden');
    loginScreen.classList.add('hidden');
    appEl.classList.remove('hidden');
    activeView = 'public';
    activeCabinetId = null;
    searchQuery = '';
    searchInput.value = '';
    renderModeChrome();
    try {
      await loadAll();
    } catch (error) {
      toast(error.message || '加载公共空间失败');
    }
  }

  async function loadAll() {
    if (guestMode) {
      const publicData = await api('/api/v1/public/meetings?limit=500');
      profile = null;
      cabinets = [];
      meetings = [];
      publicMeetings = publicData.meetings || [];
      renderSidebar();
      await refreshMain();
      return;
    }
    const [profileData, cabinetsData, ownData, publicData] = await Promise.all([
      api('/api/v1/me/profile'),
      api('/api/v1/me/cabinets'),
      api('/api/v1/me/meetings?limit=500'),
      api('/api/v1/public/meetings?limit=500'),
    ]);
    profile = profileData.account;
    cabinets = cabinetsData.cabinets || [];
    meetings = ownData.meetings || [];
    publicMeetings = publicData.meetings || [];
    renderSidebar();
    await refreshMain();
  }

  function renderSidebar() {
    renderModeChrome();
    if (guestMode) {
      $('profile-name').textContent = '公共空间';
      $('profile-code').textContent = '访客模式';
    } else {
      $('profile-name').textContent = profile?.device_name || profile?.device_id || '我的设备';
      $('profile-code').textContent = profile?.verification_code || '--';
    }
    $('count-all').textContent = String(meetings.length);
    $('count-public').textContent = String(publicMeetings.length);
    document.querySelectorAll('.nav-item[data-view]').forEach((btn) => {
      btn.classList.toggle('active', btn.dataset.view === activeView && activeView !== 'search');
    });
    cabinetList.innerHTML = cabinets.length ? cabinets.map((cabinet) => `
      <div class="cabinet-item ${activeView === 'cabinet' && activeCabinetId === cabinet.id ? 'active' : ''}" data-cabinet-id="${escapeHtml(cabinet.id)}">
        <span class="folder-icon">📁</span>
        <span class="cabinet-name" title="${escapeHtml(cabinet.description || '')}">${escapeHtml(cabinet.name)}</span>
        <span class="count">${cabinet.meeting_count || 0}</span>
        <span class="cabinet-actions">
          <button class="mini-btn edit-cabinet" title="编辑">✎</button>
          <button class="mini-btn delete-cabinet" title="删除">🗑</button>
        </span>
      </div>`).join('') : '<div class="muted small" style="padding:6px 9px">还没有文件柜，点击上方＋创建</div>';
    cabinetList.querySelectorAll('.cabinet-item').forEach((node) => {
      node.addEventListener('click', (event) => {
        if (event.target.closest('.cabinet-actions')) return;
        activeView = 'cabinet';
        activeCabinetId = node.dataset.cabinetId;
        searchQuery = '';
        searchInput.value = '';
        renderSidebar();
        refreshMain();
      });
    });
    cabinetList.querySelectorAll('.edit-cabinet').forEach((btn) => {
      btn.addEventListener('click', (event) => { event.stopPropagation(); editCabinet(btn.closest('.cabinet-item').dataset.cabinetId); });
    });
    cabinetList.querySelectorAll('.delete-cabinet').forEach((btn) => {
      btn.addEventListener('click', (event) => { event.stopPropagation(); deleteCabinet(btn.closest('.cabinet-item').dataset.cabinetId); });
    });
  }

  async function createCabinet() {
    const name = prompt('文件柜名称');
    if (!name || !name.trim()) return;
    const description = prompt('文件柜说明（用于 AI 自动归档，可留空）') || '';
    try {
      await api('/api/v1/me/cabinets', { method: 'POST', body: JSON.stringify({ name: name.trim(), description: description.trim() }) });
      toast('文件柜已创建');
      await loadAll();
    } catch (error) { toast(`创建失败：${error.message}`); }
  }

  async function editCabinet(cabinetId) {
    const cabinet = cabinets.find((item) => item.id === cabinetId);
    if (!cabinet) return;
    const name = prompt('文件柜名称', cabinet.name);
    if (!name || !name.trim()) return;
    const description = prompt('文件柜说明（用于 AI 自动归档）', cabinet.description || '') || '';
    try {
      await api(`/api/v1/me/cabinets/${encodeURIComponent(cabinetId)}`, {
        method: 'PUT', body: JSON.stringify({ name: name.trim(), description: description.trim() }),
      });
      toast('文件柜已更新');
      await loadAll();
    } catch (error) { toast(`更新失败：${error.message}`); }
  }

  async function deleteCabinet(cabinetId) {
    const cabinet = cabinets.find((item) => item.id === cabinetId);
    if (!cabinet || !confirm(`删除文件柜「${cabinet.name}」？柜内会议不会被删除，会回到未归档。`)) return;
    try {
      await api(`/api/v1/me/cabinets/${encodeURIComponent(cabinetId)}`, { method: 'DELETE' });
      if (activeCabinetId === cabinetId) { activeView = 'all'; activeCabinetId = null; }
      toast('文件柜已删除');
      await loadAll();
    } catch (error) { toast(`删除失败：${error.message}`); }
  }

  async function refreshMain() {
    let items = [];
    let title = '私有空间';
    let subtitle = '本设备的私有会议记录';
    searchMeta = null;
    if (guestMode || activeView === 'public') {
      title = '公共空间';
      subtitle = '所有设备共享到公共空间的会议记录';
      items = publicMeetings.map(normalizeListItem);
    } else if (activeView === 'cabinet') {
      const cabinet = cabinets.find((item) => item.id === activeCabinetId);
      title = cabinet ? `📁 ${cabinet.name}` : '文件柜';
      subtitle = cabinet?.description || '文件柜中的会议记录';
      try {
        const data = await api(`/api/v1/me/search?q=${encodeURIComponent(searchQuery)}&cabinet_id=${encodeURIComponent(activeCabinetId)}&limit=100`);
        items = data.results || [];
        searchMeta = data;
      } catch (error) { toast(error.message); }
    } else if (activeView === 'search') {
      title = `搜索：${searchQuery}`;
      subtitle = '关键词优先，其次向量语义近似结果';
      try {
        const data = await api(`/api/v1/me/search?q=${encodeURIComponent(searchQuery)}&limit=100`);
        items = data.results || [];
        searchMeta = data;
      } catch (error) { toast(error.message); }
    } else {
      items = meetings.map(normalizeListItem);
    }
    $('view-title').textContent = title;
    $('view-subtitle').textContent = subtitle;
    renderSearchSummary();
    renderCards(items);
  }

  function normalizeListItem(meeting) {
    return Object.assign({}, meeting, { match_type: 'all', snippet: meeting.summary_preview || '' });
  }

  function renderSearchSummary() {
    const el = $('search-summary');
    if (!searchMeta || activeView === 'all' || activeView === 'public') { el.innerHTML = ''; return; }
    const q = searchMeta.query || {};
    const parts = [];
    if ((q.terms || []).length) parts.push(`关键词：${q.terms.map(escapeHtml).join(' + ')}`);
    if ((q.phrases || []).length) parts.push(`强匹配：${q.phrases.map((p) => `“${escapeHtml(p)}”`).join(' ')}`);
    if ((q.excludes || []).length) parts.push(`排除：${q.excludes.map((p) => `-${escapeHtml(p)}`).join(' ')}`);
    parts.push(searchMeta.vector_enabled ? '向量语义检索：已启用' : '向量语义检索：未启用');
    el.innerHTML = parts.join('<br>');
  }

  function renderCards(items) {
    if (!items.length) {
      meetingGrid.innerHTML = '<div class="empty-state"><div class="big">🗂</div><div>暂无会议记录</div></div>';
      return;
    }
    meetingGrid.innerHTML = items.map((meeting) => {
      const matchBadge = meeting.match_type && meeting.match_type !== 'all'
        ? `<span class="badge blue">${escapeHtml(MATCH_LABELS[meeting.match_type] || meeting.match_type)}</span>` : '';
      const cabinetBadge = meeting.cabinet_name
        ? `<span class="badge folder">📁 ${escapeHtml(meeting.cabinet_name)}</span>` : '';
      const publicBadge = meeting.visibility === 'public' ? '<span class="badge ok">公共空间</span>' : '';
      const oaBadge = meeting.oa_task_id ? '<span class="badge ok">OA 已生成</span>' : '';
      return `
        <article class="meeting-card" data-meeting-id="${escapeHtml(meeting.id)}">
          <div class="title">${escapeHtml(meeting.title || '未命名会议')}</div>
          <div class="meta">
            ${statusBadge(meeting.status)}
            ${summaryBadge(meeting.summary_status)}
            ${cabinetBadge}${publicBadge}${oaBadge}${matchBadge}
          </div>
          <div class="preview">${escapeHtml(plainPreview(meeting.snippet || meeting.summary_preview || '') || '暂无纪要')}</div>
          <div class="foot">
            <span>${formatTime(meeting.created_at)}</span>
            <span>${formatDuration(meeting.duration_ms)} · ${meeting.segment_count || 0} 段</span>
          </div>
        </article>`;
    }).join('');
    meetingGrid.querySelectorAll('.meeting-card').forEach((node) => {
      node.addEventListener('click', () => openDetail(node.dataset.meetingId));
    });
  }

  async function openDetail(meetingId) {
    try {
      const endpoint = guestMode ? '/api/v1/public/meetings' : '/api/v1/me/meetings';
      currentDetail = await api(`${endpoint}/${encodeURIComponent(meetingId)}`);
      detailTab = 'summary';
      detailPanel.classList.remove('hidden');
      renderDetail();
    } catch (error) { toast(error.message); }
  }

  function renderDetail() {
    const meeting = currentDetail;
    if (!meeting) return;
    const owner = !!meeting.is_owner;
    const speakerCount = meeting.speaker_count
      || new Set((meeting.segments || []).map((segment) => segment.speaker_id).filter((id) => id != null)).size;
    const cabinetOptions = ['<option value="">未归档</option>']
      .concat(cabinets.map((cabinet) => `<option value="${escapeHtml(cabinet.id)}" ${meeting.cabinet_id === cabinet.id ? 'selected' : ''}>${escapeHtml(cabinet.name)}</option>`))
      .join('');
    detailActions.innerHTML = owner ? `
      <button id="share-btn" class="${meeting.visibility === 'public' ? 'primary-btn' : ''}">${meeting.visibility === 'public' ? '取消公共共享' : '共享到公共空间'}</button>
      <button id="oa-btn">${meeting.oa_task_id ? '重新生成 OA 待办' : '生成 OA 待办（模拟）'}</button>
      <button id="delete-meeting-btn" class="danger-btn">删除会议</button>` : '';
    detailBody.innerHTML = `
      <div class="detail-card">
        <h1 class="detail-title">${escapeHtml(meeting.title || '未命名会议')}</h1>
        <div class="detail-meta">
          ${statusBadge(meeting.status)}
          ${summaryBadge(meeting.summary_status)}
          <span>${formatTime(meeting.created_at)}</span>
          <span>时长 ${formatDuration(meeting.duration_ms)}</span>
          <span>${meeting.segment_count || 0} 段转写</span>
          ${speakerCount ? `<span class="badge">${speakerCount} 位说话人</span>` : ''}
          ${meeting.visibility === 'public' ? '<span class="badge ok">已共享公共空间</span>' : '<span class="badge">私有</span>'}
          ${meeting.cabinet_name ? `<span class="badge folder">📁 ${escapeHtml(meeting.cabinet_name)}</span>` : ''}
          ${meeting.oa_task_id ? `<span class="badge ok">OA ${escapeHtml(meeting.oa_task_id)}</span>` : ''}
          ${meeting.owner_name ? `<span>来源：${escapeHtml(meeting.owner_name)}</span>` : ''}
        </div>
        ${owner ? `
          <div class="action-row">
            <label>文件柜</label>
            <select id="cabinet-select">${cabinetOptions}</select>
            <button id="move-cabinet-btn">移动到此文件柜</button>
            <button id="auto-file-btn" class="primary-btn">AI 自动归档</button>
          </div>` : ''}
        <div class="segmented">
          <button data-tab="audio" class="${detailTab === 'audio' ? 'active' : ''}">录音</button>
          <button data-tab="transcript" class="${detailTab === 'transcript' ? 'active' : ''}">转写</button>
          <button data-tab="summary" class="${detailTab === 'summary' ? 'active' : ''}">纪要</button>
        </div>
        <div id="detail-tab-content"></div>
      </div>`;
    renderDetailTab();
    bindDetailActions(owner);
  }

  function renderDetailTab() {
    const meeting = currentDetail;
    const container = $('detail-tab-content');
    if (!container || !meeting) return;
    document.querySelectorAll('.segmented button').forEach((btn) => {
      btn.classList.toggle('active', btn.dataset.tab === detailTab);
    });
    if (detailTab === 'audio') {
      const audioSrc = guestMode
        ? `/api/v1/public/meetings/${encodeURIComponent(meeting.id)}/audio`
        : `/api/v1/me/meetings/${encodeURIComponent(meeting.id)}/audio?session=${encodeURIComponent(token)}`;
      container.innerHTML = `<div class="audio-shell">
        <p class="muted small">会议录音（WAV，16kHz 单声道）</p>
        <audio controls preload="metadata" src="${audioSrc}"></audio>
      </div>`;
      if (!meeting.audio_file) container.innerHTML = '<p class="muted">暂无录音文件</p>';
    } else if (detailTab === 'transcript') {
      const segments = meeting.segments || [];
      container.innerHTML = segments.length ? segments.map((segment) => `
        <div class="transcript-line">
          <div class="transcript-time">${formatDuration(segment.start_ms)}</div>
          <div class="transcript-text">${segment.speaker_id != null ? `<div class="transcript-speaker">说话人${escapeHtml(String(segment.speaker_id))}</div>` : ''}${escapeHtml(segment.text)}</div>
        </div>`).join('') : '<p class="muted">暂无转写内容</p>';
    } else {
      container.innerHTML = meeting.summary_markdown
        ? `<div class="summary-view">${renderMarkdown(meeting.summary_markdown)}</div>`
        : `<p class="muted">${escapeHtml(SUMMARY_LABELS[meeting.summary_status] || '暂无会议纪要')}${meeting.error ? `：${escapeHtml(meeting.error)}` : ''}</p>`;
    }
  }

  function bindDetailActions(owner) {
    document.querySelectorAll('.segmented button').forEach((btn) => {
      btn.addEventListener('click', () => { detailTab = btn.dataset.tab; renderDetailTab(); });
    });
    if (!owner) return;
    const meeting = currentDetail;
    const shareBtn = $('share-btn');
    if (shareBtn) shareBtn.addEventListener('click', async () => {
      const isPublic = meeting.visibility === 'public';
      try {
        await api(`/api/v1/me/meetings/${encodeURIComponent(meeting.id)}/share`, { method: isPublic ? 'DELETE' : 'POST' });
        toast(isPublic ? '已取消共享' : '已共享到公共空间');
        await reloadAfterChange();
      } catch (error) { toast(error.message); }
    });
    const oaBtn = $('oa-btn');
    if (oaBtn) oaBtn.addEventListener('click', async () => {
      try {
        const result = await api(`/api/v1/me/meetings/${encodeURIComponent(meeting.id)}/oa-task`, { method: 'POST' });
        toast(`${result.message} · ${result.task_id}`);
        await reloadAfterChange();
      } catch (error) { toast(error.message); }
    });
    const deleteBtn = $('delete-meeting-btn');
    if (deleteBtn) deleteBtn.addEventListener('click', async () => {
      if (!confirm('确定删除这场会议的录音、转写和纪要？')) return;
      try {
        await api(`/api/v1/me/meetings/${encodeURIComponent(meeting.id)}`, { method: 'DELETE' });
        detailPanel.classList.add('hidden');
        currentDetail = null;
        toast('会议已删除');
        await loadAll();
      } catch (error) { toast(error.message); }
    });
    const moveBtn = $('move-cabinet-btn');
    if (moveBtn) moveBtn.addEventListener('click', async () => {
      const select = $('cabinet-select');
      try {
        await api(`/api/v1/me/meetings/${encodeURIComponent(meeting.id)}/cabinet`, {
          method: 'PUT', body: JSON.stringify({ cabinet_id: select.value || null }),
        });
        toast(select.value ? '已移动到文件柜' : '已移出文件柜');
        await reloadAfterChange();
      } catch (error) { toast(error.message); }
    });
    const autoBtn = $('auto-file-btn');
    if (autoBtn) autoBtn.addEventListener('click', async () => {
      try {
        const result = await api(`/api/v1/me/meetings/${encodeURIComponent(meeting.id)}/auto-file`, { method: 'POST' });
        toast(result.message || (result.ok ? 'AI 已自动归档' : '未找到合适文件柜'));
        await reloadAfterChange();
      } catch (error) { toast(error.message); }
    });
  }

  async function reloadAfterChange() {
    if (guestMode) {
      await loadAll();
      return;
    }
    const [profileData, cabinetsData, ownData, publicData] = await Promise.all([
      api('/api/v1/me/profile'),
      api('/api/v1/me/cabinets'),
      api('/api/v1/me/meetings?limit=500'),
      api('/api/v1/public/meetings?limit=500'),
    ]);
    profile = profileData.account;
    cabinets = cabinetsData.cabinets || [];
    meetings = ownData.meetings || [];
    publicMeetings = publicData.meetings || [];
    if (currentDetail) {
      currentDetail = await api(`/api/v1/me/meetings/${encodeURIComponent(currentDetail.id)}`);
      renderDetail();
    }
    renderSidebar();
    await refreshMain();
  }

  async function doSearch() {
    if (guestMode) return;
    const query = searchInput.value.trim();
    if (!query) {
      if (activeView === 'cabinet') {
        searchQuery = '';
        await refreshMain();
      } else {
        activeView = 'all';
        activeCabinetId = null;
        searchQuery = '';
        renderSidebar();
        await refreshMain();
      }
      return;
    }
    if (activeView !== 'cabinet') {
      activeView = 'search';
      activeCabinetId = null;
      renderSidebar();
    }
    searchQuery = query;
    await refreshMain();
  }

  loginForm.addEventListener('submit', async (event) => {
    event.preventDefault();
    const code = codeInput.value.trim();
    if (!code) { await enterGuest(); return; }
    if (!/^\d{2}$/.test(code)) { loginError.textContent = '请输入 2 位数字验证码'; return; }
    const response = await fetch('/api/v1/auth/code-login', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ code }),
    });
    if (!response.ok) {
      loginError.textContent = '验证码无效，请检查手机端抽屉菜单中的 2 位验证码';
      return;
    }
    const data = await response.json();
    token = data.token;
    guestMode = false;
    activeView = 'all';
    activeCabinetId = null;
    searchQuery = '';
    searchInput.value = '';
    localStorage.setItem('meeting_console_token', token);
    loginError.textContent = '';
    loginScreen.classList.add('hidden');
    appEl.classList.remove('hidden');
    renderModeChrome();
    await loadAll();
  });

  publicEnterBtn.addEventListener('click', enterGuest);

  document.querySelectorAll('.nav-item[data-view]').forEach((btn) => {
    btn.addEventListener('click', () => {
      if (guestMode) {
        activeView = 'public';
      } else {
        activeView = btn.dataset.view;
      }
      activeCabinetId = null;
      searchQuery = '';
      searchInput.value = '';
      renderSidebar();
      refreshMain();
    });
  });
  $('new-cabinet-btn').addEventListener('click', createCabinet);
  $('search-btn').addEventListener('click', doSearch);
  searchInput.addEventListener('keydown', (event) => { if (event.key === 'Enter') { event.preventDefault(); doSearch(); } });
  $('refresh-btn').addEventListener('click', loadAll);
  $('sidebar-refresh').addEventListener('click', loadAll);
  $('logout-btn').addEventListener('click', logout);
  $('detail-close').addEventListener('click', () => { detailPanel.classList.add('hidden'); currentDetail = null; renderSidebar(); refreshMain(); });

  async function loadDownloadInfo() {
    try {
      const response = await fetch('/api/v1/public/app-download');
      if (!response.ok) return;
      const data = await response.json();
      const link = $('download-link');
      if (link && data.download_url) {
        link.href = data.download_url;
        link.textContent = data.download_url;
      }
    } catch (_) {}
  }

  async function boot() {
    loadDownloadInfo();
    if (!token) { showLogin(); return; }
    guestMode = false;
    try {
      loginScreen.classList.add('hidden');
      appEl.classList.remove('hidden');
      renderModeChrome();
      await loadAll();
      statusPill.textContent = '已连接';
    } catch (error) {
      token = '';
      localStorage.removeItem('meeting_console_token');
      showLogin(error.message || '登录已过期');
    }
  }
  boot();
})();
