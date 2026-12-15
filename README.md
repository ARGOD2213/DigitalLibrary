# Digital Library

A full-stack digital publishing and library platform — readers browse and buy books,
vendors publish and sell their own catalog, and admins moderate the whole thing.
Started as a learning project; grew into a real multi-role platform.

## What it does

- **Readers**: browse/search the catalog, subscribe to plans, buy books, leave reviews,
  favorite titles, track reading history, get recommendations.
- **Vendors**: apply for a vendor account, publish books (single files or ZIP bundles via S3),
  track commissions on sales.
- **Admins**: approve vendor applications, review audit logs, moderate the catalog.
- **Platform**: JWT auth with refresh-token rotation, role-based access (reader/vendor/admin),
  Redis-backed caching and distributed rate limiting, AOP-based audit logging, payment webhooks
  (mock/Stripe/Razorpay), AWS S3/SES/SNS integration (mockable for local dev).

## Tech stack

| | |
|---|---|
| Backend | Java 17, Spring Boot 3.5, Spring Security, Spring Data JPA, Flyway, Spring AOP, Spring AI (Gemini, admin-only) |
| Frontend | React 18, MUI |
| Data | PostgreSQL 16, Redis 7 |
| Infra | Docker / docker compose, nginx, GitHub Actions |
| Cloud | AWS S3 (pre-signed URLs), SES, SNS — mocked locally |
| Tests | JUnit 5, MockMvc, Testcontainers (real PostgreSQL + Redis), AssertJ, JaCoCo |

## Architecture

```mermaid
flowchart LR
    B[Browser - React SPA] -->|/api/*| N[nginx]
    N -->|X-Forwarded-For| RL
    subgraph API[Spring Boot backend]
        RL[RateLimitFilter] --> JWT[JwtAuthenticationFilter]
        JWT --> SEC[URL rules + @PreAuthorize]
        SEC --> C[Controllers]
        C -. "@Audited (AOP)" .-> AUD[AuditAspect]
        C --> S[Services - @Transactional]
    end
    RL <-->|INCR window counters| R[(Redis)]
    S <-->|"@Cacheable catalog / plans"| R
    S --> PG[(PostgreSQL - Flyway)]
    AUD --> PG
    S --> AWS[S3 / SES / SNS]
    GW[Payment gateway] -->|signed webhook| C
```

Request path for an authenticated call:

1. **RateLimitFilter** keys the caller by IP (X-Forwarded-For only trusted from private proxies) and checks a per-minute window in Redis; falls back to an in-memory bucket if Redis is down. Over budget: `429` + `Retry-After`.
2. **JwtAuthenticationFilter** validates the HS256 access token and loads the user from PostgreSQL, so role changes and disabled accounts apply immediately. Bad/expired token: request continues anonymous and ends in `401`.
3. **Authorization**: URL rules (`/api/admin/**` admin only, book writes vendor/admin) and `@PreAuthorize`, then object-level checks in services (a vendor may only change their own books; paid content needs a purchase or subscription). Authenticated but not allowed: `403`.
4. **Service** runs in a transaction; reads of the public catalog come from Redis when cached.
5. **AuditAspect** records `@Audited` controller calls (success or failure, user, IP, entity id) after the business transaction has finished.

### Refresh-token rotation

```mermaid
sequenceDiagram
    participant C as Client
    participant A as /api/auth
    participant DB as refresh_tokens
    C->>A: login
    A->>DB: insert sha256(R1), family F
    A-->>C: access token + R1
    C->>A: refresh(R1)
    A->>DB: SELECT ... FOR UPDATE R1
    A->>DB: R1 revoked (ROTATED), insert R2 in F
    A-->>C: access token + R2
    Note over C,A: attacker replays stolen R1
    C->>A: refresh(R1)
    A->>DB: R1 already ROTATED: revoke every token in F (REUSE_DETECTED)
    A-->>C: 401 - R2 is dead too, user must log in again
```

### Payment webhook

```mermaid
sequenceDiagram
    participant G as Gateway
    participant P as PaymentService
    participant DB as PostgreSQL
    G->>P: POST /api/payments/webhook/{gateway} + X-Webhook-Signature
    P->>P: verify HMAC-SHA256 (constant time), optional t= timestamp tolerance
    P->>DB: SELECT payment FOR UPDATE
    alt already SUCCESS
        P-->>G: 200, no side effects
    else FAILED event
        P->>DB: payment + order FAILED
    else SUCCESS event
        P->>DB: payment SUCCESS, order PAID, atomic sales increments
        P-->>G: 200
    end
```

## Security model

| Concern | Implementation |
|---|---|
| Authentication | Short-lived (15 min default) HS256 access JWT; opaque 256-bit refresh token, stored only as SHA-256 |
| Refresh rotation | New refresh token on every use; replay of a rotated token revokes the whole family; row lock prevents two concurrent refreshes both succeeding |
| Logout | `/api/auth/logout` revokes the session's family; `/api/auth/logout-all` revokes every session. Access tokens expire on their own (stateless) |
| 401 vs 403 | 401 = no/invalid/expired credentials (entry point); 403 = authenticated but not permitted (access-denied handler, `ForbiddenException`) |
| Roles | `ROLE_USER`, `ROLE_VENDOR`, `ROLE_ADMIN`, read from the DB on each request |
| Object ownership | Vendors can update/publish/unpublish only their own books; only admins delete |
| Paid content | Pre-signed URL (60 min) only for free books, admins, owners, buyers with a PAID order, active subscribers |
| Brute force | Stricter rate limit on login/register/OTP; OTP locks after 3 wrong attempts (counter survives the 401) |
| Webhooks | HMAC-SHA256 per gateway, fail closed if no secret, constant-time compare, optional timestamp tolerance |
| Audit | `@Audited` on auth, book, payment and vendor-approval actions, including failures |

## Design decisions and trade-offs

- **Stateless access tokens + stateful refresh tokens.** No DB lookup to validate a JWT signature, but the user row is loaded per request anyway (roles/status), and access tokens cannot be revoked before expiry; the short lifetime bounds that window.
- **Reuse detection is strict.** Two tabs refreshing with the same token at the same moment: one wins, the other is treated as a replay and the family is revoked. Safer than a grace period, at the cost of an occasional forced re-login.
- **Pessimistic locks where money or sessions are involved.** `FOR UPDATE` on payment and refresh-token rows serialises duplicates without needing retries; contention is per row, so it does not limit throughput across users.
- **Atomic counters.** `UPDATE ... SET total_sales = total_sales + 1` instead of read-modify-write, so concurrent purchases/views do not lose updates.
- **Fixed-window rate limit in Redis.** One Lua `INCR` + `PEXPIRE` per request, shared by all instances. Allows up to 2x the limit across a window boundary; a sliding window would be more precise but costs more Redis work.
- **Redis is optional at runtime.** Cache errors are logged and bypassed; the limiter falls back to per-instance buckets; health reports `redis: DOWN` but stays 200. PostgreSQL is the only hard dependency.
- **Cache eviction is coarse.** Any book write evicts all catalog pages (`allEntries`). Simple and always correct; fine while writes are rare compared with reads. TTL (5 min) bounds staleness of counters such as views.
- **Audit at the controller boundary.** The aspect runs after the service transaction, so an audit failure can never roll back a business change, and failed calls are still recorded.

## Failure modes

| Failure | Behaviour |
|---|---|
| Redis down | Catalog served from PostgreSQL; rate limiting continues per instance; health = degraded (200) |
| PostgreSQL down | Health 503; requests fail with 500 |
| Gateway retries a webhook | Second delivery returns 200 with no side effects |
| Concurrent duplicate webhooks | Row lock serialises them; exactly one credits the order |
| Stolen refresh token replayed | Family revoked, 401, warning logged |
| Expired/forged/disabled-user JWT | 401 |
| Vendor edits another vendor's book | 403, audited as FAILURE |

## API overview

| Area | Endpoints |
|---|---|
| Auth | `POST /api/auth/register`, `/login`, `/refresh`, `/logout`, `/logout-all` |
| Catalog | `GET /api/books`, `/api/books/{id}`, `/api/books/search`; vendor/admin `POST/PUT /api/books`, `PATCH /{id}/publish|unpublish`, uploads; admin `DELETE` |
| Content | `GET /api/books/{id}/access-url` (entitled readers) |
| Engagement | reviews, favorites, reading progress, recommendations under `/api/books/{id}/...` and `/api/users/me/...` |
| Payments | `POST /api/payments/checkout`, `POST /api/payments/webhook/{gateway}`, `GET /api/payments/me` |
| Subscriptions | `GET /api/subscriptions/plans`, admin `POST /plans`, `POST /subscribe/{planId}`, `GET /me` |
| Vendors | `POST /api/vendors/apply`, admin `GET /pending`, `PUT /{id}/approve|reject`, vendor `GET /me/books`, `/me/commissions` |
| Admin | `GET /api/admin/audit-logs`, `POST /api/admin/ai/ask` |
| Ops | `GET /api/health` |

## Project structure

```text
backend/
  src/main/java/com/digitallibrary/
    audit/         @Audited annotation + AOP aspect
    config/        security, CORS, cache (TTLs, fail-open error handler), AWS
    controller/    REST endpoints
    dto/ entity/ repository/ enums/
    exception/     ApiResponse error mapping (401/403/404/409/...)
    ratelimit/     Redis + in-memory fallback rate limiter, servlet filter
    security/      JWT service and filter, user details
    service/impl/  business logic
    web/           client IP resolution
  src/main/resources/db/migration/   Flyway migrations
  src/test/java/com/digitallibrary/  integration tests (Testcontainers) + unit tests
frontend/          React app (nginx in production)
tools/traffic-bot/ local-only traffic generator (node --test)
```

## Run locally

Postgres and Redis run in Docker; the backend and frontend run natively for hot reload.
From the repo root:

```powershell
docker compose up -d postgres redis
```

Backend (from `backend/`):

```powershell
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

Backend URL: `http://localhost:8000` — check `http://localhost:8000/api/health`.

Frontend (from `frontend/`):

```powershell
npm install
npm start
```

Frontend URL: `http://localhost:3000`.

On first run, `DataInitializer` auto-seeds demo accounts and sample books into an empty
database — safe to run repeatedly, it skips anything that already exists:

| Role | Email | Password |
|---|---|---|
| Admin | admin@library.com | admin123 |
| Reader | user@library.com | user123 |
| Vendor | vendor@library.com | vendor123 |

(Local-only seed data — not real credentials for any live environment. Set `SEED_DEMO_DATA=false` anywhere real users exist.)

## Testing

```bash
cd backend
mvn -B verify          # needs Docker: starts PostgreSQL 16 and Redis 7 containers
```

- Integration tests extend `BaseIntegrationTest`: one PostgreSQL and one Redis container per JVM, schema built by Flyway and validated by Hibernate, every test starts from truncated tables and an empty Redis.
- What is covered: refresh rotation, replay and the concurrent-refresh race; logout/logout-all; expired/forged/disabled JWTs; 401 vs 403 per role; vendor ownership; webhook signature, timestamp, duplicates and concurrent duplicates; checkout and commissions; content entitlement; cache hit/eviction/TTL; rate limiting on real Redis and with Redis down; the whole app started against an unreachable Redis; OTP lockout; vendor onboarding; audit rows.
- Coverage report: `backend/target/site/jacoco/index.html`.
- Traffic-bot tool: `cd tools/traffic-bot && npm ci && npm test`.

## Configuration

| Variable | Default | Purpose |
|---|---|---|
| `APP_JWT_SECRET` | dev value | HS256 key (32+ bytes) |
| `APP_JWT_EXPIRATION_MS` | `900000` | access-token lifetime |
| `APP_JWT_REFRESH_EXPIRATION_DAYS` | `7` | refresh-token lifetime |
| `SPRING_CACHE_TYPE` | `simple` | set `redis` to share the cache |
| `REDIS_HOST` / `REDIS_PORT` | `localhost:6379` | cache + rate limiter |
| `RATE_LIMIT_RPM` / `RATE_LIMIT_AUTH_RPM` | `60` / `10` | per-IP budgets |
| `STRIPE_WEBHOOK_SECRET`, `RAZORPAY_WEBHOOK_SECRET`, `MOCK_WEBHOOK_SECRET` | empty / dev | webhook HMAC secrets (empty = reject) |
| `PAYMENT_MOCK_ENABLED` | `true` | instant MOCK checkout and self-activated paid plans (demo only) |
| `SEED_DEMO_DATA` | `true` | demo accounts with public passwords - disable for real users |
| `AWS_MOCK_ENABLED` | `true` | log instead of calling S3/SES/SNS |

## Delivery workflow

`main` is protected: changes land through pull requests. `.github/workflows/ci-cd.yml`:

- on every push/PR: backend `mvn -B verify` (Testcontainers, no secrets), frontend build, traffic-bot tests, dependency audit on pushes;
- image build/push to GHCR and the EC2 deploy (self-hosted runner) run only when started manually: *Actions -> Run workflow -> deploy = true* on `main`.

More depth on the hard questions: [docs/INTERVIEW-NOTES.md](docs/INTERVIEW-NOTES.md).
