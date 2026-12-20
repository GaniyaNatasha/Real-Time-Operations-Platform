import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
  Activity,
  AlertTriangle,
  CheckCircle2,
  Cpu,
  RefreshCw,
  Repeat,
  ShieldAlert,
  WifiOff,
  X,
} from "lucide-react";
import { API_BASE_URL, asList, opsApi } from "./api/opsApi";
import TelemetryChart from "./components/TelemetryChart";

const STATUS_TABS = ["ALL", "OPEN", "ACKNOWLEDGED", "RESOLVED"];

function describeRule(r) {
  switch (String(r.ruleType || "").toUpperCase()) {
    case "STALE_DEVICE":
      return `silent ≥ ${r.windowSeconds ?? "-"}s`;
    case "EVENT_TYPE":
      return `event = ${r.targetEventType ?? "-"}`;
    default:
      return `> ${r.thresholdValue ?? r.threshold ?? "-"}${r.targetEventType ? ` (${r.targetEventType})` : ""}`;
  }
}

function badgeStyle(status) {
  switch (status) {
    case "OPEN":
    case "OFFLINE":
    case "DOWN":
    case "FAILED":
    case "INCIDENT_OPENED":
    case "RECONNECTING":
      return { color: "#fca5a5", borderColor: "rgba(239,68,68,0.45)", background: "rgba(239,68,68,0.12)" };
    case "ACKNOWLEDGED":
    case "PENDING":
    case "COOLDOWN_SUPPRESSED":
    case "INCIDENT_UPDATED":
    case "SKIPPED":
      return { color: "#fcd34d", borderColor: "rgba(245,158,11,0.45)", background: "rgba(245,158,11,0.12)" };
    case "RESOLVED":
    case "UP":
    case "ONLINE":
    case "SENT":
    case "LIVE":
      return { color: "#6ee7b7", borderColor: "rgba(16,185,129,0.45)", background: "rgba(16,185,129,0.12)" };
    default:
      return { color: "#7dd3fc", borderColor: "rgba(56,189,248,0.35)", background: "rgba(56,189,248,0.1)" };
  }
}

function formatTs(value) {
  if (!value) return "-";
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString();
}

export default function App() {
  const [health, setHealth] = useState("CHECKING");
  const [lastRequestId, setLastRequestId] = useState("-");
  const [lastSyncedAt, setLastSyncedAt] = useState(null);
  const [pollMs, setPollMs] = useState(5000);
  const [statusFilter, setStatusFilter] = useState("ALL");

  const [incidents, setIncidents] = useState([]);
  const [selectedIncidentId, setSelectedIncidentId] = useState(null);
  const [rules, setRules] = useState([]);
  const [devices, setDevices] = useState([]);
  const [events, setEvents] = useState([]);
  const [outbox, setOutbox] = useState({ counts: {}, tasks: [] });
  const [evaluations, setEvaluations] = useState([]);
  const [live, setLive] = useState("CONNECTING");
  const refreshTimerRef = useRef(null);
  const [auditLog, setAuditLog] = useState([]);
  const [latencies, setLatencies] = useState([]);
  const [banner, setBanner] = useState(null);
  const [busy, setBusy] = useState(false);

  const [simForm, setSimForm] = useState({
    idempotencyKey: "ui-smoke-001",
    deviceCode: "DEV-01",
    metricName: "TEMPERATURE",
    metricValue: "96.0",
  });

  const [ruleForm, setRuleForm] = useState({
    name: "",
    ruleType: "THRESHOLD",
    thresholdValue: "80",
    targetEventType: "",
    windowSeconds: "300",
    severity: "WARNING",
    cooldownSeconds: "300",
  });

  const pushAudit = useCallback((label, status, requestId, detail) => {
    setLastRequestId(requestId || "-");
    setAuditLog((prev) => [
      {
        id: `${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
        time: new Date().toLocaleTimeString(),
        label,
        status,
        requestId: requestId || "-",
        detail: typeof detail === "string" ? detail : JSON.stringify(detail),
      },
      ...prev.slice(0, 19),
    ]);
  }, []);

  const refreshAll = useCallback(async () => {
    setBusy(true);
    try {
      const [h, inc, r, dev, ev, ob, evals] = await Promise.allSettled([
        opsApi.health(),
        opsApi.listIncidents(),
        opsApi.listRules(),
        opsApi.listDevices(),
        opsApi.listEvents(),
        opsApi.listOutbox(),
        opsApi.listEvaluations({ limit: 100 }),
      ]);

      const samples = [];
      let apiReachable = false;

      if (h.status === "fulfilled") {
        apiReachable = true;
        setHealth(h.value.data?.status || h.value.status || "UP");
        setLastRequestId(h.value.requestId);
        if (typeof h.value.durationMs === "number") samples.push(h.value.durationMs);
      }
      if (inc.status === "fulfilled") {
        apiReachable = true;
        setIncidents(asList(inc.value.data));
        if (typeof inc.value.durationMs === "number") samples.push(inc.value.durationMs);
      }
      if (r.status === "fulfilled") {
        apiReachable = true;
        setRules(asList(r.value.data));
      }
      if (dev.status === "fulfilled") {
        apiReachable = true;
        setDevices(asList(dev.value.data));
      }
      if (ev.status === "fulfilled") {
        apiReachable = true;
        setEvents(asList(ev.value.data));
      }

      if (ob.status === "fulfilled" && ob.value.data) {
        setOutbox({ counts: ob.value.data.counts || {}, tasks: asList(ob.value.data.tasks) });
      }
      if (evals.status === "fulfilled") {
        setEvaluations(asList(evals.value.data));
      }

      if (apiReachable) {
        setLastSyncedAt(new Date().toLocaleTimeString());
        setBanner((prev) => (prev?.type === "outage" ? { type: "ok", text: "Connection restored; live telemetry resumed." } : prev));
      } else {
        setHealth("DOWN");
        setBanner({
          type: "outage",
          text: "Backend unreachable. Showing last cached snapshot; polling continues automatically.",
        });
      }

      if (samples.length) setLatencies(samples);
    } finally {
      setBusy(false);
    }
  }, []);

  useEffect(() => {
    refreshAll();
  }, [refreshAll]);

  // Live push (Server-Sent Events). The server only sends a "something changed" hint; we then
  // re-fetch through the normal REST calls. Hints are debounced so a burst causes one refresh.
  // EventSource reconnects by itself; every (re)connect triggers a full resync, so anything that
  // happened while the connection was down is picked up. Polling stays on as a safety net.
  useEffect(() => {
    if (typeof EventSource === "undefined") {
      setLive("UNSUPPORTED");
      return undefined;
    }
    const scheduleRefresh = () => {
      if (refreshTimerRef.current) return;
      refreshTimerRef.current = setTimeout(() => {
        refreshTimerRef.current = null;
        refreshAll();
      }, 300);
    };
    const es = new EventSource(`${API_BASE_URL}/api/v1/stream`);
    es.onopen = () => {
      setLive("LIVE");
      scheduleRefresh();
    };
    es.addEventListener("ops", scheduleRefresh);
    es.onerror = () => setLive("RECONNECTING");
    return () => {
      es.close();
      if (refreshTimerRef.current) {
        clearTimeout(refreshTimerRef.current);
        refreshTimerRef.current = null;
      }
    };
  }, [refreshAll]);

  useEffect(() => {
    if (!pollMs) return;
    const timer = setInterval(refreshAll, pollMs);
    return () => clearInterval(timer);
  }, [pollMs, refreshAll]);

  const filteredIncidents = useMemo(() => {
    if (statusFilter === "ALL") return incidents;
    return incidents.filter((item) => item.status === statusFilter);
  }, [incidents, statusFilter]);

  const incidentWhy = useMemo(() => {
    const inc = incidents.find((item) => item.id === selectedIncidentId);
    if (!inc) return [];
    return evaluations
      .filter((e) => e.ruleId === inc.ruleId && e.deviceId === inc.deviceId)
      .slice(0, 6);
  }, [incidents, evaluations, selectedIncidentId]);

  const selectedIncident = useMemo(
    () => incidents.find((item) => item.id === selectedIncidentId) || null,
    [incidents, selectedIncidentId]
  );

  const triggeredEvent = useMemo(() => {
    if (!selectedIncident?.triggerEventId) return null;
    return events.find((ev) => ev.id === selectedIncident.triggerEventId) || null;
  }, [events, selectedIncident]);

  const kpis = useMemo(() => {
    const active = incidents.filter((i) => i.status !== "RESOLVED").length;
    const enabledRules = rules.filter((r) => r.enabled).length;
    // Dedup rate = of all explicit "Replay Same Key" requests, how many were
    // recognised by the backend as duplicates. Always between 0% and 100%.
    const replayEntries = auditLog.filter((a) => a.label.includes("REPLAY"));
    const dedupHits = replayEntries.filter((a) => a.detail.includes('"deduplicated":true')).length;
    const hitRate = replayEntries.length
      ? `${Math.round((dedupHits / replayEntries.length) * 100)}%`
      : "n/a";
    const avgMs = latencies.length
      ? `${Math.round(latencies.reduce((a, b) => a + b, 0) / latencies.length)} ms`
      : "-";
    return { active, enabledRules, hitRate, avgMs };
  }, [incidents, rules, auditLog, latencies]);

  const activeThreshold = useMemo(() => {
    const enabled = rules.find((r) => r.enabled && typeof r.thresholdValue === "number");
    return enabled?.thresholdValue ?? rules[0]?.thresholdValue ?? 80;
  }, [rules]);

  async function handleIngest(e, replaySameKey = false) {
    if (e) e.preventDefault();
    const rawKey = simForm.idempotencyKey.trim();
const key = replaySameKey
  ? rawKey
  : (rawKey || `ui-${Date.now().toString(36).slice(-4)}`);

    if (!replaySameKey) {
      setSimForm((prev) => ({ ...prev, idempotencyKey: key }));
    }

    const payload = {
      idempotencyKey: key,
      deviceCode: simForm.deviceCode.trim(),
      metricName: simForm.metricName.trim(),
      ...(String(simForm.metricValue).trim() !== ""
        ? { metricValue: Number(simForm.metricValue) }
        : {}),
      occurredAt: new Date().toISOString(),
    };

    try {
      const res = await opsApi.ingestEvent(payload);
      const isDup = Boolean(res.data?.deduplicated);
      pushAudit(replaySameKey ? "REPLAY POST /events" : "POST /events", res.status, res.requestId, res.data);
      setBanner({
        type: isDup ? "info" : "ok",
        text: isDup
          ? `Deduplicated replay for ${key} (eventId=${res.data?.eventId}, X-Request-Id=${res.requestId})`
          : `Event accepted for ${key} (X-Request-Id=${res.requestId})`,
      });
      await refreshAll();
    } catch (err) {
      pushAudit("POST /events", err.status || "ERR", err.requestId, err.message);
      setBanner({ type: "error", text: `${err.status || "Error"}: ${err.message}` });
    }
  }

  async function handleIncidentAction(id, action) {
    try {
      const res = action === "ack" ? await opsApi.ackIncident(id) : await opsApi.resolveIncident(id);
      pushAudit(`${action.toUpperCase()} /incidents/${id}`, res.status, res.requestId, res.data);
      setBanner({ type: "ok", text: `Incident #${id} ${action}ed.` });
      await refreshAll();
    } catch (err) {
      pushAudit(`${action.toUpperCase()} /incidents/${id}`, err.status || "ERR", err.requestId, err.message);
      setBanner({
        type: "error",
        text: `Incident #${id} ${action} rejected (${err.status || "ERR"}): ${err.message}`,
      });
    }
  }

  async function handleCreateRule(e) {
    e.preventDefault();
    const payload = {
      name: ruleForm.name.trim(),
      ruleType: ruleForm.ruleType,
      severity: ruleForm.severity,
      cooldownSeconds: Number(ruleForm.cooldownSeconds),
      enabled: true,
    };
    if (ruleForm.ruleType === "THRESHOLD") {
      payload.thresholdValue = Number(ruleForm.thresholdValue);
      if (ruleForm.targetEventType.trim()) payload.targetEventType = ruleForm.targetEventType.trim();
    } else if (ruleForm.ruleType === "EVENT_TYPE") {
      payload.targetEventType = ruleForm.targetEventType.trim();
    } else {
      payload.windowSeconds = Number(ruleForm.windowSeconds);
    }
    try {
      const res = await opsApi.createRule(payload);
      pushAudit("POST /rules", res.status, res.requestId, payload);
      setBanner({ type: "ok", text: `Rule "${payload.name}" created (X-Request-Id=${res.requestId})` });
      setRuleForm((prev) => ({ ...prev, name: "" }));
      await refreshAll();
    } catch (err) {
      pushAudit("POST /rules", err.status || "ERR", err.requestId, err.message);
      setBanner({ type: "error", text: `Rule not created: ${err.message}` });
    }
  }

  async function handleRetryOutbox(taskId) {
    try {
      const res = await opsApi.retryOutbox(taskId);
      pushAudit(`POST /outbox/${taskId}/retry`, res.status, res.requestId, res.data);
      await refreshAll();
    } catch (err) {
      setBanner({ type: "error", text: `Retry failed: ${err.message}` });
    }
  }

  async function handleToggleRule(rule) {
    const nextEnabled = !rule.enabled;
    try {
      const res = await opsApi.toggleRule(rule.id, nextEnabled);
      pushAudit(`PATCH /rules/${rule.id}`, res.status, res.requestId, { enabled: nextEnabled });
      await refreshAll();
    } catch (err) {
      pushAudit(`PATCH /rules/${rule.id}`, err.status || "ERR", err.requestId, err.message);
      setBanner({ type: "error", text: `Rule #${rule.id} toggle failed: ${err.message}` });
    }
  }

  return (
    <div className="shell">
      <header className="topbar">
        <div className="row">
          <Activity size={20} color="#38bdf8" />
          <strong>Live Operations Dashboard</strong>
          <span className="badge" style={badgeStyle(health)}>
            API: {health}
          </span>
          <span className="badge" style={badgeStyle(live)} title="Server-Sent Events connection">
            Live: {live}
          </span>
          <span className="badge mono">X-Request-Id: {lastRequestId}</span>
          {lastSyncedAt && (
            <span className="mono" style={{ fontSize: 12, color: "var(--muted)" }}>
              Synced: {lastSyncedAt}
            </span>
          )}
        </div>

        <div className="row">
          <select
            style={{ width: "auto" }}
            value={pollMs}
            onChange={(e) => setPollMs(Number(e.target.value))}
          >
            <option value={0}>Polling: Off</option>
            <option value={5000}>Polling: 5s</option>
            <option value={15000}>Polling: 15s</option>
          </select>
          <button onClick={refreshAll} disabled={busy}>
            <span className="row">
              <RefreshCw size={14} />
              {busy ? "Syncing..." : "Refresh"}
            </span>
          </button>
        </div>
      </header>

      <section style={{ display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(180px, 1fr))", gap: 12 }}>
        <div className="card">
          <div style={{ fontSize: 12, color: "var(--muted)" }}>Active Incidents</div>
          <div className="mono" style={{ fontSize: 24, fontWeight: 700 }}>{kpis.active}</div>
        </div>
        <div className="card">
          <div style={{ fontSize: 12, color: "var(--muted)" }}>Enabled Rules</div>
          <div className="mono" style={{ fontSize: 24, fontWeight: 700 }}>{kpis.enabledRules} / {rules.length}</div>
        </div>
        <div className="card">
          <div style={{ fontSize: 12, color: "var(--muted)" }}>Replay Dedup Rate</div>
          <div className="mono" style={{ fontSize: 24, fontWeight: 700 }}>{kpis.hitRate}</div>
        </div>
        <div className="card">
          <div style={{ fontSize: 12, color: "var(--muted)" }}>API Latency</div>
          <div className="mono" style={{ fontSize: 24, fontWeight: 700 }}>{kpis.avgMs}</div>
        </div>
      </section>

      {banner && (
        <div
          className="card row"
          style={{
            borderColor:
              banner.type === "error" || banner.type === "outage"
                ? "rgba(239,68,68,0.5)"
                : banner.type === "info"
                  ? "rgba(56,189,248,0.5)"
                  : "rgba(16,185,129,0.5)",
          }}
        >
          {banner.type === "outage" ? (
            <WifiOff size={16} color="#f87171" />
          ) : banner.type === "error" ? (
            <ShieldAlert size={16} color="#f87171" />
          ) : (
            <CheckCircle2 size={16} color="#34d399" />
          )}
          <span>{banner.text}</span>
        </div>
      )}

      <TelemetryChart events={events} threshold={activeThreshold} />

      <main className="grid-main">
        <section className="card">
          <div className="row" style={{ justifyContent: "space-between", marginBottom: 12 }}>
            <div className="row">
              <AlertTriangle size={17} color="#f59e0b" />
              <strong>Incidents Queue</strong>
              <span className="badge mono">{filteredIncidents.length}</span>
            </div>
            <div className="row">
              {STATUS_TABS.map((tab) => (
                <button
                  key={tab}
                  className={statusFilter === tab ? "primary" : ""}
                  onClick={() => setStatusFilter(tab)}
                >
                  {tab}
                </button>
              ))}
            </div>
          </div>

          <table>
            <thead>
              <tr>
                <th>ID</th>
                <th>Status</th>
                <th>Severity</th>
                <th>Dedup Key</th>
                <th>Actions</th>
              </tr>
            </thead>
            <tbody>
              {filteredIncidents.length === 0 ? (
                <tr>
                  <td colSpan={5} style={{ color: "var(--muted)" }}>
                    No incidents in {statusFilter}.
                  </td>
                </tr>
              ) : (
                filteredIncidents.map((inc) => (
                  <tr
                    key={inc.id}
                    onClick={() => setSelectedIncidentId(inc.id)}
                    style={{
                      cursor: "pointer",
                      background: inc.id === selectedIncidentId ? "rgba(56,189,248,0.08)" : "transparent",
                    }}
                  >
                    <td className="mono">#{inc.id}</td>
                    <td>
                      <span className="badge" style={badgeStyle(inc.status)}>
                        {inc.status}
                      </span>
                    </td>
                    <td className="mono">{inc.severity || "-"}</td>
                    <td className="mono">{inc.dedupKey || "-"}</td>
                    <td onClick={(e) => e.stopPropagation()}>
                      <div className="row">
                        <button
                          disabled={inc.status !== "OPEN"}
                          onClick={() => handleIncidentAction(inc.id, "ack")}
                        >
                          Ack
                        </button>
                        <button
                          disabled={inc.status === "RESOLVED"}
                          onClick={() => handleIncidentAction(inc.id, "resolve")}
                        >
                          Resolve
                        </button>
                      </div>
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>

          {selectedIncident && (
            <div
              className="card"
              style={{ marginTop: 14, background: "var(--panel-2)", display: "grid", gap: 8 }}
            >
              <div className="row" style={{ justifyContent: "space-between" }}>
                <strong>
                  Incident #{selectedIncident.id} — {selectedIncident.title || selectedIncident.ruleName || "Details"}
                </strong>
                <button onClick={() => setSelectedIncidentId(null)}>
                  <span className="row">
                    <X size={14} />
                    Close
                  </span>
                </button>
              </div>
              <div style={{ fontSize: 13 }}>{selectedIncident.summary || "No summary available."}</div>
              <div className="row mono" style={{ fontSize: 12, color: "var(--muted)" }}>
                <span>Device: {selectedIncident.deviceCode || "-"}</span>
                <span>Rule: {selectedIncident.ruleName || "-"}</span>
                <span>Trigger Event ID: {selectedIncident.triggerEventId ?? "-"}</span>
              </div>
              <div className="row mono" style={{ fontSize: 12, color: "var(--muted)" }}>
                <span>First Seen: {formatTs(selectedIncident.firstSeenAt)}</span>
                <span>Acked: {formatTs(selectedIncident.acknowledgedAt)}</span>
                <span>Resolved: {formatTs(selectedIncident.resolvedAt)}</span>
              </div>
              {triggeredEvent && (
                <div className="mono" style={{ fontSize: 12, color: "var(--text)" }}>
                  Trigger Event: {triggeredEvent.eventId} ({triggeredEvent.eventType},{" "}
                  {triggeredEvent.temperatureC ?? "-"}°C, status={triggeredEvent.processingStatus})
                </div>
              )}
              <div style={{ fontSize: 12, color: "var(--muted)", marginTop: 4 }}>Why this incident exists</div>
              {incidentWhy.length === 0 && (
                <div className="mono" style={{ fontSize: 12, color: "var(--muted)" }}>No recorded evaluations.</div>
              )}
              {incidentWhy.map((e) => (
                <div key={e.id} className="mono" style={{ fontSize: 12 }}>
                  <span className="badge" style={badgeStyle(e.outcome)}>{e.outcome}</span>{" "}
                  {formatTs(e.evaluatedAt)}: {e.reason}
                </div>
              ))}
            </div>
          )}
        </section>

        <aside style={{ display: "grid", gap: 16 }}>
          <form className="card" onSubmit={(e) => handleIngest(e, false)} style={{ display: "grid", gap: 10 }}>
            <strong>Event Simulator</strong>
            <label style={{ fontSize: 12, color: "var(--muted)" }}>
              Idempotency Key
              <input
                className="mono"
                value={simForm.idempotencyKey}
                onChange={(e) => setSimForm({ ...simForm, idempotencyKey: e.target.value })}
                required
              />
            </label>
            <div style={{ display: "grid", gridTemplateColumns: "1fr 1fr", gap: 8 }}>
              <label style={{ fontSize: 12, color: "var(--muted)" }}>
                Device Code
                <input
                  className="mono"
                  value={simForm.deviceCode}
                  onChange={(e) => setSimForm({ ...simForm, deviceCode: e.target.value })}
                  required
                />
              </label>
              <label style={{ fontSize: 12, color: "var(--muted)" }}>
                Metric Value (optional)
                <input
                  className="mono"
                  type="number"
                  step="0.1"
                  value={simForm.metricValue}
                  onChange={(e) => setSimForm({ ...simForm, metricValue: e.target.value })}
                />
              </label>
            </div>
            <label style={{ fontSize: 12, color: "var(--muted)" }}>
              Metric / Event Type
              <input
                className="mono"
                value={simForm.metricName}
                onChange={(e) => setSimForm({ ...simForm, metricName: e.target.value })}
                required
              />
            </label>
            <div className="row">
              <button type="submit" className="primary">
                Send Event
              </button>
              <button type="button" onClick={() => handleIngest(null, true)}>
                <span className="row">
                  <Repeat size={14} />
                  Replay Same Key
                </span>
              </button>
            </div>
          </form>

          <section className="card">
            <div className="row" style={{ gap: 6, marginBottom: 8 }}>
              <Cpu size={16} color="#38bdf8" />
              <strong>Registered Devices ({devices.length})</strong>
            </div>
            <table>
              <thead>
                <tr>
                  <th>Code</th>
                  <th>Status</th>
                  <th>Last Seen</th>
                </tr>
              </thead>
              <tbody>
                {devices.length === 0 ? (
                  <tr>
                    <td colSpan={3} style={{ color: "var(--muted)" }}>
                      No devices registered.
                    </td>
                  </tr>
                ) : (
                  devices.map((d) => (
                    <tr key={d.id ?? d.deviceCode}>
                      <td className="mono">{d.deviceCode}</td>
                      <td>
                        <span className="badge" style={badgeStyle(d.status)}>
                          {d.status || "UNKNOWN"}
                        </span>
                      </td>
                      <td className="mono" style={{ fontSize: 12 }}>
                        {formatTs(d.lastSeenAt)}
                      </td>
                    </tr>
                  ))
                )}
              </tbody>
            </table>
          </section>

          <section className="card">
            <strong style={{ display: "block", marginBottom: 8 }}>Rules ({rules.length})</strong>
            <table>
              <thead>
                <tr>
                  <th>Rule</th>
                  <th>Condition</th>
                  <th>State</th>
                </tr>
              </thead>
              <tbody>
                {rules.map((r) => (
                  <tr key={r.id}>
                    <td><div>{r.name || `Rule #${r.id}`}</div><div className="mono" style={{ fontSize: 11, color: "var(--muted)" }}>#{r.id} · {r.metricName || r.ruleType || "THRESHOLD"}</div></td>
                    <td className="mono">{describeRule(r)}</td>
                    <td>
                      <button onClick={() => handleToggleRule(r)}>
                        {r.enabled ? "Enabled" : "Disabled"}
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>

            <form onSubmit={handleCreateRule} style={{ display: "grid", gap: 8, marginTop: 14 }}>
              <strong style={{ fontSize: 13 }}>New rule</strong>
              <input
                placeholder="Rule name"
                value={ruleForm.name}
                onChange={(e) => setRuleForm({ ...ruleForm, name: e.target.value })}
                required
              />
              <select
                value={ruleForm.ruleType}
                onChange={(e) => setRuleForm({ ...ruleForm, ruleType: e.target.value })}
              >
                <option value="THRESHOLD">Threshold: value above limit</option>
                <option value="EVENT_TYPE">Event type: device reports X</option>
                <option value="STALE_DEVICE">Stale device: no report for N seconds</option>
              </select>
              {ruleForm.ruleType === "THRESHOLD" && (
                <input
                  className="mono"
                  type="number"
                  step="any"
                  placeholder="Threshold (e.g. 80)"
                  value={ruleForm.thresholdValue}
                  onChange={(e) => setRuleForm({ ...ruleForm, thresholdValue: e.target.value })}
                  required
                />
              )}
              {ruleForm.ruleType === "EVENT_TYPE" && (
                <input
                  className="mono"
                  placeholder="Event type (e.g. DOOR_OPEN)"
                  value={ruleForm.targetEventType}
                  onChange={(e) => setRuleForm({ ...ruleForm, targetEventType: e.target.value })}
                  required
                />
              )}
              {ruleForm.ruleType === "STALE_DEVICE" && (
                <input
                  className="mono"
                  type="number"
                  min="1"
                  placeholder="Max silence in seconds (e.g. 300)"
                  value={ruleForm.windowSeconds}
                  onChange={(e) => setRuleForm({ ...ruleForm, windowSeconds: e.target.value })}
                  required
                />
              )}
              <div style={{ display: "grid", gridTemplateColumns: "1fr 1fr", gap: 8 }}>
                <select
                  value={ruleForm.severity}
                  onChange={(e) => setRuleForm({ ...ruleForm, severity: e.target.value })}
                >
                  <option value="INFO">INFO</option>
                  <option value="WARNING">WARNING</option>
                  <option value="CRITICAL">CRITICAL</option>
                </select>
                <input
                  className="mono"
                  type="number"
                  min="0"
                  title="Cooldown seconds"
                  placeholder="Cooldown (s)"
                  value={ruleForm.cooldownSeconds}
                  onChange={(e) => setRuleForm({ ...ruleForm, cooldownSeconds: e.target.value })}
                  required
                />
              </div>
              <button type="submit" className="primary">Create rule</button>
            </form>
          </section>

          <section className="card">
            <div className="row" style={{ justifyContent: "space-between", marginBottom: 8 }}>
              <strong>Notifications</strong>
              <span className="mono" style={{ fontSize: 12, color: "var(--muted)" }}>
                sent {outbox.counts?.SENT ?? 0} · pending {outbox.counts?.PENDING ?? 0} · failed {outbox.counts?.FAILED ?? 0}
              </span>
            </div>
            <table>
              <thead>
                <tr>
                  <th>Incident</th>
                  <th>Status</th>
                  <th>Tries</th>
                  <th></th>
                </tr>
              </thead>
              <tbody>
                {outbox.tasks.slice(0, 8).map((t) => (
                  <tr key={t.id} title={t.lastError || ""}>
                    <td className="mono">#{t.incidentId}</td>
                    <td><span className="badge" style={badgeStyle(t.status)}>{t.status}</span></td>
                    <td className="mono">{t.attempts}</td>
                    <td>
                      {t.status === "FAILED" && <button onClick={() => handleRetryOutbox(t.id)}>Retry</button>}
                      {t.status === "PENDING" && t.attempts > 0 && (
                        <span className="mono" style={{ fontSize: 11, color: "var(--muted)" }}>retrying {formatTs(t.nextRetryAt)}</span>
                      )}
                    </td>
                  </tr>
                ))}
                {outbox.tasks.length === 0 && (
                  <tr><td colSpan={4} className="mono" style={{ color: "var(--muted)" }}>No notifications yet.</td></tr>
                )}
              </tbody>
            </table>
          </section>
        </aside>
      </main>

      <section className="card">
        <div className="row" style={{ justifyContent: "space-between", marginBottom: 8 }}>
          <strong>Rule Evaluation Log: why incidents were (or weren't) created</strong>
          <span className="mono" style={{ fontSize: 12, color: "var(--muted)" }}>latest {Math.min(evaluations.length, 15)}</span>
        </div>
        <table>
          <thead>
            <tr>
              <th>Time</th>
              <th>Rule</th>
              <th>Device</th>
              <th>Event</th>
              <th>Outcome</th>
              <th>Reason</th>
            </tr>
          </thead>
          <tbody>
            {evaluations.slice(0, 15).map((e) => (
              <tr key={e.id}>
                <td className="mono">{formatTs(e.evaluatedAt)}</td>
                <td>{e.ruleName}</td>
                <td className="mono">{e.deviceCode}</td>
                <td className="mono">{e.eventKey || "-"}</td>
                <td><span className="badge" style={badgeStyle(e.outcome)}>{e.outcome}</span></td>
                <td className="mono" style={{ fontSize: 12 }}>{e.reason}</td>
              </tr>
            ))}
            {evaluations.length === 0 && (
              <tr><td colSpan={6} className="mono" style={{ color: "var(--muted)" }}>No evaluations recorded yet.</td></tr>
            )}
          </tbody>
        </table>
      </section>

      <section className="card">
        <div className="row" style={{ justifyContent: "space-between", marginBottom: 8 }}>
          <strong>Correlation & Replay Audit Log</strong>
          <span className="mono" style={{ fontSize: 12, color: "var(--muted)" }}>
            Devices: {devices.length} · Events (latest): {events.length}
          </span>
        </div>
        <table>
          <thead>
            <tr>
              <th>Time</th>
              <th>Action</th>
              <th>Status</th>
              <th>X-Request-Id</th>
              <th>Payload</th>
            </tr>
          </thead>
          <tbody>
            {auditLog.length === 0 ? (
              <tr>
                <td colSpan={5} style={{ color: "var(--muted)" }}>
                  No mutations recorded yet. Send an event or replay a key to inspect correlation.
                </td>
              </tr>
            ) : (
              auditLog.map((entry) => (
                <tr key={entry.id}>
                  <td className="mono">{entry.time}</td>
                  <td className="mono">{entry.label}</td>
                  <td className="mono">{entry.status}</td>
                  <td className="mono">{entry.requestId}</td>
                  <td className="mono">
                    <details>
                      <summary style={{ cursor: "pointer", color: "var(--muted)" }}>View JSON</summary>
                      <pre style={{ margin: "6px 0 0", whiteSpace: "pre-wrap", wordBreak: "break-word" }}>
                        {entry.detail}
                      </pre>
                    </details>
                  </td>
                </tr>
              ))
            )}
          </tbody>
        </table>
      </section>
    </div>
  );
}