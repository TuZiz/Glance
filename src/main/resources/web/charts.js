window.GlanceCharts = (() => {
  const esc = (s) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

  function fmtTime(ts, shortDate = false) {
    const d = new Date(ts);
    const pad = (n) => String(n).padStart(2, '0');
    if (shortDate) return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
    return `${pad(d.getHours())}:${pad(d.getMinutes())}`;
  }

  function renderLineChart(container, config) {
    const { points, series, events = [], thresholdY = null, height = 240, formatX, integerY = false, rightMax = 20 } = config;
    if (!points || points.length === 0) {
      container.innerHTML = '<div class="empty-state">暂无采样数据，等待首次采集完成…</div>';
      return;
    }

    const hasRight = series.some((s) => s.axis === 'right');
    const w = Math.max(container.clientWidth || 720, 360);
    const h = height;
    const pad = { top: 18, right: hasRight ? 42 : 20, bottom: 28, left: 44 };
    const cw = w - pad.left - pad.right;
    const ch = h - pad.top - pad.bottom;

    const minTs = points[0].x;
    const maxTs = points[points.length - 1].x;
    const spanX = Math.max(1, maxTs - minTs);

    let maxY = thresholdY ? thresholdY * 1.2 : 1;
    for (const s of series) {
      if (s.axis === 'right') continue;
      for (const p of points) {
        const v = Number(p[s.key] ?? 0);
        if (v > maxY) maxY = v;
      }
    }
    maxY = maxY <= 0 ? 1 : maxY * 1.15;
    if (integerY) maxY = Math.max(4, Math.ceil(maxY / 4) * 4);

    const xOf = (x) => pad.left + (points.length === 1 ? cw / 2 : ((x - minTs) / spanX) * cw);
    const yOf = (y, axis) => {
      const lim = axis === 'right' ? rightMax : maxY;
      return pad.top + ch - (Math.min(lim, Math.max(0, y)) / lim) * ch;
    };

    let gridSvg = '';
    for (let i = 0; i <= 4; i++) {
      const val = (maxY * i) / 4;
      const y = yOf(val, 'left');
      gridSvg += `<line x1="${pad.left}" y1="${y}" x2="${w - pad.right}" y2="${y}" stroke="rgba(148,163,184,0.14)" stroke-dasharray="3 3"/>`;
      const yLabel = integerY ? Math.round(val) : (val >= 100 ? Math.round(val) : Math.round(val * 10) / 10);
      gridSvg += `<text x="${pad.left - 8}" y="${y + 4}" text-anchor="end" fill="#94a3b8" font-size="11">${yLabel}</text>`;
      if (hasRight) {
        const rVal = (rightMax * i) / 4;
        gridSvg += `<text x="${w - pad.right + 8}" y="${y + 4}" text-anchor="start" fill="#34d399" font-size="11">${Math.round(rVal)}</text>`;
      }
    }

    const tickCount = Math.min(6, points.length);
    for (let i = 0; i < tickCount; i++) {
      const idx = Math.round((i * (points.length - 1)) / Math.max(1, tickCount - 1));
      const p = points[idx];
      const x = xOf(p.x);
      const label = formatX ? formatX(p.x, spanX > 86400000) : fmtTime(p.x, spanX > 86400000);
      gridSvg += `<text x="${x}" y="${h - 8}" text-anchor="middle" fill="#94a3b8" font-size="11">${esc(label)}</text>`;
    }

    let thresholdSvg = '';
    if (thresholdY != null && thresholdY <= maxY) {
      const ty = yOf(thresholdY, 'left');
      thresholdSvg = `<line x1="${pad.left}" y1="${ty}" x2="${w - pad.right}" y2="${ty}" stroke="#fb7185" stroke-width="1.2" stroke-dasharray="5 4"/>`;
    }

    let defs = '';
    let paths = '';
    series.forEach((s, idx) => {
      const gradId = `gl-grad-${container.id}-${idx}`;
      defs += `<linearGradient id="${gradId}" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stop-color="${s.color}" stop-opacity="0.28"/><stop offset="100%" stop-color="${s.color}" stop-opacity="0.01"/></linearGradient>`;
      const coords = points.map((p) => [xOf(p.x), yOf(Number(p[s.key] ?? 0), s.axis)]);
      const lineD = coords.map((c, i) => `${i === 0 ? 'M' : 'L'}${c[0].toFixed(1)},${c[1].toFixed(1)}`).join(' ');
      if (s.area) {
        const areaD = `${lineD} L${coords[coords.length - 1][0].toFixed(1)},${(pad.top + ch).toFixed(1)} L${coords[0][0].toFixed(1)},${(pad.top + ch).toFixed(1)} Z`;
        paths += `<path d="${areaD}" fill="url(#${gradId})"/>`;
      }
      paths += `<path d="${lineD}" fill="none" stroke="${s.color}" stroke-width="2.2" stroke-linejoin="round" stroke-linecap="round"/>`;
    });

    let eventSvg = '';
    for (const ev of events) {
      if (ev.timestampMs >= minTs && ev.timestampMs <= maxTs) {
        const ex = xOf(ev.timestampMs);
        const isCrash = ev.category === '系统' && String(ev.title || '').includes('异常');
        const evColor = isCrash ? '#fb7185' : (ev.category === '系统' ? '#94a3b8' : '#818cf8');
        eventSvg += `<line x1="${ex}" y1="${pad.top}" x2="${ex}" y2="${pad.top + ch}" stroke="${evColor}" stroke-width="1.5" stroke-dasharray="4 3"/>`;
        eventSvg += `<circle cx="${ex}" cy="${pad.top + 5}" r="4" fill="${evColor}"><title>[${esc(ev.category)}] ${esc(ev.title)} (${esc(fmtTime(ev.timestampMs, true))})</title></circle>`;
      }
    }

    container.innerHTML = `
      <svg viewBox="0 0 ${w} ${h}" width="100%" height="${h}" style="display:block">
        <defs>${defs}</defs>
        ${gridSvg}${thresholdSvg}${paths}${eventSvg}
        <line class="crosshair" x1="0" y1="${pad.top}" x2="0" y2="${pad.top + ch}" stroke="rgba(148,163,184,0.45)" stroke-dasharray="2 2" style="display:none"/>
        <rect class="hit-area" x="${pad.left}" y="${pad.top}" width="${cw}" height="${ch}" fill="transparent"/>
      </svg>
      <div class="chart-tooltip" style="display:none"></div>`;

    const svg = container.querySelector('svg');
    const hit = svg.querySelector('.hit-area');
    const crosshair = svg.querySelector('.crosshair');
    const tip = container.querySelector('.chart-tooltip');

    hit.addEventListener('mousemove', (e) => {
      const rect = svg.getBoundingClientRect();
      const relX = ((e.clientX - rect.left) / rect.width) * w;
      let best = points[0];
      let bestDist = Infinity;
      for (const p of points) {
        const d = Math.abs(xOf(p.x) - relX);
        if (d < bestDist) { bestDist = d; best = p; }
      }
      const bx = xOf(best.x);
      crosshair.setAttribute('x1', bx);
      crosshair.setAttribute('x2', bx);
      crosshair.style.display = 'block';

      const rows = series.map((s) => `<div><span class="dot" style="background:${s.color}"></span>${esc(s.label)}: <strong>${esc(best[s.key])}${s.unit || ''}</strong></div>`).join('');
      const xTitle = formatX ? formatX(best.x, true) : fmtTime(best.x, true);
      tip.innerHTML = `<div style="color:#94a3b8;margin-bottom:4px">${esc(xTitle)}</div>${rows}`;
      tip.style.display = 'block';
      const tipLeft = Math.min(rect.width - tip.offsetWidth - 8, Math.max(8, e.clientX - rect.left + 12));
      tip.style.left = `${tipLeft}px`;
      tip.style.top = '10px';
    });

    hit.addEventListener('mouseleave', () => {
      crosshair.style.display = 'none';
      tip.style.display = 'none';
    });
  }

  function renderHeatmap(container, matrix) {
    if (!matrix || matrix.length !== 7) {
      container.innerHTML = '<div class="empty-state">暂无时段数据</div>';
      return;
    }
    const days = ['周一', '周二', '周三', '周四', '周五', '周六', '周日'];
    let maxVal = 1;
    for (const row of matrix) for (const v of row) if (v > maxVal) maxVal = v;

    let html = '<div class="heatmap-grid"><div></div>';
    for (let h = 0; h < 24; h++) html += `<div class="hm-label">${h}</div>`;
    for (let d = 0; d < 7; d++) {
      html += `<div class="hm-label" style="text-align:left">${days[d]}</div>`;
      for (let h = 0; h < 24; h++) {
        const v = matrix[d][h] || 0;
        const ratio = v / maxVal;
        const alpha = v === 0 ? 0.08 : (0.18 + ratio * 0.82);
        const bg = v === 0 ? 'var(--surface-2)' : `rgba(56, 189, 248, ${alpha.toFixed(2)})`;
        html += `<div class="hm-cell" style="background:${bg}" title="${days[d]} ${String(h).padStart(2, '0')}:00 — ${v} 次进服"></div>`;
      }
    }
    html += '</div>';
    container.innerHTML = html;
  }

  function renderMiniBars(container, dailyPoints) {
    if (!dailyPoints || !dailyPoints.length) {
      container.innerHTML = '<div class="empty-state">近 14 天暂无游玩记录</div>';
      return;
    }
    let maxMs = 1;
    for (const p of dailyPoints) if (p.playMs > maxMs) maxMs = p.playMs;
    const bars = dailyPoints.map((p) => {
      const pct = Math.max(4, Math.round((p.playMs / maxMs) * 100));
      const mins = Math.round(p.playMs / 60000);
      return `<div style="flex:1;display:flex;flex-direction:column;align-items:center;gap:4px" title="${esc(p.date)}：${mins} 分钟 (${p.sessions} 次)">
        <div style="height:68px;width:100%;display:flex;align-items:flex-end">
          <div style="width:100%;height:${pct}%;background:linear-gradient(180deg,var(--cyan),var(--indigo));border-radius:4px 4px 2px 2px;opacity:${p.playMs > 0 ? 0.92 : 0.16}"></div>
        </div>
        <span style="font-size:10px;color:var(--muted)">${esc(p.date.slice(8))}</span>
      </div>`;
    }).join('');
    container.innerHTML = `<div style="display:flex;gap:5px;align-items:flex-end">${bars}</div>`;
  }

  return { renderLineChart, renderHeatmap, renderMiniBars, esc, fmtTime };
})();
