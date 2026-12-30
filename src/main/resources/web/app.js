(() => {
  const { renderLineChart, renderHeatmap, renderMiniBars, esc, fmtTime } = window.GlanceCharts;

  const state = {
    tab: 'overview',
    range: '24h',
    retentionDays: 14,
    playerFilter: 'all',
    playerQuery: '',
    playerPage: 1,
    playerSort: 'last_seen',
    playerOrder: 'desc',
    live: true,
    meta: null,
    timer: null
  };

  const TITLES = { overview: '服务器总览', players: '玩家档案', retention: '留存与时段分析', performance: '性能与区域热点' };
  const $ = (sel) => document.querySelector(sel);

  function fmtDur(ms) {
    const mins = Math.max(0, Math.floor((ms || 0) / 60000));
    const h = Math.floor(mins / 60);
    const m = mins % 60;
    return h > 0 ? `${h}h ${m}m` : `${m}m`;
  }

  function fmtDateTime(ts) {
    if (!ts) return '-';
    const d = new Date(ts);
    const p = (n) => String(n).padStart(2, '0');
    return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
  }

  async function api(path, opts = {}) {
    const res = await fetch(path, { credentials: 'same-origin', ...opts });
    if (res.status === 401) {
      if (path !== '/api/auth/login') $('#auth-gate').hidden = false;
      throw Object.assign(new Error('unauthorized'), { status: 401 });
    }
    const data = await res.json();
    if (!res.ok) throw new Error(data.message || '请求失败');
    $('#auth-gate').hidden = true;
    return data;
  }

  async function loadMeta() {
    state.meta = await api('/api/meta');
    $('#server-name').textContent = state.meta.serverName;
    $('#platform-badge').textContent = state.meta.platform;
    $('#version-note').textContent = `Glance v${state.meta.version}`;
    const authBtn = $('#btn-auth');
    if (state.meta.authEnabled) {
      authBtn.hidden = false;
      authBtn.textContent = state.meta.authenticated ? '退出管理' : '管理员登录';
    } else {
      authBtn.hidden = true;
    }
    $('#btn-event').hidden = !state.meta.authenticated;
    $('#hotspot-card-title').textContent = state.meta.folia ? 'Folia 活跃区域热点' : 'Paper 世界负载分布';
    if (state.meta.authEnabled && !state.meta.publicRead && !state.meta.authenticated) {
      $('#auth-gate').hidden = false;
    } else {
      $('#auth-gate').hidden = true;
    }
  }

  async function refreshCurrentTab() {
    try {
      if (state.tab === 'overview') await loadOverview();
      else if (state.tab === 'players') await loadPlayers();
      else if (state.tab === 'retention') await loadRetention();
      else if (state.tab === 'performance') await loadPerformance();
    } catch (err) {
      if (err.status !== 401) console.error(err);
    }
  }

  async function loadOverview() {
    const data = await api(`/api/overview?range=${state.range}`);
    const tpsColor = data.currentTps >= 19 ? 'var(--emerald)' : data.currentTps >= 16 ? 'var(--amber)' : 'var(--rose)';
    $('#overview-kpis').innerHTML = `
      <div class="kpi-card">
        <div class="kpi-label"><span>当前在线</span><span class="badge badge-online">峰值 ${data.todayPeakOnline}</span></div>
        <div class="kpi-value" style="color:var(--cyan)">${data.onlineCount}</div>
        <div class="kpi-sub">今日独立 ${data.todayUniquePlayers} · 新增 ${data.todayNewPlayers} · 累计 ${data.totalPlayers}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label"><span>运行健康</span><span>${data.folia ? '区域最忙' : '全局'}</span></div>
        <div class="kpi-value" style="color:${tpsColor}">${data.currentTps.toFixed(1)} <span style="font-size:14px;color:var(--muted)">TPS</span></div>
        <div class="kpi-sub">MSPT ${data.currentMspt.toFixed(1)} ms · 热点 ${esc(data.hottestRegionLabel)}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label"><span>内存与世界负载</span><span>CPU ${data.cpuPercent.toFixed(0)}%</span></div>
        <div class="kpi-value">${data.heapUsedMb} <span style="font-size:14px;color:var(--muted)">/ ${data.heapMaxMb} MB</span></div>
        <div class="kpi-sub">实体 ${data.entityCount} · 区块 ${data.chunkCount}</div>
      </div>
      <div class="kpi-card">
        <div class="kpi-label"><span>近 14 日留存</span><span>新玩家健康度</span></div>
        <div class="kpi-value" style="color:var(--indigo)">${data.day1Retention.toFixed(1)}% <span style="font-size:14px;color:var(--muted)">次日</span></div>
        <div class="kpi-sub">7 日留存 ${data.day7Retention.toFixed(1)}%</div>
      </div>`;

    const pts = (data.series || []).map((s) => ({ x: s.timestampMs, online: s.onlineCount }));
    renderLineChart($('#chart-online'), {
      points: pts,
      series: [{ key: 'online', label: '在线人数', color: '#38bdf8', area: true, unit: ' 人' }],
      events: data.events || [],
      integerY: true
    });

    renderOnlineChips(data.onlinePlayers || []);
    renderHotspots($('#overview-hotspots'), data.hotspots || [], 6);
    renderFeed($('#overview-feed'), data.recentAlerts || [], data.events || []);
  }

  function renderOnlineChips(players) {
    $('#online-chips-count').textContent = `${players.length} 人`;
    const box = $('#overview-online-chips');
    if (!players.length) {
      box.innerHTML = '<span class="muted">当前暂无在线玩家</span>';
      return;
    }
    box.innerHTML = players.map((p) => `<button class="player-chip" data-chip-uuid="${esc(p.uuid)}" title="${esc(p.world)} · ${p.ping}ms${p.afk ? ' · 挂机中' : ''}">
      <span class="chip-dot ${p.afk ? 'afk' : ''}"></span>
      <strong>${esc(p.name)}</strong>
      <span class="muted">${p.ping}ms · ${esc(p.world)}</span>
    </button>`).join('');
    box.querySelectorAll('[data-chip-uuid]').forEach((btn) => {
      btn.addEventListener('click', () => openPlayerDrawer(btn.dataset.chipUuid));
    });
  }

  function renderHotspots(el, list, limit = 16) {
    if (!list.length) {
      el.innerHTML = '<div class="empty-state">当前无活跃负载采样</div>';
      return;
    }
    el.innerHTML = list.slice(0, limit).map((h) => {
      const pct = Math.min(100, Math.round((h.estimatedMspt / 50) * 100));
      const cls = h.estimatedMspt >= 50 ? 'crit' : h.estimatedMspt >= 35 ? 'warn' : '';
      const playersLine = h.players?.length ? `<div>区域玩家：${esc(h.players.join('、'))}</div>` : '';
      const entitiesLine = h.topEntities ? `<div>实体 Top5：${esc(h.topEntities)}</div>` : '';
      return `<div class="list-row">
        <div class="list-row-top">
          <strong>${esc(h.label)}</strong>
          <span class="muted">${h.estimatedMspt.toFixed(1)} ms · TPS ${h.estimatedTps.toFixed(1)}</span>
        </div>
        <div class="bar-track"><div class="bar-fill ${cls}" style="width:${pct}%"></div></div>
        <div class="muted">玩家 ${h.playerCount} · 实体 ${h.entityCount} · 区块 ${h.chunkCount}</div>
        ${(playersLine || entitiesLine) ? `<div class="hotspot-detail">${playersLine}${entitiesLine}</div>` : ''}
      </div>`;
    }).join('');
  }

  function renderFeed(el, alerts, events) {
    const merged = [
      ...events.map((e) => ({ ts: e.timestampMs, kind: 'event', category: e.category, id: e.id, title: `[${e.category}] ${e.title}`, sub: e.note || `由 ${e.creator} 标注` })),
      ...alerts.map((a) => ({ ts: a.timestampMs, kind: 'alert', severity: a.severity, title: a.summary, sub: a.detail }))
    ].sort((a, b) => b.ts - a.ts).slice(0, 8);

    if (!merged.length) {
      el.innerHTML = '<div class="empty-state">运行平稳，暂无告警或事件标注</div>';
      return;
    }
    el.innerHTML = merged.map((item) => {
      const badge = item.kind === 'event'
        ? (item.category === '系统' ? '<span class="badge badge-muted">系统</span>' : '<span class="badge badge-new">事件</span>')
        : `<span class="badge ${item.severity === 'critical' ? 'badge-crit' : 'badge-afk'}">告警</span>`;
      const delBtn = item.kind === 'event' && state.meta?.authenticated
        ? `<button class="btn btn-danger" data-del-event="${item.id}">删除</button>` : '';
      return `<div class="list-row">
        <div class="list-row-top"><span>${badge} <strong>${esc(item.title)}</strong></span>${delBtn}</div>
        <div class="muted">${esc(item.sub)} · ${fmtDateTime(item.ts)}</div>
      </div>`;
    }).join('');

    el.querySelectorAll('[data-del-event]').forEach((btn) => {
      btn.addEventListener('click', async () => {
        await api(`/api/events/${btn.dataset.delEvent}`, { method: 'DELETE' });
        refreshCurrentTab();
      });
    });
  }

  async function loadPlayers() {
    const qs = new URLSearchParams({
      q: state.playerQuery,
      filter: state.playerFilter,
      page: state.playerPage,
      size: 20,
      sort: state.playerSort,
      order: state.playerOrder
    });
    const data = await api(`/api/players?${qs}`);
    for (const k of ['all', 'online', 'active', 'new', 'inactive']) {
      const span = $(`#cnt-${k}`);
      if (span) span.textContent = data.tierCounts?.[k] ?? 0;
    }
    const tbody = $('#players-tbody');
    if (!data.items.length) {
      tbody.innerHTML = '<tr><td colspan="7" class="empty-state">没有符合条件的玩家</td></tr>';
    } else {
      tbody.innerHTML = data.items.map((p) => {
        const afkPct = p.totalPlayMs > 0 ? Math.min(100, (p.totalAfkMs * 100) / p.totalPlayMs).toFixed(0) : '0';
        const statusDot = p.online ? (p.afk ? '<span class="badge badge-afk">挂机</span>' : '<span class="badge badge-online">在线</span>') : '';
        const tierCls = p.activityTier === '核心活跃' ? 'badge-core' : p.activityTier === '新玩家' ? 'badge-new' : p.activityTier === '沉默流失' ? 'badge-muted' : 'badge-online';
        return `<tr data-uuid="${esc(p.uuid)}">
          <td><strong>${esc(p.name)}</strong> ${statusDot}</td>
          <td><span class="badge ${tierCls}">${esc(p.activityTier)}</span></td>
          <td>${fmtDur(p.totalPlayMs)}</td>
          <td>${afkPct}%</td>
          <td>${p.sessionCount} 次</td>
          <td>${esc(p.lastWorld)}</td>
          <td class="muted">${fmtDateTime(p.lastSeenMs)}</td>
        </tr>`;
      }).join('');
      tbody.querySelectorAll('tr[data-uuid]').forEach((tr) => {
        tr.addEventListener('click', () => openPlayerDrawer(tr.dataset.uuid));
      });
    }
    const totalPages = Math.max(1, Math.ceil(data.total / data.size));
    $('#players-pagination').innerHTML = `
      <span>共 ${data.total} 名玩家 · 第 ${data.page} / ${totalPages} 页</span>
      <div style="display:flex;gap:8px">
        <button class="btn btn-ghost" id="pg-prev" ${data.page <= 1 ? 'disabled' : ''}>上一页</button>
        <button class="btn btn-ghost" id="pg-next" ${data.page >= totalPages ? 'disabled' : ''}>下一页</button>
      </div>`;
    $('#pg-prev')?.addEventListener('click', () => { state.playerPage--; loadPlayers(); });
    $('#pg-next')?.addEventListener('click', () => { state.playerPage++; loadPlayers(); });
  }

  async function openPlayerDrawer(uuid) {
    const detail = await api(`/api/players/${uuid}`);
    const s = detail.summary;
    const afkPct = s.totalPlayMs > 0 ? Math.min(100, (s.totalAfkMs * 100) / s.totalPlayMs).toFixed(1) : '0.0';
    $('#drawer-name').textContent = s.name;
    $('#drawer-meta').textContent = `${s.online ? (s.afk ? '在线（挂机）' : '当前在线') : '离线'} · ${s.activityTier} · ${s.lastWorld}`;

    const papiHtml = detail.customMetrics?.length
      ? `<div class="metric-mini-grid">${detail.customMetrics.map((m) => `<div class="metric-mini"><div class="muted">${esc(m.label)}</div><strong>${esc(m.value)}</strong></div>`).join('')}</div>`
      : '';
    const linkedHtml = detail.linkedAccounts?.length
      ? `<div class="list-row"><div class="muted">同 IP 关联账号（管理员可见）</div><div>${detail.linkedAccounts.map((n) => `<span class="badge badge-afk" style="margin-right:6px">${esc(n)}</span>`).join('')}</div></div>`
      : '';
    const sessHtml = (detail.recentSessions || []).map((se) => `<div class="list-row">
      <div class="list-row-top"><strong>${fmtDateTime(se.joinTimeMs)}</strong><span>${fmtDur(se.playMs)}</span></div>
      <div class="muted">世界 ${esc(se.worldName || '-')} · 平均延迟 ${se.avgPing} ms · 挂机 ${fmtDur(se.afkMs)}</div>
    </div>`).join('') || '<div class="empty-state">暂无近期会话</div>';

    $('#drawer-body').innerHTML = `
      <div class="metric-mini-grid">
        <div class="metric-mini"><div class="muted">总游玩时长</div><strong>${fmtDur(s.totalPlayMs)}</strong></div>
        <div class="metric-mini"><div class="muted">挂机占比</div><strong>${afkPct}%</strong></div>
        <div class="metric-mini"><div class="muted">登录次数</div><strong>${s.sessionCount} 次</strong></div>
        <div class="metric-mini"><div class="muted">当前延迟</div><strong>${s.online ? detail.currentPing + ' ms' : '-'}</strong></div>
      </div>
      ${papiHtml}${linkedHtml}
      <div><h3 style="margin-bottom:8px;font-size:13px">近 14 天每日活跃</h3><div id="drawer-bars"></div></div>
      <div><h3 style="margin-bottom:8px;font-size:13px">近期登录记录</h3><div class="stack-list">${sessHtml}</div></div>`;
    renderMiniBars($('#drawer-bars'), detail.dailyActivity14d);
    $('#drawer-backdrop').hidden = false;
    $('#player-drawer').hidden = false;
  }

  async function loadRetention() {
    const r = await api(`/api/retention?days=${state.retentionDays}`);
    $('#retention-kpis').innerHTML = `
      <div class="kpi-card"><div class="kpi-label"><span>窗口新增玩家</span><span>近 ${r.windowDays} 天</span></div><div class="kpi-value" style="color:var(--cyan)">${r.newPlayersTotal}</div><div class="kpi-sub">近 7 天活跃 ${r.activePlayers7d} · 沉默回流 ${r.returningPlayers7d}</div></div>
      <div class="kpi-card"><div class="kpi-label"><span>10 分钟快速流失</span><span>新手引导指标</span></div><div class="kpi-value" style="color:var(--amber)">${r.quickDropRate10m.toFixed(1)}%</div><div class="kpi-sub">首登不足 10 分钟且未回归占比</div></div>
      <div class="kpi-card"><div class="kpi-label"><span>次日留存率</span><span>D1</span></div><div class="kpi-value" style="color:var(--emerald)">${r.day1RetentionRate.toFixed(1)}%</div><div class="kpi-sub">首登后 1~3 天内再次进服</div></div>
      <div class="kpi-card"><div class="kpi-label"><span>7 日留存率</span><span>D7</span></div><div class="kpi-value" style="color:var(--indigo)">${r.day7RetentionRate.toFixed(1)}%</div><div class="kpi-sub">首登后 6~10 天内仍活跃</div></div>`;

    renderHeatmap($('#chart-heatmap'), r.heatmap7x24);
    const pts = (r.dailyTrend || []).map((d, idx) => ({ x: idx, label: d.dayDate.slice(5), unique: d.uniquePlayers, fresh: d.newPlayers }));
    renderLineChart($('#chart-daily'), {
      points: pts,
      series: [
        { key: 'unique', label: '独立活跃', color: '#38bdf8', area: true, unit: ' 人' },
        { key: 'fresh', label: '新增玩家', color: '#34d399', area: false, unit: ' 人' }
      ],
      formatX: (idx) => pts[idx]?.label || '',
      integerY: true
    });
  }

  async function loadPerformance() {
    const [overview, alertsRes] = await Promise.all([
      api(`/api/overview?range=${state.range}`),
      api('/api/alerts?limit=30')
    ]);
    const pts = (overview.series || []).map((s) => ({ x: s.timestampMs, tps: s.tps, mspt: s.mspt, hot: s.hottestRegionMspt }));
    renderLineChart($('#chart-perf'), {
      points: pts,
      series: [
        { key: 'mspt', label: '整体 MSPT', color: '#fbbf24', area: true, unit: ' ms' },
        { key: 'hot', label: '最忙区域 MSPT', color: '#38bdf8', area: false, unit: ' ms' },
        { key: 'tps', label: 'TPS', color: '#34d399', axis: 'right', area: false, unit: '' }
      ],
      events: overview.events || [],
      thresholdY: 50,
      rightMax: 20
    });
    renderHotspots($('#perf-hotspots'), overview.hotspots || [], 20);
    renderFeed($('#perf-alerts'), alertsRes.items || [], []);
  }

  function bindUi() {
    $('#nav-tabs').addEventListener('click', (e) => {
      const btn = e.target.closest('[data-tab]');
      if (!btn) return;
      state.tab = btn.dataset.tab;
      document.querySelectorAll('.nav-item').forEach((n) => n.classList.toggle('active', n === btn));
      document.querySelectorAll('.tab-view').forEach((v) => v.classList.toggle('active', v.id === `view-${state.tab}`));
      $('#page-title').textContent = TITLES[state.tab];
      $('#range-selector').style.display = (state.tab === 'overview' || state.tab === 'performance') ? 'inline-flex' : 'none';
      refreshCurrentTab();
    });

    $('#range-selector').addEventListener('click', (e) => {
      const btn = e.target.closest('[data-range]');
      if (!btn) return;
      state.range = btn.dataset.range;
      document.querySelectorAll('#range-selector button').forEach((b) => b.classList.toggle('active', b === btn));
      refreshCurrentTab();
    });

    $('#retention-window').addEventListener('click', (e) => {
      const btn = e.target.closest('[data-days]');
      if (!btn) return;
      state.retentionDays = Number(btn.dataset.days);
      document.querySelectorAll('#retention-window button').forEach((b) => b.classList.toggle('active', b === btn));
      loadRetention();
    });

    $('#player-filters').addEventListener('click', (e) => {
      const btn = e.target.closest('[data-filter]');
      if (!btn) return;
      state.playerFilter = btn.dataset.filter;
      state.playerPage = 1;
      document.querySelectorAll('#player-filters .pill').forEach((b) => b.classList.toggle('active', b === btn));
      loadPlayers();
    });

    $('#players-thead').addEventListener('click', (e) => {
      const th = e.target.closest('th[data-sort]');
      if (!th) return;
      const col = th.dataset.sort;
      if (state.playerSort === col) {
        state.playerOrder = state.playerOrder === 'desc' ? 'asc' : 'desc';
      } else {
        state.playerSort = col;
        state.playerOrder = (col === 'name' || col === 'world') ? 'asc' : 'desc';
      }
      state.playerPage = 1;
      document.querySelectorAll('#players-thead th[data-sort]').forEach((h) => {
        const isCur = h.dataset.sort === state.playerSort;
        h.classList.toggle('active', isCur);
        const icon = h.querySelector('.sort-icon');
        if (icon) icon.textContent = isCur ? (state.playerOrder === 'asc' ? '↑' : '↓') : '↕';
      });
      loadPlayers();
    });

    let searchDebounce;
    $('#player-search').addEventListener('input', (e) => {
      clearTimeout(searchDebounce);
      searchDebounce = setTimeout(() => { state.playerQuery = e.target.value.trim(); state.playerPage = 1; loadPlayers(); }, 220);
    });

    $('#live-toggle').addEventListener('click', () => {
      state.live = !state.live;
      $('#live-toggle').classList.toggle('paused', !state.live);
      $('#live-label').textContent = state.live ? '实时 5s' : '已暂停';
    });

    $('#btn-theme').addEventListener('click', () => {
      const next = document.documentElement.dataset.theme === 'dark' ? 'light' : 'dark';
      document.documentElement.dataset.theme = next;
      localStorage.setItem('glance-theme', next);
    });
    const savedTheme = localStorage.getItem('glance-theme');
    if (savedTheme) document.documentElement.dataset.theme = savedTheme;

    const closeDrawer = () => { $('#drawer-backdrop').hidden = true; $('#player-drawer').hidden = true; };
    $('#drawer-close').addEventListener('click', closeDrawer);
    $('#drawer-backdrop').addEventListener('click', closeDrawer);

    const openLogin = () => { $('#login-error').textContent = ''; $('#login-password').value = ''; $('#login-modal').hidden = false; $('#login-password').focus(); };
    $('#btn-gate-login').addEventListener('click', openLogin);
    $('#btn-auth').addEventListener('click', async () => {
      if (state.meta?.authenticated) {
        await api('/api/auth/logout', { method: 'POST' });
        await loadMeta();
        refreshCurrentTab();
      } else {
        openLogin();
      }
    });

    $('#btn-event').addEventListener('click', () => { $('#event-error').textContent = ''; $('#event-title').value = ''; $('#event-note').value = ''; $('#event-modal').hidden = false; });
    document.querySelectorAll('[data-close-modal]').forEach((b) => b.addEventListener('click', () => { $('#login-modal').hidden = true; $('#event-modal').hidden = true; }));

    $('#login-form').addEventListener('submit', async (e) => {
      e.preventDefault();
      try {
        await api('/api/auth/login', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ password: $('#login-password').value }) });
        $('#login-modal').hidden = true;
        await loadMeta();
        refreshCurrentTab();
      } catch (err) {
        $('#login-error').textContent = err.message || '密码错误';
      }
    });

    $('#event-form').addEventListener('submit', async (e) => {
      e.preventDefault();
      try {
        await api('/api/events', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ title: $('#event-title').value, category: $('#event-category').value, note: $('#event-note').value })
        });
        $('#event-modal').hidden = true;
        refreshCurrentTab();
      } catch (err) {
        $('#event-error').textContent = err.message || '保存失败';
      }
    });
  }

  async function init() {
    bindUi();
    await loadMeta();
    await refreshCurrentTab();
    state.timer = setInterval(() => { if (state.live && !document.hidden) refreshCurrentTab(); }, 5000);
  }

  init();
})();
