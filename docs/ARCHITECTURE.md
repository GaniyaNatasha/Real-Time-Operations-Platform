# Architecture Notes

Flowchart source: [architecture.mmd](architecture.mmd)

## Event Flow
1. POST /api/v1/events -> Ingestion gate (max 8 concurrent, 429 + Retry-After).
2. Store (short tx): 400 on invalid/unknown device, 200 deduplicated=true on replay, 201 PENDING + lastSeenAt update.
3. Evaluate (separate tx): PROCESSED or FAILED (isolated from device liveness).
4. Rule match updates/opens incident (deviceCode:ruleId) and inserts outbox_tasks in the same tx.
5. SSE hint pushed after commit; UI re-fetches via REST.
6. Outbox worker delivers webhook with exponential backoff (5s -> 5m cap, 8 tries) and Idempotency-Key.
7. Stale-device sweep (30s) and reprocessor (30s) recover from DB state.
