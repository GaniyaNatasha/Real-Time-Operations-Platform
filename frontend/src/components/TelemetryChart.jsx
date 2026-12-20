import {
  Area,
  AreaChart,
  CartesianGrid,
  ReferenceLine,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from "recharts";

export default function TelemetryChart({ events, threshold = 80 }) {
  const series = [...events]
    .sort((a, b) => (a.id ?? 0) - (b.id ?? 0))
    .slice(-12)
    .map((ev) => ({
      label: ev.eventId || `#${ev.id}`,
      temp: typeof ev.temperatureC === "number" ? ev.temperatureC : null,
      status: ev.processingStatus || "-",
    }))
    .filter((d) => d.temp !== null);

  return (
    <div className="card">
      <div className="row" style={{ justifyContent: "space-between", marginBottom: 10 }}>
        <strong>Device Telemetry (°C vs Threshold)</strong>
        <span className="badge mono">Threshold: {threshold}°C</span>
      </div>
      <div style={{ width: "100%", height: 220 }}>
        <ResponsiveContainer>
          <AreaChart data={series} margin={{ top: 8, right: 12, left: -12, bottom: 0 }}>
            <defs>
              <linearGradient id="tempFill" x1="0" y1="0" x2="0" y2="1">
                <stop offset="5%" stopColor="#38bdf8" stopOpacity={0.38} />
                <stop offset="95%" stopColor="#38bdf8" stopOpacity={0.02} />
              </linearGradient>
            </defs>
            <CartesianGrid stroke="rgba(148,163,184,0.12)" strokeDasharray="3 3" />
            <XAxis dataKey="label" tick={{ fill: "#8fa1b8", fontSize: 11 }} />
            <YAxis domain={[0, "dataMax + 15"]} tick={{ fill: "#8fa1b8", fontSize: 11 }} />
            <Tooltip
              contentStyle={{
                background: "#0f1623",
                border: "1px solid rgba(148,163,184,0.25)",
                borderRadius: 8,
                fontSize: 12,
              }}
            />
            <ReferenceLine y={threshold} stroke="#f59e0b" strokeDasharray="4 4" />
            <Area
              type="monotone"
              dataKey="temp"
              stroke="#38bdf8"
              strokeWidth={2}
              fill="url(#tempFill)"
              isAnimationActive={false}
            />
          </AreaChart>
        </ResponsiveContainer>
      </div>
    </div>
  );
}