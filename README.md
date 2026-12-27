# Tomato Live — Order Dispatch & Live Tracking Backend

Production-grade **Java 21 + Spring Boot 3.3** backend built for high-concurrency food delivery dispatch (50,000+ orders/day in a city), geospatial rider tracking, real-time SSE tracking with dynamic ETA, HMAC-signed payment webhooks, grounded AI order support, and rate limiting.

## Architecture

```mermaid
flowchart LR
    C[Customer / Restaurant / Rider] --> RL[RateLimitFilter]
    RL --> JWT[JwtAuthenticationFilter]
    JWT --> API[REST Controllers]
    API --> DB[(PostgreSQL / H2)]
    API -->|"READY (afterCommit)"| Q[DispatchQueue<br/>Redis List / BlockingQueue]
    Q --> W[Async Dispatch Worker Pool]
    W --> GEO[LocationStore<br/>Redis GEO / Spatial Grid]
    W --> DB
    S[OfferTimeoutSweeper<br/>30s expiry] --> Q
    API -->|"5s GPS ping"| GEO
    API --> SSE[Realtime SSE Gateway<br/>Redis Pub/Sub / Local]
    SSE --> C
    P[Payment Provider] -->|"HMAC-SHA256"| WH["/api/payments/webhook"]
    WH --> DB
    AI["/api/support/ask"] --> TOOLS[Read-Only DB Tools]
    TOOLS --> LLM[Gemini / OpenAI +<br/>Deterministic Grounded Fallback]
```

### Dual-mode Infrastructure
- **Standalone / Tests (default)**: zero external dependencies (H2 in PostgreSQL mode + lock-free spatial grid + `LinkedBlockingQueue` + local SSE broadcaster).
- **Production (`SPRING_PROFILES_ACTIVE=prod` / Docker Compose)**: PostgreSQL 16 (Flyway migrations) + Redis 7 (`GEO` + `ZSET` offline index + dispatch queue + Pub/Sub SSE relay + atomic Lua rate limiter).

## Quick Start

### 1. Run Locally (Zero Dependencies)
```bash
ENABLE_EVAL_HOOKS=true PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test mvn spring-boot:run
```
- API: `http://localhost:8080`
- Swagger / OpenAPI UI: `http://localhost:8080/docs`
- OpenAPI JSON: `http://localhost:8080/v3/api-docs`

### 2. Run Full Stack with Docker Compose (PostgreSQL + Redis)
```bash
cp .env.example .env
docker compose up --build
```

### 3. Run Unit & Concurrency Integration Tests
```bash
mvn test
```

### 4. Run the Load Simulator (G2: 100 Moving Riders, 200 Concurrent Orders)
```bash
python3 scripts/simulate.py --base-url http://localhost:8080 --riders 100 --orders 200
```

## API Contract

All JSON fields use `snake_case`. Errors share one consistent format:
```json
{
  "error": {
    "code": "INVALID_STATE_TRANSITION",
    "message": "Cannot transition order from PLACED to READY",
    "status": 409,
    "timestamp": "2026-12-27T14:35:00Z",
    "path": "/api/orders/...",
    "details": null
  }
}
```

### Core Endpoints
| Method | Path | Auth | Description |
| --- | --- | --- | --- |
| `POST` | `/api/auth/register` | Public | Register `CUSTOMER`, `RESTAURANT`, `RIDER`, or `ADMIN` |
| `POST` | `/api/auth/login` | Public | Obtain JWT bearer token |
| `POST` | `/api/orders` | Customer/Admin | Idempotent order creation (requires `Idempotency-Key` header) |
| `GET` | `/api/orders/{id}` | Owner/Assigned/Admin | Fetch order JSON (`id`, `status`, `total`, `rider_location`, `eta_seconds`) |
| `POST` | `/api/orders/{id}/status` | Role-scoped | Order state machine transition (`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED`, `CANCELLED`) |
| `GET` | `/api/orders/{id}/track` | Owner/Assigned/Admin | Live **SSE** stream (`snapshot`, `status_update`, `rider_assigned`, `location_update`, `payment_update`). Also accepts `?token=<jwt>` for browser `EventSource` |
| `POST` | `/api/riders/{id}/location` | Rider/Admin | High-frequency GPS ping (writes to GEO store; updates live ETA over SSE) |
| `GET` | `/api/riders/{id}/offers` | Rider/Admin | Returns `{"offers": [{"offer_id", "order_id", ...}]}` |
| `POST` | `/api/riders/{id}/offers/{offerId}/accept` | Rider/Admin | Race-safe atomic offer acceptance |
| `POST` | `/api/riders/{id}/offers/{offerId}/reject` | Rider/Admin | Reject offer and immediately re-dispatch |
| `POST` | `/api/support/ask` | Authenticated | Grounded AI support answering status & delay reasons via tool calls |
| `GET` | `/api/ops/metrics` | Admin | Dispatch queue depth, online riders, offers, SSE subscribers, rate-limit stats |
| `GET` | `/api/ops/delays` | Admin | Classified delay reasons across all active orders |

### Evaluation Test Hooks
- **`POST /api/eval/actors`** (enabled when `ENABLE_EVAL_HOOKS=true`):
  Provisions `riders`, `restaurants`, and `customers` near `{"lat", "lng"}` with JWTs and seeds riders `ONLINE`.
- **`GET /api/riders/{id}/offers`**: returns `{"offers": [{"offer_id", "order_id", ...}]}`.
- **`POST /api/payments/webhook`**: verifies `X-Signature: t=<unix_seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>` over raw request bytes with constant-time comparison, replay window check (`300s`), and idempotent deduplication via `payment_events`. Default secret in env/compose: `whsec_aiopen_r2_test`.

## Order State Machine (M2)
- `PLACED → ACCEPTED` (**only when `payment_status == SUCCEEDED`**) | `CANCELLED`
- `ACCEPTED → READY` | `CANCELLED`
- `READY → PICKED_UP` (requires assigned rider) | `CANCELLED`
- `PICKED_UP → DELIVERED` (cannot cancel after pickup)
- `DELIVERED`, `CANCELLED` → terminal

## Environment Variables
| Variable | Default | Purpose |
| --- | --- | --- |
| `ENABLE_EVAL_HOOKS` | `false` (`true` in prod compose) | Enables `POST /api/eval/actors` |
| `PAYMENT_WEBHOOK_SECRET` | `whsec_aiopen_r2_test` | HMAC-SHA256 webhook verification secret |
| `PAYMENT_WEBHOOK_TOLERANCE_SECONDS` | `300` | Replay protection window |
| `JWT_SECRET` | dev secret (32+ bytes) | HS256 JWT signing key |
| `REDIS_ENABLED` | `false` (`true` in prod compose) | Switch GEO, queue, SSE relay, rate limiter to Redis |
| `RIDER_OFFLINE_SECONDS` | `60` | Silence threshold before rider is marked `OFFLINE` |
| `DISPATCH_OFFER_TIMEOUT_SECONDS` | `30` | Offer TTL before moving to next rider |
| `RATE_LIMIT_ENABLED` | `true` | Enables sliding-window rate limiter (`429` + `X-RateLimit-*` headers) |
| `GEMINI_API_KEY` / `OPENAI_API_KEY` | empty | Optional LLM keys for `/api/support/ask` (falls back to deterministic tool-calling) |

## Architecture Walkthrough Notes
1. **How is double assignment prevented?**
   - Consistent lock ordering (`orders` row locked with `SELECT ... FOR UPDATE` before `dispatch_offers`).
   - Atomic single-winner conditional SQL: `UPDATE orders SET rider_id = :r WHERE id = :o AND rider_id IS NULL AND status = 'READY'`.
   - Atomic capacity guard: `UPDATE riders SET active_order_count = active_order_count + 1 WHERE id = :r AND active_order_count < capacity`.
   - DB check constraint `active_order_count <= capacity` as defense in depth.
   - Tested under parallel contention in [`DispatchConcurrencyIntegrationTest`](src/test/java/com/tomato/live/DispatchConcurrencyIntegrationTest.java).
2. **What happens when a rider accepts after the 30-second timeout?**
   - Both the background `OfferTimeoutSweeper` AND the accept handler check `now >= expires_at`. Even if the sweeper hasn't ticked yet, acceptance flips the offer to `EXPIRED` and commits it in a single transaction, then re-enqueues the order after commit for the next nearest rider and returns `409 Conflict` (`OFFER_EXPIRED`).
3. **How do location writes scale?**
   - 500–1,000 riders pinging every 5 seconds is ~100–200 writes/sec.
   - Hot-path pings write directly to **Redis GEO** (`GEOADD` + `ZADD riders:last_seen` — or a lock-free in-memory spatial grid in standalone mode).
   - PostgreSQL snapshot writes are throttled to once every 15 seconds per rider.
   - Nearest-rider queries use radius-bounded `GEOSEARCH` (expanding `5 km → 10 km → 25 km` only when needed).
   - A scheduled reaper removes riders silent for >60 seconds from the active index and marks them `OFFLINE`.
4. **How is AI support grounded?**
   - `POST /api/support/ask` always executes read-only DB tool calls (`get_order_status`, `get_delivery_tracking`, `classify_delay_reason`).
   - When an LLM key is configured, output must pass a verbatim status grounding check against the tool results; otherwise (or when no key is set) a deterministic tool-grounded response is returned with `grounded: true` and full `tool_calls` trace.

## Documentation
- **Architecture, ER Diagram & Trade-Offs:** [ARCHITECTURE.md](ARCHITECTURE.md)
- **Live OpenAPI / Swagger UI:** `/docs` (JSON spec at `/v3/api-docs`)

## Feature Status
| ID | Requirement | Status |
| --- | --- | --- |
| M1 | Auth & roles (`CUSTOMER`, `RESTAURANT`, `RIDER`, `ADMIN`), JWT, validation, consistent errors | ✅ Done |
| M2 | Order state machine (`PLACED → ACCEPTED → READY → PICKED_UP → DELIVERED` + cancel rules) & idempotent creation | ✅ Done |
| M3 | High-frequency rider locations (Redis GEO / spatial grid) + 60s offline detection | ✅ Done |
| M4 | Async queue dispatch, 30s offer timeout, next-rider retry, zero double assignment & capacity safety | ✅ Done |
| M5 | Live SSE tracking (`GET /api/orders/{id}/track`) with dynamic ETA updates | ✅ Done |
| M6 | Raw-body HMAC-SHA256 payment webhook, replay window, idempotency, payment-gated accept | ✅ Done |
| M7 | Grounded AI support (`POST /api/support/ask`) with tool calls + ops delay classification | ✅ Done |
| G1 | Concurrency race integration tests (`DispatchConcurrencyIntegrationTest`) | ✅ Done |
| G2 | Load simulator (`scripts/simulate.py`: 100 moving riders, 200 concurrent orders) | ✅ Done |
| Bonus | Per-user / per-IP rate limiting (`X-RateLimit-*`, `Retry-After`, `429`) | ✅ Done |
| Bonus | Batching 2 orders on one route / Surge-aware assignment | ⏳ Planned next |

## Test Logins / Quick Actor Provisioning
For automated testing and quick demos (enabled via `ENABLE_EVAL_HOOKS=true`), provision ready-to-use JWTs with a single call:
```bash
curl -X POST http://localhost:8080/api/eval/actors \
  -H "Content-Type: application/json" \
  -d '{"riders":2,"restaurants":1,"customers":1,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}'
```
For standard user accounts, register via `POST /api/auth/register` (with `"role": "CUSTOMER" | "RESTAURANT" | "RIDER" | "ADMIN"`) and log in via `POST /api/auth/login`. No hardcoded admin passwords or secrets are committed to the repo.

## Bonus Features Included
- **Rate Limiting**: per-user / per-IP fixed-window rate limiter (`RateLimitFilter`) backed by atomic Redis Lua script in prod (in-memory locally), returning `X-RateLimit-Limit`, `X-RateLimit-Remaining`, `X-RateLimit-Reset`, `Retry-After`, and standard `429` JSON errors.

## AI Usage Log
- Used AI pair-programming assistance (Antigravity / Google DeepMind) to scaffold Spring Boot boilerplate, DTOs, JPA entities, JUnit integration tests, documentation, and simulation/verification scripts.
- All concurrency invariants (lock ordering, atomic conditional SQL updates, post-commit dispatch enqueueing), webhook raw-body HMAC verification, and runtime fixes (e.g., removing the `REQUIRES_NEW` self-deadlock caught by `DispatchConcurrencyIntegrationTest` and switching to G1GC in `Dockerfile`) were reviewed, tested, and verified live with `mvn test`, `scripts/verify.py`, and `scripts/simulate.py`.
