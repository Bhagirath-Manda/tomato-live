# Tomato Live — Architecture

## System Overview

Tomato Live is designed as a modular Spring Boot 3.3 / Java 21 service handling **50,000+ orders/day** in a single city (~0.6 orders/sec average, ~5–10 orders/sec peak) with sub-second nearest-rider assignment, strict zero-double-assignment guarantees, high-frequency GPS ingestion, real-time SSE tracking, HMAC-verified payment webhooks, and grounded AI support.

```mermaid
flowchart TB
    subgraph Clients
        CUST["Customer (REST + SSE)"]
        REST["Restaurant (REST)"]
        RIDER["Rider App (5s GPS + Offers)"]
        PAY["Payment Provider"]
    end

    subgraph Edge["HTTP Edge & Security"]
        RL["RateLimitFilter<br/>(Redis Lua / In-Memory)"]
        JWT["JwtAuthenticationFilter<br/>(HS256 + SSE ?token=)"]
    end

    subgraph Core["Application Modules"]
        ORD["OrderController / OrderService<br/>(State Machine + Idempotency)"]
        DISP_API["RiderOfferController<br/>(Atomic Offer Accept/Reject)"]
        LOC_API["LocationController / LocationService<br/>(Throttled DB Sync + ETA)"]
        WH["PaymentWebhookController<br/>(Raw-Body HMAC + Replay Window)"]
        SUP["SupportController / SupportService<br/>(Read-Only Tools + Grounded AI)"]
        SSE["SseTrackingService<br/>(Real-Time Tracking + Keepalive)"]
    end

    subgraph Async["Async Dispatch Pipeline"]
        Q["DispatchQueue<br/>(Redis List / BlockingQueue)"]
        W["DispatchWorker Pool<br/>(4 Threads)"]
        SWEEP["OfferTimeoutSweeper<br/>(30s Expiry, 1s Tick)"]
    end

    subgraph Stores["Data & Realtime Stores"]
        DB[("PostgreSQL 16 (Flyway)<br/>or H2 (Standalone)")]
        GEO[("Redis GEO + Last-Seen ZSET<br/>or Spatial Grid")]
        PUB["Redis Pub/Sub<br/>(Multi-Instance SSE Relay)"]
    end

    CUST & REST & RIDER --> RL --> JWT
    PAY --> WH --> DB
    JWT --> ORD & DISP_API & LOC_API & SUP & SSE
    ORD --> DB
    ORD -->|"afterCommit()"| Q
    Q --> W
    W --> GEO
    W --> DB
    SWEEP --> DB
    SWEEP --> Q
    DISP_API --> DB
    DISP_API --> SSE
    LOC_API --> GEO
    LOC_API -->|"throttled (15s)"| DB
    LOC_API --> SSE
    SSE <--> PUB
    SUP --> DB
    SUP --> GEO
```

## Data Model

```mermaid
erDiagram
    USER_ACCOUNTS {
        varchar(36) id PK
        varchar(255) email UK
        varchar(255) password_hash
        varchar(32) role
        varchar(36) actor_id
        timestamp created_at
    }

    RESTAURANTS {
        varchar(36) id PK
        varchar(255) name
        double lat
        double lng
        timestamp created_at
    }

    RIDERS {
        varchar(36) id PK
        varchar(255) name
        int capacity "CHECK >= 1"
        int active_order_count "CHECK 0..capacity"
        varchar(32) status "ONLINE|OFFLINE"
        double last_lat
        double last_lng
        timestamp last_seen_at
    }

    ORDERS {
        varchar(36) id PK
        varchar(36) customer_id
        varchar(36) restaurant_id FK
        varchar(36) rider_id FK "nullable"
        varchar(128) idempotency_key "UNIQUE with customer_id"
        varchar(32) status "PLACED..DELIVERED|CANCELLED"
        varchar(32) payment_status "PENDING|SUCCEEDED|FAILED"
        varchar(128) payment_ref
        numeric(12,2) total
        double pickup_lat
        double pickup_lng
        double delivery_lat
        double delivery_lng
        varchar(64) delay_reason
        int dispatch_attempts
        timestamp ready_at
        timestamp assigned_at
        timestamp picked_up_at
        timestamp delivered_at
    }

    DISPATCH_OFFERS {
        varchar(36) id PK
        varchar(36) order_id FK
        varchar(36) rider_id FK "UNIQUE with order_id"
        varchar(32) status "PENDING|ACCEPTED|REJECTED|EXPIRED|CANCELLED"
        double distance_km
        timestamp created_at
        timestamp expires_at
        timestamp responded_at
    }

    PAYMENT_EVENTS {
        varchar(128) event_id PK
        varchar(36) order_id
        varchar(64) event_type
        numeric(12,2) amount
        varchar(64) payload_hash
        timestamp processed_at
    }

    RESTAURANTS ||--o{ ORDERS : receives
    RIDERS ||--o{ ORDERS : delivers
    ORDERS ||--o{ DISPATCH_OFFERS : generates
    RIDERS ||--o{ DISPATCH_OFFERS : receives
    ORDERS ||--o{ PAYMENT_EVENTS : paid_by
```

### Key Indexes & Constraints
- **`uq_orders_customer_idempotency (customer_id, idempotency_key)`** — guarantees zero duplicate orders even under concurrent identical retries.
- **`uq_offer_order_rider (order_id, rider_id)`** — prevents re-offering a timed-out or declined rider the same order.
- **`chk_rider_active_within_capacity (active_order_count <= capacity)`** — database-level backstop against over-capacity assignment.
- **Partial indexes** (`WHERE status = 'READY' AND rider_id IS NULL`, `WHERE status = 'PENDING'`) keep dispatch and timeout-sweeper queries O(active rows), not O(total historical orders).

## Concurrency & Correctness Design

### 1. Preventing Double Assignment & Over-Capacity
- **Consistent Lock Ordering:** `DispatchService.acceptOffer` always locks the `orders` row (`SELECT ... FOR UPDATE`) before the `dispatch_offers` row, avoiding cross-thread deadlocks.
- **Single-Transaction Atomic Updates (No `REQUIRES_NEW`):**
  1. `UPDATE riders SET active_order_count = active_order_count + 1 WHERE id = :riderId AND active_order_count < capacity`
  2. `UPDATE orders SET rider_id = :riderId, assigned_at = :now WHERE id = :orderId AND rider_id IS NULL AND status = 'READY'`
- If the rider is at capacity or another rider claimed the order, the transaction cleanly rejects with `409 Conflict` and rolls back any slot reservation.
- **Post-Commit Side Effects:** Dispatch enqueueing (on `READY`) and SSE publishing run strictly after the DB transaction commits so workers never read stale pre-commit state.

### 2. Late Offer Acceptance (After 30s Timeout)
- Both `OfferTimeoutSweeper` (runs every 1s) and `acceptOffer` verify `now >= expires_at`.
- Even if a rider accepts milliseconds after expiry before the sweeper ticks, `acceptOffer` persists `status = EXPIRED` in the same transaction, re-enqueues the order after commit for the next nearest rider, and returns `409 OFFER_EXPIRED`.

### 3. High-Frequency Location Ingestion & Offline Detection
- **Capacity math:** 500–1,000 active riders pinging every 5 seconds = **100–200 writes/sec** (well within single-node Redis capacity of 100k+ ops/sec).
- Hot-path pings write directly to **Redis GEO** (`GEOADD riders:geo`) + a **sorted set** (`ZADD riders:last_seen`), or to a lock-free ~5.5 km spatial grid index in standalone mode.
- Database snapshot updates are **throttled to 15 seconds per rider**, reducing SQL write amplification by >66%.
- A scheduled reaper removes riders silent for >60 seconds from the active GEO index and bulk-marks them `OFFLINE` in the DB.

### 4. Payment Webhook Security
- Reads raw request bytes **before** JSON parsing (`@RequestBody byte[]`) so HMAC matches byte-for-byte.
- Verifies `X-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, "<t>.<raw>")>` using constant-time `MessageDigest.isEqual`.
- Enforces a ±300s timestamp replay tolerance window.
- Deduplicates processed webhooks via the primary key `payment_events.event_id`.

### 5. Grounded AI Support
- `POST /api/support/ask` always executes strictly read-only DB tool calls (`get_order_status`, `get_delivery_tracking`, `classify_delay_reason`).
- When Gemini or OpenAI credentials are configured, the model output must pass a verbatim order-status grounding check against the tool results; otherwise (or when no API key is set) the service falls back to a deterministic tool-grounded response.

## Key Design Trade-Offs

| Decision | Trade-Off Made | Why / Evolution Path |
| --- | --- | --- |
| **SSE over WebSocket** | Unidirectional server → client streaming | Tracking is read-only for customers; SSE works seamlessly over HTTP/2, auto-reconnects, passes cleanly through Cloudflare/Render proxies, and supports `?token=` for `EventSource`. |
| **Dual-mode stores (Redis + In-Memory)** | Slightly more interface boilerplate | Allows zero-dependency CI tests and free-tier cloud deployment (`render.yaml`) while preserving full PostgreSQL + Redis GEO/PubSub scale in `docker-compose.yml`. |
| **Haversine × 1.25 ETA** | Approximate road distance | Avoids external Maps API latency/cost on every 5s ping. Next step: plug in OSRM/Mapbox matrix routing + historical traffic multipliers. |
| **Fixed-window rate limiter** | Small boundary burst possible (up to 2× across minute edge) | O(1) atomic Redis Lua / ConcurrentHashMap operation with minimal memory; upgradeable to sliding-window log or token bucket if strict burst smoothing is needed. |
| **Throttled rider DB snapshots** | `riders.last_lat/lng` can lag up to 15s in SQL | Live tracking and dispatch always read fresh coordinates from Redis GEO / spatial grid, keeping SQL fast without sacrificing real-time accuracy. |
| **Single deployable modular monolith** | Shared JVM lifecycle | Simplifies deployment, debugging, and transactional integrity while keeping clean package boundaries (`order`, `dispatch`, `location`, `realtime`, `payment`, `support`) ready to extract into services when throughput demands it. |

## What I Would Build Next
1. **Route-aware order batching:** pair 2 orders sharing pickup proximity and bearing to one rider with capacity ≥ 2.
2. **Surge-aware dispatch & pricing:** dynamically widen offer radius and adjust payout when ready-order backlog outpaces free riders.
3. **Outbox table + Kafka/Redis Streams:** guarantee at-least-once dispatch enqueueing even if the process crashes between DB commit and queue push.
4. **Horizontal WebSocket/SSE scaling test:** multi-replica load test with Redis Pub/Sub and Prometheus/Grafana dashboards.
