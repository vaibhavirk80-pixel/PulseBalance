(() => {
  "use strict";

  const TOKEN = document.querySelector('meta[name="pulse-token"]')?.content || "";
  const REDUCED_MOTION = window.matchMedia("(prefers-reduced-motion: reduce)").matches;

  const COLORS = {
    bg: "#080B14",
    card: "#111827",
    border: "#263248",
    violet: "#8B5CF6",
    cyan: "#22D3EE",
    healthy: "#10B981",
    warning: "#F59E0B",
    failed: "#F43F5E",
    text: "#F1F5F9",
    muted: "#94A3B8"
  };

  const state = {
    status: null,
    servers: [],
    metrics: null,
    arena: null,
    prevServerRequests: new Map(),
    serverDeltaRps: new Map(),
    activeTab: "control-room",
    toastTimer: null,
    charts: {
      rps: null,
      latency: null,
      errors: null,
      share: null,
      arenaDist: null
    },
    particles: [],
    lastFrameMs: 0,
    lastArenaCompletedAt: null
  };

  // --- DOM References ---
  const el = {
    btnAlgoRR: document.getElementById("btnAlgoRR"),
    btnAlgoLC: document.getElementById("btnAlgoLC"),
    btnRush: document.getElementById("btnRush"),
    btnStopLoad: document.getElementById("btnStopLoad"),
    btnChaos: document.getElementById("btnChaos"),
    statusStrip: document.getElementById("statusStrip"),
    rushBanner: document.getElementById("rushBanner"),
    rushStageText: document.getElementById("rushStageText"),
    rushProgressBar: document.getElementById("rushProgressBar"),
    rushPctText: document.getElementById("rushPctText"),
    chaosBanner: document.getElementById("chaosBanner"),
    chaosSummaryText: document.getElementById("chaosSummaryText"),
    toast: document.getElementById("toast"),

    kpiTotal: document.getElementById("kpiTotal"),
    kpiRetries: document.getElementById("kpiRetries"),
    kpiRps: document.getElementById("kpiRps"),
    kpiActive: document.getElementById("kpiActive"),
    kpiHealthy: document.getElementById("kpiHealthy"),
    kpiFailures: document.getElementById("kpiFailures"),
    kpiAvgLat: document.getElementById("kpiAvgLat"),
    kpiP95Lat: document.getElementById("kpiP95Lat"),

    topologyCanvas: document.getElementById("topologyCanvas"),
    topologyEmpty: document.getElementById("topologyEmpty"),

    serversTableBody: document.getElementById("serversTableBody"),

    analyticsEmpty: document.getElementById("analyticsEmpty"),
    analyticsGrid: document.getElementById("analyticsGrid"),

    arenaUsers: document.getElementById("arenaUsers"),
    arenaDuration: document.getElementById("arenaDuration"),
    btnRunArena: document.getElementById("btnRunArena"),
    arenaProgressWrap: document.getElementById("arenaProgressWrap"),
    arenaPhaseText: document.getElementById("arenaPhaseText"),
    arenaProgressPct: document.getElementById("arenaProgressPct"),
    arenaProgressBar: document.getElementById("arenaProgressBar"),
    arenaEmpty: document.getElementById("arenaEmpty"),
    arenaResultsWrap: document.getElementById("arenaResultsWrap"),
    arenaWinnerBadge: document.getElementById("arenaWinnerBadge"),
    arenaVerdictText: document.getElementById("arenaVerdictText"),
    arenaRRStats: document.getElementById("arenaRRStats"),
    arenaLCStats: document.getElementById("arenaLCStats"),

    eventSearch: document.getElementById("eventSearch"),
    eventLevel: document.getElementById("eventLevel"),
    eventCategory: document.getElementById("eventCategory"),
    eventsTableBody: document.getElementById("eventsTableBody")
  };

  // --- API Helpers ---
  async function apiGet(path) {
    const res = await fetch(path, { cache: "no-store" });
    if (!res.ok) {
      throw new Error(`GET ${path} failed (${res.status})`);
    }
    return res.json();
  }

  async function apiPost(path, payload = {}) {
    const res = await fetch(path, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Pulse-Token": TOKEN
      },
      body: JSON.stringify(payload)
    });
    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      throw new Error(data.error || `Request failed (${res.status})`);
    }
    return data;
  }

  function showToast(msg, isError = false) {
    el.toast.textContent = msg;
    el.toast.classList.toggle("error", isError);
    el.toast.classList.remove("hidden");
    clearTimeout(state.toastTimer);
    state.toastTimer = setTimeout(() => el.toast.classList.add("hidden"), 3800);
  }

  function escapeHtml(str) {
    return String(str)
      .replaceAll("&", "&amp;")
      .replaceAll("<", "&lt;")
      .replaceAll(">", "&gt;")
      .replaceAll('"', "&quot;");
  }

  function fmtNum(n) {
    return Number(n || 0).toLocaleString();
  }

  function fmtTime(epochMs) {
    if (!epochMs) return "—";
    const d = new Date(epochMs);
    return d.toLocaleTimeString("en-GB", { hour12: false }) + "." + String(d.getMilliseconds()).padStart(3, "0");
  }

  function fmtShortTime(epochMs) {
    const d = new Date(epochMs);
    return d.toLocaleTimeString("en-GB", { hour12: false });
  }

  // --- Tab Switching ---
  function initTabs() {
    document.querySelectorAll(".tab-btn").forEach((btn) => {
      btn.addEventListener("click", () => {
        const target = btn.dataset.tab;
        state.activeTab = target;
        document.querySelectorAll(".tab-btn").forEach((b) => {
          const active = b.dataset.tab === target;
          b.classList.toggle("active", active);
          b.setAttribute("aria-selected", String(active));
        });
        document.querySelectorAll(".tab-panel").forEach((panel) => {
          panel.classList.toggle("active", panel.id === `tab-${target}`);
        });

        if (target === "control-room") resizeTopologyCanvas();
        if (target === "analytics") updateAnalyticsCharts();
        if (target === "events") pollEvents();
        if (target === "arena" && state.arena?.result) renderArenaResult(state.arena.result, true);
      });
    });
  }

  // --- Topbar Actions ---
  function initControls() {
    el.btnAlgoRR.addEventListener("click", () => switchAlgorithm("ROUND_ROBIN"));
    el.btnAlgoLC.addEventListener("click", () => switchAlgorithm("LEAST_CONNECTIONS"));

    el.btnRush.addEventListener("click", async () => {
      try {
        await apiPost("/api/load/start", { mode: "RESULT_DAY_RUSH" });
        showToast("Result Day Rush started (50 → 500 → 50 users)");
        pollCore();
      } catch (err) {
        showToast(err.message, true);
      }
    });

    el.btnStopLoad.addEventListener("click", async () => {
      try {
        await apiPost("/api/load/stop");
        showToast("Load generator stopped");
        pollCore();
      } catch (err) {
        showToast(err.message, true);
      }
    });

    el.btnChaos.addEventListener("click", async () => {
      const isActive = state.status?.chaos?.active;
      try {
        if (isActive) {
          const res = await apiPost("/api/chaos/stop");
          showToast(`Chaos Mode stopped — ${fmtNum(res.failuresDuringChaos)} failed requests during chaos`);
        } else {
          await apiPost("/api/chaos/start");
          showToast("Chaos Mode activated — randomly killing/restoring servers");
        }
        pollCore();
      } catch (err) {
        showToast(err.message, true);
      }
    });

    el.btnRunArena.addEventListener("click", async () => {
      const users = parseInt(el.arenaUsers.value, 10) || 80;
      const durationSec = parseInt(el.arenaDuration.value, 10) || 6;
      try {
        await apiPost("/api/arena/start", { users, durationSec });
        showToast(`Algorithm Arena started (${users} users × ${durationSec}s each)`);
        pollArena();
      } catch (err) {
        showToast(err.message, true);
      }
    });

    let searchDebounce = null;
    el.eventSearch.addEventListener("input", () => {
      clearTimeout(searchDebounce);
      searchDebounce = setTimeout(pollEvents, 180);
    });
    el.eventLevel.addEventListener("change", pollEvents);
    el.eventCategory.addEventListener("change", pollEvents);
  }

  async function switchAlgorithm(algo) {
    if (state.status?.algorithm === algo) return;
    try {
      await apiPost("/api/algorithm", { algorithm: algo });
      showToast(`Switched balancing strategy to ${algo.replace("_", " ")}`);
      pollCore();
    } catch (err) {
      showToast(err.message, true);
    }
  }

  // --- Polling Loops ---
  async function pollCore() {
    try {
      const [status, serversRes, metrics] = await Promise.all([
        apiGet("/api/status"),
        apiGet("/api/servers"),
        apiGet("/api/metrics")
      ]);

      state.status = status;
      state.metrics = metrics;

      // Compute real per-server request deltas for proportional topology animation
      const servers = serversRes.servers || [];
      for (const s of servers) {
        const prev = state.prevServerRequests.get(s.id);
        const delta = prev === undefined ? 0 : Math.max(0, s.requestsServed - prev);
        state.prevServerRequests.set(s.id, s.requestsServed);
        state.serverDeltaRps.set(s.id, delta);
      }
      state.servers = servers;

      renderTopbar();
      renderKpis();
      renderServersTable();
      if (state.activeTab === "analytics") {
        updateAnalyticsCharts();
      }
    } catch (err) {
      // Backend may be restarting; keep UI quiet unless persistent
      console.error("Core poll error:", err);
    }
  }

  async function pollEvents() {
    try {
      const params = new URLSearchParams({
        level: el.eventLevel.value,
        category: el.eventCategory.value,
        q: el.eventSearch.value.trim(),
        limit: "150"
      });
      const data = await apiGet(`/api/events?${params.toString()}`);
      renderEventsTable(data.events || []);
    } catch (err) {
      console.error("Events poll error:", err);
    }
  }

  async function pollArena() {
    try {
      const data = await apiGet("/api/arena/status");
      state.arena = data;
      renderArenaState(data);
    } catch (err) {
      console.error("Arena poll error:", err);
    }
  }

  // --- Rendering: Topbar & Status Banners ---
  function renderTopbar() {
    const st = state.status;
    if (!st) return;

    el.btnAlgoRR.classList.toggle("active", st.algorithm === "ROUND_ROBIN");
    el.btnAlgoLC.classList.toggle("active", st.algorithm === "LEAST_CONNECTIONS");
    el.btnAlgoRR.disabled = st.arenaRunning;
    el.btnAlgoLC.disabled = st.arenaRunning;

    const loadActive = Boolean(st.load?.active);
    el.btnRush.disabled = loadActive || st.arenaRunning;
    el.btnStopLoad.classList.toggle("hidden", !loadActive);

    const chaosActive = Boolean(st.chaos?.active);
    el.btnChaos.classList.toggle("active", chaosActive);
    el.btnChaos.textContent = chaosActive ? "Stop Chaos" : "Chaos Mode";
    el.btnChaos.disabled = st.arenaRunning;

    const showChaosBanner = chaosActive || (st.chaos?.kills > 0);
    const showAnyBanner = loadActive || showChaosBanner;
    el.statusStrip.classList.toggle("hidden", !showAnyBanner);

    el.rushBanner.classList.toggle("hidden", !loadActive);
    if (loadActive) {
      el.rushStageText.textContent = st.load.stageLabel;
      el.rushProgressBar.style.width = `${st.load.progressPct}%`;
      el.rushPctText.textContent = `${st.load.progressPct}%`;
    }

    el.chaosBanner.classList.toggle("hidden", !showChaosBanner);
    if (showChaosBanner) {
      const c = st.chaos;
      const prefix = c.active ? "Active — " : "Last Run — ";
      el.chaosSummaryText.textContent =
        `${prefix}${c.kills} kills · ${c.restores} restores · ${fmtNum(c.failuresDuringChaos)} failed of ${fmtNum(c.requestsDuringChaos)} requests`;
    }
  }

  // --- Rendering: Control Room KPIs ---
  function renderKpis() {
    const m = state.metrics;
    if (!m) return;

    const hasData = Boolean(m.hasData);
    el.topologyEmpty.classList.toggle("hidden", hasData || (m.activeConnections > 0));

    el.kpiTotal.textContent = hasData ? fmtNum(m.totalRequests) : "—";
    el.kpiRetries.textContent = hasData
      ? `${fmtNum(m.totalRetries)} failover retries`
      : "Waiting for traffic";

    el.kpiRps.textContent = hasData ? fmtNum(m.requestsPerSec) : "—";
    el.kpiActive.textContent = fmtNum(m.activeConnections);

    el.kpiHealthy.textContent = `${m.healthyServers} / ${m.totalServers}`;
    el.kpiHealthy.className = "kpi-value mono " + (
      m.healthyServers === m.totalServers ? "healthy"
        : m.healthyServers > 0 ? "warning" : "failed"
    );

    el.kpiFailures.textContent = hasData ? fmtNum(m.totalFailures) : "—";
    el.kpiFailures.className = "kpi-value mono " + (m.totalFailures > 0 ? "failed" : "");

    el.kpiAvgLat.textContent = hasData ? `${m.avgLatencyMs.toFixed(1)} ms` : "—";
    el.kpiP95Lat.textContent = hasData ? `${m.p95LatencyMs.toFixed(1)} ms` : "—";
  }

  // --- Rendering: Servers Table ---
  function renderServersTable() {
    const servers = state.servers;
    if (!servers.length) return;

    // Preserve active delay input if user is typing inside it
    const activeEl = document.activeElement;
    const editingId = activeEl && activeEl.classList.contains("delay-input") ? activeEl.dataset.id : null;
    const editingVal = editingId ? activeEl.value : null;

    el.serversTableBody.innerHTML = servers.map((s) => {
      let healthBadge;
      if (s.healthy && s.running) {
        healthBadge = `<span class="badge badge-healthy">HEALTHY</span>`;
      } else if (!s.healthy && s.running) {
        healthBadge = `<span class="badge badge-warn">RECOVERING (${s.consecutiveSuccesses}/2)</span>`;
      } else if (s.healthy && !s.running) {
        healthBadge = `<span class="badge badge-warn">FAILING (${s.consecutiveFailures}/2)</span>`;
      } else {
        healthBadge = `<span class="badge badge-failed">OFFLINE</span>`;
      }

      const latText = s.requestsServed > 0
        ? `${s.avgLatencyMs.toFixed(1)} / ${s.p95LatencyMs.toFixed(1)} ms`
        : "—";

      const checkText = s.lastCheckEpochMs > 0
        ? `${fmtShortTime(s.lastCheckEpochMs)} (${escapeHtml(s.lastCheckStatus)})`
        : "Pending";

      const actionBtn = s.running
        ? `<button class="btn btn-danger js-kill" data-id="${escapeHtml(s.id)}">Kill Server</button>`
        : `<button class="btn btn-success js-restore" data-id="${escapeHtml(s.id)}">Restore</button>`;

      const delayVal = editingId === s.id ? editingVal : s.delayMs;

      return `
        <tr>
          <td>
            <strong>${escapeHtml(s.name)}</strong>
            <div class="muted mono" style="font-size:11.5px;">${escapeHtml(s.id)}</div>
          </td>
          <td>${healthBadge}</td>
          <td class="mono">:${s.port}</td>
          <td>
            <div class="delay-control">
              <input class="delay-input" type="number" min="0" max="3000" data-id="${escapeHtml(s.id)}" value="${escapeHtml(delayVal)}" />
              <button class="btn js-set-delay" style="padding:4px 8px;font-size:11.5px;" data-id="${escapeHtml(s.id)}">Set</button>
            </div>
          </td>
          <td class="mono">${fmtNum(s.activeConnections)}</td>
          <td class="mono">${fmtNum(s.requestsServed)}</td>
          <td class="mono">${latText}</td>
          <td class="mono muted">${checkText}</td>
          <td>${actionBtn}</td>
        </tr>
      `;
    }).join("");

    if (editingId) {
      const restoredInput = el.serversTableBody.querySelector(`.delay-input[data-id="${editingId}"]`);
      if (restoredInput) {
        restoredInput.focus();
        restoredInput.selectionStart = restoredInput.selectionEnd = restoredInput.value.length;
      }
    }

    el.serversTableBody.querySelectorAll(".js-kill").forEach((btn) => {
      btn.addEventListener("click", async () => {
        try {
          await apiPost("/api/servers/kill", { id: btn.dataset.id });
          showToast(`Closed listening socket for ${btn.dataset.id}`);
          pollCore();
        } catch (err) {
          showToast(err.message, true);
        }
      });
    });

    el.serversTableBody.querySelectorAll(".js-restore").forEach((btn) => {
      btn.addEventListener("click", async () => {
        try {
          await apiPost("/api/servers/restore", { id: btn.dataset.id });
          showToast(`Reopened socket for ${btn.dataset.id} (awaiting 2 health checks)`);
          pollCore();
        } catch (err) {
          showToast(err.message, true);
        }
      });
    });

    el.serversTableBody.querySelectorAll(".js-set-delay").forEach((btn) => {
      btn.addEventListener("click", async () => {
        const id = btn.dataset.id;
        const input = el.serversTableBody.querySelector(`.delay-input[data-id="${id}"]`);
        const delayMs = parseInt(input?.value, 10);
        if (Number.isNaN(delayMs) || delayMs < 0 || delayMs > 3000) {
          showToast("Delay must be between 0 and 3000 ms", true);
          return;
        }
        try {
          await apiPost("/api/servers/delay", { id, delayMs });
          showToast(`Updated ${id} processing delay to ${delayMs} ms`);
          pollCore();
        } catch (err) {
          showToast(err.message, true);
        }
      });
    });
  }

  // --- Rendering: Analytics (Chart.js) ---
  function baseChartOptions(yLabel) {
    return {
      responsive: true,
      maintainAspectRatio: false,
      animation: false,
      plugins: {
        legend: {
          labels: { color: COLORS.muted, boxWidth: 12, font: { size: 12 } }
        }
      },
      scales: {
        x: {
          ticks: { color: COLORS.muted, maxTicksLimit: 8, font: { size: 11 } },
          grid: { color: "rgba(38, 50, 72, 0.45)" }
        },
        y: {
          beginAtZero: true,
          title: { display: Boolean(yLabel), text: yLabel, color: COLORS.muted, font: { size: 11 } },
          ticks: { color: COLORS.muted, font: { size: 11 } },
          grid: { color: "rgba(38, 50, 72, 0.45)" }
        }
      }
    };
  }

  function ensureAnalyticsCharts() {
    if (typeof Chart === "undefined" || state.charts.rps) return;

    state.charts.rps = new Chart(document.getElementById("chartRps"), {
      type: "line",
      data: {
        labels: [],
        datasets: [{
          label: "Req / sec",
          data: [],
          borderColor: COLORS.violet,
          backgroundColor: "rgba(139, 92, 246, 0.16)",
          borderWidth: 2,
          pointRadius: 0,
          fill: true,
          tension: 0.25
        }]
      },
      options: baseChartOptions("req/s")
    });

    state.charts.latency = new Chart(document.getElementById("chartLatency"), {
      type: "line",
      data: {
        labels: [],
        datasets: [
          {
            label: "Avg (ms)",
            data: [],
            borderColor: COLORS.cyan,
            borderWidth: 2,
            pointRadius: 0,
            tension: 0.25
          },
          {
            label: "p95 (ms)",
            data: [],
            borderColor: COLORS.warning,
            borderWidth: 2,
            pointRadius: 0,
            tension: 0.25
          }
        ]
      },
      options: baseChartOptions("ms")
    });

    state.charts.errors = new Chart(document.getElementById("chartErrors"), {
      type: "line",
      data: {
        labels: [],
        datasets: [{
          label: "Error Rate (%)",
          data: [],
          borderColor: COLORS.failed,
          backgroundColor: "rgba(244, 63, 94, 0.16)",
          borderWidth: 2,
          pointRadius: 0,
          fill: true,
          tension: 0.2
        }]
      },
      options: baseChartOptions("%")
    });

    state.charts.share = new Chart(document.getElementById("chartShare"), {
      type: "doughnut",
      data: {
        labels: [],
        datasets: [{
          data: [],
          backgroundColor: [COLORS.violet, COLORS.cyan, COLORS.healthy],
          borderColor: COLORS.card,
          borderWidth: 3
        }]
      },
      options: {
        responsive: true,
        maintainAspectRatio: false,
        animation: false,
        cutout: "62%",
        plugins: {
          legend: {
            position: "bottom",
            labels: { color: COLORS.text, padding: 14, font: { size: 12 } }
          }
        }
      }
    });
  }

  function updateAnalyticsCharts() {
    const m = state.metrics;
    const hasHistory = Boolean(m && m.hasData && m.history && m.history.length > 0);

    el.analyticsEmpty.classList.toggle("hidden", hasHistory);
    el.analyticsGrid.classList.toggle("hidden", !hasHistory);
    if (!hasHistory) return;

    ensureAnalyticsCharts();
    if (!state.charts.rps) return;

    const labels = m.history.map((b) => fmtShortTime(b.timestampMs));
    state.charts.rps.data.labels = labels;
    state.charts.rps.data.datasets[0].data = m.history.map((b) => b.rps);
    state.charts.rps.update("none");

    state.charts.latency.data.labels = labels;
    state.charts.latency.data.datasets[0].data = m.history.map((b) => b.avgLatencyMs);
    state.charts.latency.data.datasets[1].data = m.history.map((b) => b.p95LatencyMs);
    state.charts.latency.update("none");

    state.charts.errors.data.labels = labels;
    state.charts.errors.data.datasets[0].data = m.history.map((b) => b.errorRatePct);
    state.charts.errors.update("none");

    state.charts.share.data.labels = state.servers.map((s) => `${s.name} (:${s.port})`);
    state.charts.share.data.datasets[0].data = state.servers.map((s) => s.requestsServed);
    state.charts.share.update("none");
  }

  // --- Rendering: Algorithm Arena ---
  function renderArenaState(data) {
    el.btnRunArena.disabled = Boolean(data.running);
    el.arenaProgressWrap.classList.toggle("hidden", !data.running);
    if (data.running) {
      el.arenaPhaseText.textContent = data.phase;
      el.arenaProgressPct.textContent = `${data.progressPct}%`;
      el.arenaProgressBar.style.width = `${data.progressPct}%`;
    }

    if (data.result) {
      renderArenaResult(data.result, false);
    } else {
      el.arenaEmpty.classList.remove("hidden");
      el.arenaResultsWrap.classList.add("hidden");
    }
  }

  function renderArenaResult(res, forceRedraw) {
    el.arenaEmpty.classList.add("hidden");
    el.arenaResultsWrap.classList.remove("hidden");

    if (!forceRedraw && state.lastArenaCompletedAt === res.completedAtMs) {
      return;
    }
    state.lastArenaCompletedAt = res.completedAtMs;

    const winnerLabel = res.winner === "TIE"
      ? "STATISTICAL TIE"
      : `WINNER: ${res.winner.replace("_", " ")}`;
    el.arenaWinnerBadge.textContent = winnerLabel;
    el.arenaVerdictText.textContent = res.verdict;

    const renderStats = (s) => `
      <dt>Total Requests</dt><dd>${fmtNum(s.totalRequests)}</dd>
      <dt>Throughput</dt><dd>${s.throughputRps.toFixed(1)} req/s</dd>
      <dt>Average Latency</dt><dd>${s.avgLatencyMs.toFixed(1)} ms</dd>
      <dt>p95 Latency</dt><dd>${s.p95LatencyMs.toFixed(1)} ms</dd>
      <dt>Errors</dt><dd>${fmtNum(s.errorCount)} (${s.errorRatePct.toFixed(2)}%)</dd>
    `;
    el.arenaRRStats.innerHTML = renderStats(res.roundRobin);
    el.arenaLCStats.innerHTML = renderStats(res.leastConnections);

    if (typeof Chart === "undefined") return;
    const serverIds = Object.keys(res.roundRobin.distribution || {});
    const labels = serverIds.map((id) => {
      const srv = state.servers.find((x) => x.id === id);
      return srv ? `${srv.name} (${srv.delayMs}ms)` : id;
    });
    const rrData = serverIds.map((id) => res.roundRobin.distribution[id] || 0);
    const lcData = serverIds.map((id) => res.leastConnections.distribution[id] || 0);

    if (state.charts.arenaDist) {
      state.charts.arenaDist.destroy();
    }
    state.charts.arenaDist = new Chart(document.getElementById("chartArenaDist"), {
      type: "bar",
      data: {
        labels,
        datasets: [
          { label: "Round Robin", data: rrData, backgroundColor: COLORS.violet, borderRadius: 5 },
          { label: "Least Connections", data: lcData, backgroundColor: COLORS.cyan, borderRadius: 5 }
        ]
      },
      options: baseChartOptions("requests served")
    });
  }

  // --- Rendering: Event Log ---
  function renderEventsTable(events) {
    if (!events.length) {
      el.eventsTableBody.innerHTML = `<tr><td colspan="4" class="empty-cell">No events matching the current filter.</td></tr>`;
      return;
    }

    el.eventsTableBody.innerHTML = events.map((ev) => {
      const badgeCls = ev.level === "ERROR" ? "badge-failed"
        : ev.level === "WARN" ? "badge-warn" : "badge-cyan";
      return `
        <tr>
          <td class="mono muted">${fmtTime(ev.timestampMs)}</td>
          <td><span class="badge ${badgeCls}">${escapeHtml(ev.level)}</span></td>
          <td class="mono">${escapeHtml(ev.category)}</td>
          <td>${escapeHtml(ev.message)}</td>
        </tr>
      `;
    }).join("");
  }

  // --- Animated Live Topology Canvas ---
  function resizeTopologyCanvas() {
    const canvas = el.topologyCanvas;
    if (!canvas) return;
    const rect = canvas.parentElement.getBoundingClientRect();
    if (rect.width <= 0 || rect.height <= 0) return;
    const dpr = window.devicePixelRatio || 1;
    canvas.width = Math.floor(rect.width * dpr);
    canvas.height = Math.floor(rect.height * dpr);
    const ctx = canvas.getContext("2d");
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  }

  function getTopologyLayout(w, h) {
    const client = { x: Math.max(76, w * 0.13), y: h * 0.5, label: "Students", sub: "HTTP Clients" };
    const proxy = {
      x: w * 0.48,
      y: h * 0.5,
      label: "PulseBalance",
      sub: state.status ? `${state.status.algorithm.replace("_", " ")} · :8080` : "L4 Proxy :8080"
    };
    const servers = state.servers.length ? state.servers : [
      { id: "srv-1", name: "Exam-Node-Alpha", port: 9001, healthy: true, running: true, activeConnections: 0, delayMs: 25 },
      { id: "srv-2", name: "Exam-Node-Beta", port: 9002, healthy: true, running: true, activeConnections: 0, delayMs: 65 },
      { id: "srv-3", name: "Exam-Node-Gamma", port: 9003, healthy: true, running: true, activeConnections: 0, delayMs: 120 }
    ];
    const spacing = h / (servers.length + 1);
    const nodes = servers.map((s, idx) => ({
      ...s,
      x: Math.min(w - 92, w * 0.84),
      y: spacing * (idx + 1)
    }));
    return { client, proxy, nodes };
  }

  function spawnParticles(layout, dtSec) {
    if (REDUCED_MOTION) return;
    const rps = state.metrics?.requestsPerSec || 0;
    const activeConns = state.metrics?.activeConnections || 0;

    // Ingress particles proportional to live RPS
    const ingressRate = rps > 0 ? Math.min(28, Math.max(2, rps / 12)) : (activeConns > 0 ? 2 : 0);
    if (Math.random() < ingressRate * dtSec && state.particles.length < 110) {
      state.particles.push({
        stage: "ingress",
        t: 0,
        speed: 0.72 + Math.random() * 0.25,
        color: COLORS.violet,
        targetId: null
      });
    }

    // Egress particles proportional to each server's real traffic share
    for (const node of layout.nodes) {
      if (!node.healthy || !node.running) continue;
      const srvDelta = state.serverDeltaRps.get(node.id) || 0;
      const rate = srvDelta > 0
        ? Math.min(18, Math.max(1.5, srvDelta / 8))
        : (node.activeConnections > 0 ? 1.5 : 0);
      if (Math.random() < rate * dtSec && state.particles.length < 110) {
        state.particles.push({
          stage: "egress",
          t: 0,
          speed: 0.78 + Math.random() * 0.25,
          color: COLORS.cyan,
          targetId: node.id
        });
      }
    }
  }

  function drawRoundedBox(ctx, x, y, w, h, r, fill, stroke) {
    ctx.beginPath();
    ctx.roundRect(x - w / 2, y - h / 2, w, h, r);
    ctx.fillStyle = fill;
    ctx.fill();
    ctx.lineWidth = 1.5;
    ctx.strokeStyle = stroke;
    ctx.stroke();
  }

  function quadPoint(p0, cp, p1, t) {
    const inv = 1 - t;
    return {
      x: inv * inv * p0.x + 2 * inv * t * cp.x + t * t * p1.x,
      y: inv * inv * p0.y + 2 * inv * t * cp.y + t * t * p1.y
    };
  }

  function drawTopologyFrame(nowMs) {
    requestAnimationFrame(drawTopologyFrame);
    if (state.activeTab !== "control-room") return;

    const canvas = el.topologyCanvas;
    if (!canvas) return;
    const rect = canvas.parentElement.getBoundingClientRect();
    const w = rect.width;
    const h = rect.height;
    if (w <= 0 || h <= 0) return;

    const dtSec = state.lastFrameMs ? Math.min(0.05, (nowMs - state.lastFrameMs) / 1000) : 0.016;
    state.lastFrameMs = nowMs;

    const ctx = canvas.getContext("2d");
    ctx.clearRect(0, 0, w, h);

    const layout = getTopologyLayout(w, h);
    spawnParticles(layout, dtSec);

    // Draw Client -> Proxy link
    const hasFlow = (state.metrics?.requestsPerSec || 0) > 0 || (state.metrics?.activeConnections || 0) > 0;
    ctx.beginPath();
    ctx.moveTo(layout.client.x + 56, layout.client.y);
    ctx.lineTo(layout.proxy.x - 74, layout.proxy.y);
    ctx.strokeStyle = hasFlow ? "rgba(139, 92, 246, 0.55)" : COLORS.border;
    ctx.lineWidth = hasFlow ? 2.5 : 1.5;
    ctx.stroke();

    // Draw Proxy -> Backend curved links
    const totalDelta = layout.nodes.reduce((acc, n) => acc + (state.serverDeltaRps.get(n.id) || 0), 0);
    for (const node of layout.nodes) {
      const alive = node.healthy && node.running;
      const p0 = { x: layout.proxy.x + 74, y: layout.proxy.y };
      const p1 = { x: node.x - 74, y: node.y };
      const cp = { x: (p0.x + p1.x) / 2, y: node.y };

      ctx.save();
      ctx.beginPath();
      ctx.moveTo(p0.x, p0.y);
      ctx.quadraticCurveTo(cp.x, cp.y, p1.x, p1.y);
      if (!alive) {
        ctx.setLineDash([6, 6]);
        ctx.strokeStyle = "rgba(244, 63, 94, 0.45)";
        ctx.lineWidth = 1.5;
      } else {
        const share = totalDelta > 0 ? (state.serverDeltaRps.get(node.id) || 0) / totalDelta : 0;
        ctx.strokeStyle = share > 0 ? "rgba(34, 211, 238, 0.55)" : "rgba(16, 185, 129, 0.35)";
        ctx.lineWidth = 1.5 + share * 3.5;
      }
      ctx.stroke();
      ctx.restore();
    }

    // Update & draw flowing particles (reroute mid-flight if target backend dies)
    if (!REDUCED_MOTION) {
      const aliveNodes = layout.nodes.filter((n) => n.healthy && n.running);
      const nextParticles = [];
      for (const p of state.particles) {
        p.t += p.speed * dtSec;
        if (p.t >= 1) continue;

        let pos;
        if (p.stage === "ingress") {
          const sx = layout.client.x + 56;
          const ex = layout.proxy.x - 74;
          pos = { x: sx + (ex - sx) * p.t, y: layout.client.y };
        } else {
          let target = layout.nodes.find((n) => n.id === p.targetId);
          if (!target || !target.healthy || !target.running) {
            if (!aliveNodes.length) continue;
            target = aliveNodes[Math.floor(Math.random() * aliveNodes.length)];
            p.targetId = target.id;
            p.color = COLORS.warning; // Visually flag rerouted stream
          }
          const p0 = { x: layout.proxy.x + 74, y: layout.proxy.y };
          const p1 = { x: target.x - 74, y: target.y };
          const cp = { x: (p0.x + p1.x) / 2, y: target.y };
          pos = quadPoint(p0, cp, p1, p.t);
        }

        ctx.beginPath();
        ctx.arc(pos.x, pos.y, 3.6, 0, Math.PI * 2);
        ctx.fillStyle = p.color;
        ctx.fill();
        nextParticles.push(p);
      }
      state.particles = nextParticles;
    }

    // Draw Client node
    drawRoundedBox(ctx, layout.client.x, layout.client.y, 112, 64, 10, COLORS.card, COLORS.violet);
    ctx.fillStyle = COLORS.text;
    ctx.font = "600 13px Inter, Segoe UI, sans-serif";
    ctx.textAlign = "center";
    ctx.fillText(layout.client.label, layout.client.x, layout.client.y - 4);
    ctx.fillStyle = COLORS.muted;
    ctx.font = "11px Consolas, monospace";
    const usersText = state.status?.load?.active
      ? `${state.status.load.targetUsers} live users`
      : `${state.metrics?.requestsPerSec || 0} req/s`;
    ctx.fillText(usersText, layout.client.x, layout.client.y + 14);

    // Draw Load Balancer node
    drawRoundedBox(ctx, layout.proxy.x, layout.proxy.y, 148, 76, 12, COLORS.card, COLORS.cyan);
    ctx.fillStyle = COLORS.text;
    ctx.font = "700 13.5px Inter, Segoe UI, sans-serif";
    ctx.fillText(layout.proxy.label, layout.proxy.x, layout.proxy.y - 8);
    ctx.fillStyle = COLORS.cyan;
    ctx.font = "11px Consolas, monospace";
    ctx.fillText(layout.proxy.sub, layout.proxy.x, layout.proxy.y + 10);
    ctx.fillStyle = COLORS.muted;
    ctx.fillText(`Active: ${state.metrics?.activeConnections || 0}`, layout.proxy.x, layout.proxy.y + 26);

    // Draw Backend nodes
    for (const node of layout.nodes) {
      const isUp = node.healthy && node.running;
      const isTransition = node.healthy !== node.running;
      const stroke = isUp ? COLORS.healthy : (isTransition ? COLORS.warning : COLORS.failed);
      const fill = isUp ? COLORS.card : (isTransition ? "#1F1B12" : "#221219");

      drawRoundedBox(ctx, node.x, node.y, 148, 66, 10, fill, stroke);
      ctx.fillStyle = isUp ? COLORS.text : (isTransition ? COLORS.warning : COLORS.failed);
      ctx.font = "600 12.5px Inter, Segoe UI, sans-serif";
      ctx.fillText(`${node.name}`, node.x, node.y - 10);

      ctx.fillStyle = COLORS.muted;
      ctx.font = "11px Consolas, monospace";
      const statusStr = isUp
        ? `:${node.port} · ${node.activeConnections} conns`
        : (isTransition ? `:${node.port} · probing...` : `:${node.port} · OFFLINE`);
      ctx.fillText(statusStr, node.x, node.y + 7);
      ctx.fillText(`${node.delayMs}ms · ${fmtNum(node.requestsServed)} req`, node.x, node.y + 22);
    }
  }

  // --- Bootstrap ---
  function init() {
    initTabs();
    initControls();
    resizeTopologyCanvas();
    window.addEventListener("resize", resizeTopologyCanvas);

    pollCore();
    pollEvents();
    pollArena();

    setInterval(pollCore, 1000);
    setInterval(() => {
      if (state.activeTab === "events") pollEvents();
    }, 2000);
    setInterval(() => {
      if (state.activeTab === "arena" || state.arena?.running) pollArena();
    }, 1000);

    requestAnimationFrame(drawTopologyFrame);
  }

  document.addEventListener("DOMContentLoaded", init);
})();