const BASE_URL = import.meta.env.VITE_API_BASE_URL || "http://localhost:8080";
export const API_BASE_URL = BASE_URL;

function makeRequestId() {
  return `ui-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 6)}`;
}

export function asList(payload) {
  if (Array.isArray(payload)) return payload;
  if (payload && Array.isArray(payload.content)) return payload.content;
  if (payload && Array.isArray(payload.value)) return payload.value;
  return [];
}

async function request(path, options = {}) {
  const requestId = options.requestId || makeRequestId();
  const started = performance.now();

  const res = await fetch(`${BASE_URL}${path}`, {
    ...options,
    headers: {
      "Content-Type": "application/json",
      "X-Request-Id": requestId,
      ...(options.headers || {}),
    },
  });

  const durationMs = Math.round(performance.now() - started);
  const echoedRequestId = res.headers.get("X-Request-Id") || requestId;
  const rawText = await res.text();

  let data = null;
  try {
    data = rawText ? JSON.parse(rawText) : null;
  } catch {
    data = rawText;
  }

  if (!res.ok) {
    const message =
      (data && typeof data === "object" && (data.message || data.error)) ||
      `HTTP ${res.status}`;
    const err = new Error(message);
    err.status = res.status;
    err.requestId = echoedRequestId;
    err.durationMs = durationMs;
    err.payload = data;
    throw err;
  }

  return { data, status: res.status, requestId: echoedRequestId, durationMs };
}

export const opsApi = {
  health: (requestId) => request("/actuator/health", { method: "GET", requestId }),
  listDevices: () => request("/api/v1/devices"),
  listRules: () => request("/api/v1/rules"),
  listEvents: () => request("/api/v1/events?limit=200"),
  listOutbox: () => request("/api/v1/outbox"),
  retryOutbox: (id) => request(`/api/v1/outbox/${id}/retry`, { method: "POST" }),
  listEvaluations: ({ deviceId, ruleId, limit = 100 } = {}) => {
    const q = new URLSearchParams({ limit: String(limit) });
    if (deviceId != null) q.set("deviceId", String(deviceId));
    if (ruleId != null) q.set("ruleId", String(ruleId));
    return request(`/api/v1/rule-evaluations?${q.toString()}`);
  },
  listIncidents: () => request("/api/v1/incidents"),
  ingestEvent: (payload, requestId) =>
    request("/api/v1/events", {
      method: "POST",
      body: JSON.stringify(payload),
      requestId,
    }),
  createRule: (payload) =>
    request("/api/v1/rules", {
      method: "POST",
      body: JSON.stringify(payload),
    }),
  ackIncident: (id) => request(`/api/v1/incidents/${id}/ack`, { method: "POST" }),
  resolveIncident: (id) =>
    request(`/api/v1/incidents/${id}/resolve`, { method: "POST" }),
  toggleRule: (id, enabled) =>
    request(`/api/v1/rules/${id}/enabled`, {
      method: "PATCH",
      body: JSON.stringify({ enabled }),
    }),
};