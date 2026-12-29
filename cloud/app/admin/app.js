(() => {
  const loginScreen = document.getElementById('login');
  const appEl = document.getElementById('app');
  const loginForm = document.getElementById('login-form');
  const tokenInput = document.getElementById('token-input');
  const loginError = document.getElementById('login-error');
  const meetingList = document.getElementById('meeting-list');
  const meetingCount = document.getElementById('meeting-count');
  const detailEl = document.getElementById('detail');
  const statusPill = document.getElementById('status-pill');
  const refreshBtn = document.getElementById('refresh-btn');
  const logoutBtn = document.getElementById('logout-btn');

  let token = localStorage.getItem('meeting_admin_token') || '';
  let selectedId = null;
  let refreshTimer = null;

  const STATUS_LABELS = {
    created: '已创建',
    recording: '录音中',
    finalizing: '整理中',
    completed: '已完成',
    interrupted: '已中断',
    failed: '失败',
  };
  const SUMMARY_LABELS = {
    ready: '纪要已生成',
    generating: '纪要生成中',
    not_configured: '未配置纪要模型',
    empty_transcript: '无转写内容',
    failed: '纪要失败',
    not_started: '尚未生成',
  };

  function escapeHtml(value) {
    return String(value ?? '')
      .replaceAll('&', '&amp;')
      .replaceAll('<', '&lt;')
      .replaceAll('>', '&gt;')
      .replaceAll('"', '&quot;')
      .replaceAll("'", '&#39;');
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
    const cls = status === 'completed' ? 'ok' : (status === 'failed' ? 'err' : 'warn');
    return `<span class="badge ${cls}">${escapeHtml(STATUS_LABELS[status] || status)}</span>`;
  }

  function summaryBadge(status) {
    const cls = status === 'ready' ? 'ok' : (status === 'failed' ? 'err' : 'warn');
    return `<span class="badge ${cls}">${escapeHtml(SUMMARY_LABELS[status] || status)}</span>`;
  }

  function renderMarkdown(markdown) {
    const lines = String(markdown || '').replace(/\r\n/g, '\n').split('\n');
    const html = [];
    let listType = null;
    let tableRows = [];

    function inline(text) {
      let out = escapeHtml(text);
      out = out.replace(/`([^`]+)`/g, '<code>$1</code>');
      out = out.replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
      out = out.replace(/\*([^*]+)\*/g, '<em>$1</em>');
      return out;
    }

    function closeList() {
      if (listType) {
        html.push(`</${listType}>`);
        listType = null;
      }
    }

    function flushTable() {
      if (!tableRows.length) return;
      const rows = tableRows.filter((row) => !/^\s*\|?\s*:?-{2,}/.test(row));
      if (rows.length) {
        html.push('<table>');
        rows.forEach((row, index) => {
          const cells = row.trim().replace(/^\||\|$/g, '').split('|').map((cell) => cell.trim());
          const tag = index === 0 ? 'th' : 'td';
          html.push('<tr>' + cells.map((cell) => `<${tag}>${inline(cell)}</${tag}>`).join('') + '</tr>');
        });
        html.push('</table>');
      }
      tableRows = [];
    }

    for (const rawLine of lines) {
      const line = rawLine.trimEnd();
      if (/^\s*\|.*\|\s*$/.test(line)) {
        closeList();
        tableRows.push(line);
        continue;
      }
      flushTable();
      if (!line.trim()) {
        closeList();
        continue;
      }
      const heading = line.match(/^(#{1,4})\s+(.*)$/);
      if (heading) {
        closeList();
        const level = Math.min(3, heading[1].length);
        html.push(`<h${level}>${inline(heading[2])}</h${level}>`);
        continue;
      }
      const bullet = line.match(/^\s*[-*+]\s+(.*)$/);
      if (bullet) {
        if (listType !== 'ul') {
          closeList();
          html.push('<ul>');
          listType = 'ul';
        }
        html.push(`<li>${inline(bullet[1])}</li>`);
        continue;
      }
      const ordered = line.match(/^\s*\d+[.)]\s+(.*)$/);
      if (ordered) {
        if (listType !== 'ol') {
          closeList();
          html.push('<ol>');
          listType = 'ol';
        }
        html.push(`<li>${inline(ordered[1])}</li>`);
        continue;
      }
      closeList();
      html.push(`<p>${inline(line)}</p>`);
    }
    flushTable();
    closeList();
    return html.join('\n');
  }

  async function api(path, options = {}) {
    const headers = Object.assign({}, options.headers || {}, { 'X-Admin-Token': token });
    const response = await fetch(path, Object.assign({}, options, { headers }));
    if (response.status === 401) {
      logout();
      throw new Error('管理令牌无效，请重新登录');
    }
    if (!response.ok) {
      let message = `HTTP ${response.status}`;
      try {
        const body = await response.json();
        message = body.detail || message;
      } catch (_) {}
      throw new Error(message);
    }
    return response.json();
  }

  function showLogin(message = '') {
    appEl.classList.add('hidden');
    loginScreen.classList.remove('hidden');
    loginError.textContent = message;
    tokenInput.focus();
  }

  function logout() {
    token = '';
    localStorage.removeItem('meeting_admin_token');
    selectedId = null;
    if (refreshTimer) clearInterval(refreshTimer);
    refreshTimer = null;
    showLogin();
  }

  async function refreshList() {
    try {
      const data = await api('/api/v1/admin/meetings?limit=200');
      statusPill.textContent = '已连接';
      renderList(data.meetings || []);
    } catch (error) {
      statusPill.textContent = '连接失败';
      if (token) console.warn(error);
    }
  }

  function renderList(meetings) {
    meetingCount.textContent = String(meetings.length);
    if (!meetings.length) {
      meetingList.innerHTML = '<div class="meeting-item"><div class="muted">暂无会议记录</div></div>';
      return;
    }
    meetingList.innerHTML = meetings.map((meeting) => {
      const selected = meeting.id === selectedId ? ' selected' : '';
      return `
        <div class="meeting-item${selected}" data-id="${escapeHtml(meeting.id)}">
          <div class="title">${escapeHtml(meeting.title || '未命名会议')}</div>
          <div class="meta">
            ${statusBadge(meeting.status)}
            ${summaryBadge(meeting.summary_status)}
            <span>${formatTime(meeting.created_at)}</span>
            <span>${formatDuration(meeting.duration_ms)}</span>
            <span>${meeting.segment_count || 0} 段</span>
          </div>
          ${meeting.summary_preview ? `<div class="preview">${escapeHtml(meeting.summary_preview)}</div>` : ''}
        </div>
      `;
    }).join('');
    meetingList.querySelectorAll('.meeting-item[data-id]').forEach((node) => {
      node.addEventListener('click', () => selectMeeting(node.dataset.id));
    });
  }

  async function selectMeeting(id) {
    selectedId = id;
    meetingList.querySelectorAll('.meeting-item').forEach((node) => {
      node.classList.toggle('selected', node.dataset.id === id);
    });
    await loadDetail();
  }

  async function loadDetail() {
    if (!selectedId) return;
    try {
      const meeting = await api(`/api/v1/admin/meetings/${encodeURIComponent(selectedId)}`);
      renderDetail(meeting);
    } catch (error) {
      detailEl.innerHTML = `<div class="card error">加载失败：${escapeHtml(error.message)}</div>`;
    }
  }

  function renderDetail(meeting) {
    const segments = meeting.segments || [];
    const audioUrl = `/api/v1/admin/meetings/${encodeURIComponent(meeting.id)}/audio?token=${encodeURIComponent(token)}`;
    const summaryHtml = meeting.summary_markdown
      ? `<div class="summary-view">${renderMarkdown(meeting.summary_markdown)}</div>`
      : `<p class="empty-text">${escapeHtml(SUMMARY_LABELS[meeting.summary_status] || '暂无会议纪要')}${meeting.error ? `：${escapeHtml(meeting.error)}` : ''}</p>`;
    const transcriptHtml = segments.length
      ? segments.map((segment) => `
          <div class="transcript-line">
            <div class="transcript-time">${formatDuration(segment.start_ms)}</div>
            <div class="transcript-text">${escapeHtml(segment.text)}</div>
          </div>
        `).join('')
      : '<p class="empty-text">暂无转写内容</p>';

    detailEl.innerHTML = `
      <div class="card">
        <div class="detail-head">
          <div>
            <h2>${escapeHtml(meeting.title || '未命名会议')}</h2>
            <div class="detail-meta">
              ${statusBadge(meeting.status)}
              ${summaryBadge(meeting.summary_status)}
              <span>创建：${formatTime(meeting.created_at)}</span>
              <span>时长：${formatDuration(meeting.duration_ms)}</span>
              <span>语言：${escapeHtml(meeting.language || '自动')}</span>
              <span>ASR：${escapeHtml(meeting.asr_model || '-')}</span>
              <span>纪要模型：${escapeHtml(meeting.summary_model || '-')}</span>
              <span>ID：${escapeHtml(meeting.id)}</span>
            </div>
          </div>
          <button id="delete-btn" class="danger">删除会议</button>
        </div>
        ${meeting.audio_file ? `
          <audio class="audio-player" controls preload="none" src="${audioUrl}"></audio>
        ` : '<p class="empty-text">暂无录音文件</p>'}
      </div>

      <div class="card">
        <h3>会议纪要</h3>
        ${summaryHtml}
      </div>

      <div class="card">
        <h3>转写内容（${segments.length} 段）</h3>
        ${transcriptHtml}
      </div>
    `;
    const deleteBtn = document.getElementById('delete-btn');
    if (deleteBtn) {
      deleteBtn.addEventListener('click', async () => {
        if (!confirm('确定删除这场会议的录音、转写和纪要？')) return;
        deleteBtn.disabled = true;
        try {
          await api(`/api/v1/admin/meetings/${encodeURIComponent(meeting.id)}`, { method: 'DELETE' });
          selectedId = null;
          detailEl.innerHTML = '<div class="empty-detail"><h2>会议已删除</h2></div>';
          await refreshList();
        } catch (error) {
          alert(`删除失败：${error.message}`);
          deleteBtn.disabled = false;
        }
      });
    }
  }

  loginForm.addEventListener('submit', async (event) => {
    event.preventDefault();
    const candidate = tokenInput.value.trim();
    if (!candidate) {
      loginError.textContent = '请输入管理令牌';
      return;
    }
    token = candidate;
    try {
      await api('/api/v1/admin/meetings?limit=1');
      localStorage.setItem('meeting_admin_token', token);
      loginScreen.classList.add('hidden');
      appEl.classList.remove('hidden');
      loginError.textContent = '';
      await refreshList();
      if (refreshTimer) clearInterval(refreshTimer);
      refreshTimer = setInterval(refreshList, 5000);
    } catch (error) {
      token = '';
      loginError.textContent = error.message || '登录失败';
    }
  });

  refreshBtn.addEventListener('click', async () => {
    await refreshList();
    if (selectedId) await loadDetail();
  });

  logoutBtn.addEventListener('click', logout);

  async function boot() {
    if (!token) {
      showLogin();
      return;
    }
    try {
      await api('/api/v1/admin/meetings?limit=1');
      loginScreen.classList.add('hidden');
      appEl.classList.remove('hidden');
      await refreshList();
      refreshTimer = setInterval(refreshList, 5000);
    } catch (_) {
      token = '';
      showLogin();
    }
  }

  boot();
})();
