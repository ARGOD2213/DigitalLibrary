# Digital Library

A full-stack digital publishing platform. **Readers** browse, buy or subscribe, review and track
their reading. **Vendors** apply, publish their own books (single file or ZIP bundle) and see
their commission on every sale. **Admins** approve vendors, moderate the catalog, read the audit
trail and can send questions to Gemini from an admin-only endpoint.

This README is a **knowledge-transfer document**. Read it once from top to bottom and you should be
able to take any endpoint, find its controller, service and table, and explain what happens when two
requests race, when Redis is down, or when a token is stolen.
Short interview Q&A: [docs/INTERVIEW-NOTES.md](docs/INTERVIEW-NOTES.md).
Common interview questions answered from this code, with exact class and test names: [docs/INTERVIEW-QA.md](docs/INTERVIEW-QA.md).

**Contents**
1. [What it does and the tech stack](#1-tech-stack)
2. [Architecture](#2-architecture)
3. [Project structure](#3-project-structure)
4. [Database](#4-database)
5. [API walkthrough (every endpoint)](#5-api-walkthrough)
6. [Cross-cutting concerns](#6-cross-cutting-concerns)
7. [How to run and how to test](#7-how-to-run-and-how-to-test)
8. [Not implemented / known limits](#8-not-implemented--known-limits)

---

## 1. Tech stack

| Layer | Technology | Used for |
|---|---|---|
| Language / framework | Java 17, Spring Boot 3.5 | REST API |
| Security | Spring Security, JJWT (HS256), BCrypt | login, JWT access tokens, roles |
| Data | Spring Data JPA (Hibernate), PostgreSQL 16, Flyway | tables, migrations, locking |
| Cache / limits | Redis 7, Spring Cache, Bucket4j | catalog cache, shared rate limit, in-memory fallback |
| Cross-cutting | Spring AOP | `@Audited` audit trail |
| AI | Spring AI + Google Gemini (admin only) | `POST /api/admin/ai/ask` |
| Cloud | AWS S3 (pre-signed URLs), SES (email), SNS (SMS), all mockable | files and notifications |
| Frontend | React 18, React Router 7, axios 1.22, MUI, nginx | single-page app (see 6.7) |
| Tests | JUnit 5, MockMvc, Testcontainers (real PostgreSQL + Redis), AssertJ, JaCoCo; Jest (from react-scripts) | 132 backend tests, 7 frontend tests |
| Delivery | Docker, docker compose, GitHub Actions | build, test, images |

---

## 2. Architecture

```mermaid
flowchart LR
    B[Browser - React SPA] -->|/api/*| N[nginx]
    GW[Payment gateway] -->|signed webhook| N
    N -->|X-Forwarded-For| RL

    subgraph API[Spring Boot backend - port 8000]
        RL[RateLimitFilter] --> JWT[JwtAuthenticationFilter]
        JWT --> SEC[SecurityConfig URL rules<br/>+ @PreAuthorize]
        SEC --> C[Controllers]
        C -. "@Audited (AOP)" .-> AUD[AuditAspect]
        C --> S[Services - @Transactional]
        S --> REPO[Repositories - Spring Data JPA]
        EH[GlobalExceptionHandler] -.maps exceptions to HTTP codes.- C
    end

    RL <-->|INCR per-minute counter| R[(Redis)]
    JWT <-->|"MGET deny-list (logout)"| R
    S <-->|"@Cacheable catalog / plans"| R
    S -. "EmailRequestedEvent" .-> EL[EmailAfterCommitListener<br/>AFTER_COMMIT]
    EL --> AWS
    REPO --> PG[(PostgreSQL<br/>Flyway V1-V6)]
    AUD --> PG
    S --> AWS[S3 / SES / SNS<br/>mock by default]
    S --> AI[Gemini via Spring AI]
```

**What each box does**

- **nginx** serves the React build and forwards `/api/*` to the backend, adding the caller's IP to
  `X-Forwarded-For`.
- **RateLimitFilter** (`ratelimit/`) is the first filter. It finds the client IP with
  `ClientIpResolver`, then asks `RedisFallbackRateLimiter` whether this IP has budget left this
  minute (60/min normally, 10/min for login, register and OTP). Over budget gives `429` with
  `Retry-After`. If Redis is down it falls back to an in-memory bucket per instance.
- **JwtAuthenticationFilter** (`security/`) reads `Authorization: Bearer <token>`, checks the
  signature and expiry with `JwtService`, and loads the user from the database on every request, so a
  role change or a disabled account takes effect at once. It also asks `AccessTokenDenylist` (Redis)
  whether the token was logged out. A bad or logged-out token is not an error here: the request
  continues as anonymous and protected endpoints answer `401`.
- **SecurityConfig URL rules and `@PreAuthorize`** decide role access (`401` if anonymous, `403` if
  the role is wrong). Object-level rules ("only your own book", "only your own review") live in the
  services and throw `ForbiddenException` (`403`).
- **Controllers** (`controller/`) only translate HTTP into a service call and wrap the result in the
  `ApiResponse` envelope.
- **Services** (`service/impl/`) hold the business rules, the transaction boundaries
  (`@Transactional`), the cache annotations and the locking decisions.
- **Repositories** (`repository/`) are Spring Data interfaces. The special ones are the row locks
  (`findByTransactionIdForUpdate`, `findByTokenForUpdate`, `findValidOtpsForUpdate`, `AppUserRepository.findByIdForUpdate`) and the atomic counters
  (`incrementViewCount`, `incrementTotalSales`).
- **EmailAfterCommitListener** (`notification/`) sends the emails services asked for with
  `EmailRequestedEvent`, but only after their transaction has committed (see 6.8).
- **AuditAspect** (`audit/`) writes an `audit_logs` row after every `@Audited` controller method, for
  success and for failure.
- **GlobalExceptionHandler** (`exception/`) turns exceptions into one JSON error shape with the right
  status code.
- **PostgreSQL** is the only hard dependency. **Redis** is optional at runtime (cache, shared rate
  limit, access-token deny-list; all keep working without it). **AWS** calls are only logged while `AWS_MOCK_ENABLED=true` (the default).

---

## 3. Project structure

```text
backend/src/main/java/com/digitallibrary/
  DigitalLibraryApplication.java   entry point; @EnableCaching and @EnableScheduling
  audit/
    Audited.java                   annotation: @Audited(action = "BOOK_CREATE", entity = "Book")
    AuditAspect.java               AOP advice that saves an audit_logs row (SUCCESS / FAILURE)
  bootstrap/
    DataInitializer.java           seeds demo users and books on startup (SEED_DEMO_DATA)
  config/
    SecurityConfig.java            filter chain, URL rules, CORS, 401/403 JSON handlers, BCrypt
    CacheConfig.java               Redis TTL per cache + fail-open cache error handler
    AwsConfig.java                 S3 client and presigner beans
    WebMvcConfig.java              registers PageSizeLimitInterceptor for /api/**
  controller/                      one class per area, HTTP only (see section 5)
  dto/                             request/response classes; ApiResponse is the common JSON envelope
  entity/                          JPA entities, one per table
  enums/                           UserRole, SubscriptionPlan, ContentType, AccessType
  exception/                       custom exceptions + GlobalExceptionHandler
  notification/
    EmailRequestedEvent.java       "send this email" event that services publish inside a transaction
    EmailAfterCommitListener.java  @TransactionalEventListener(AFTER_COMMIT): sends the email only after commit
  ratelimit/
    RateLimitFilter.java           servlet filter: picks the budget, writes 429
    RateLimiter.java               small interface (tryAcquire) so the filter can be unit tested
    RedisFallbackRateLimiter.java  Redis fixed window (Lua INCR) + Bucket4j fallback
  repository/                      Spring Data JPA interfaces
  scheduler/
    SubscriptionExpiryScheduler.java  nightly job: ACTIVE subscriptions past end date -> EXPIRED
  security/
    JwtService.java                create / parse / validate HS256 tokens
    JwtAuthenticationFilter.java   Bearer token -> SecurityContext (user loaded from DB)
    AccessTokenDenylist.java       Redis deny-list: logged-out jti + logout-all cutoff per user, fail-open by default
    CustomUserDetailsService.java  loads a user by email for Spring Security
  service/                         interfaces (what the app can do)
  service/impl/                    implementations (how): AuthServiceImpl, BookServiceImpl,
                                   PaymentServiceImpl, RefreshTokenServiceImpl, OtpServiceImpl, ...
  storage/
    FileStorageService.java        "store an uploaded file" abstraction
    S3FileStorageService.java      @Primary: stores uploads in S3 (or mock)
    LocalFileStorageService.java   local folder, served by FileController
  web/
    ClientIpResolver.java          trusted client IP for rate limiting and audit
    PageSizeLimitInterceptor.java  rejects list requests with size > app.pagination.max-page-size (400)
backend/src/main/resources/
  application.properties           all settings, overridable with environment variables
  db/migration/V1..V6              Flyway SQL migrations (the schema lives here, not in Hibernate)
backend/src/test/java/com/digitallibrary/
  BaseIntegrationTest.java         starts PostgreSQL + Redis containers, cleans tables per test
  ai/ auth/ catalog/ concurrency/ engagement/ otp/ ratelimit/ resilience/ security/ subscription/ vendor/ web/
frontend/                          React app (served by nginx in Docker)
  src/api/axios.js                 shared axios instance: adds the JWT, refreshes once on 401
  src/context/AuthContext.jsx      login / logout / register, keeps the user in localStorage
  src/components/common/ProtectedRoute.jsx   sends logged-out users to /login, wrong role to /unauthorized
  src/__tests__/                   Jest tests for the interceptor and ProtectedRoute
tools/traffic-bot/                 local traffic generator (node --test)
docker-compose.yml                 postgres, redis, backend, frontend
.github/workflows/ci-cd.yml        CI: mvn verify, frontend tests + build, tool tests; manual deploy
```

**Layering rule:** `Controller -> Service -> Repository -> table`. Two controllers use a repository
directly: `AuditLogController` (read-only paged queries, nothing to put in a service) and
`OtpController` (looks up the caller before calling `OtpService`).

---

## 4. Database

The schema is owned by **Flyway**: `V1__init_schema.sql`, `V2__refresh_token_families.sql`,
`V3__duplicate_guards.sql`, `V4__unique_book_isbn.sql`, `V5__checkout_idempotency_key.sql`, `V6__checkout_cart_fingerprint.sql`, `V7__book_version.sql`. Hibernate runs with `ddl-auto=validate`, so if an entity and a migration
disagree, the app (and the test suite) fails at startup instead of silently changing the schema.

### 4.1 Tables the code uses

| Table | Key columns | Constraints / indexes | Why |
|---|---|---|---|
| `users` | `email`, `username`, `password` (BCrypt), `role`, `status` | `UNIQUE(email)`, `UNIQUE(username)` | Stops duplicate accounts even when two sign-ups race. `status` lets an admin disable an account (checked on every request). |
| `refresh_tokens` | `token` (SHA-256 hash), `family_id`, `revoked`, `revoked_reason`, `expires_at`, `replaced_by_token` | `UNIQUE(token)`, `idx_refresh_tokens_family`, `idx_refresh_tokens_user`, FK `user_id ON DELETE CASCADE` | Only the hash is stored, so a DB leak gives no usable tokens. `family_id` groups the rotations of one login so reuse revokes the whole family; the indexes make "revoke family" and "revoke all of a user's" fast. |
| `otps` | `target`, `type`, `code`, `attempt_count`, `is_used`, `expires_at` | `idx_otps_target_type` (V3) | `attempt_count` limits guessing to 3; `is_used` makes a code single use; the index serves the verify and "5 per hour" queries. |
| `vendor_profiles` | `user_id`, `store_name`, `commission_rate`, `status` | `UNIQUE(user_id)` | One vendor profile per user, so a double-submitted application cannot create two. |
| `books` | `title`, `author_name`, `category_name`, `isbn`, `price`, `is_published`, `status`, `uploaded_by_user_id`, `vendor_profile_id`, `view_count`, `total_sales`, `average_rating`, `deleted_at`, `version` | **`uk_books_isbn`** = `UNIQUE(isbn) WHERE isbn IS NOT NULL AND isbn <> ''` (V4), `idx_books_vendor`, `idx_books_status` (and `idx_books_author` / `idx_books_category` on the unused `author_id` / `category_id`) | One book per ISBN even when two creates race; books without an ISBN are not restricted. `deleted_at` is the soft delete (orders and reviews still point to the row). `uploaded_by_user_id` / `vendor_profile_id` are the ownership used by "only your own book". Counters are only changed with atomic `UPDATE ... SET x = x + 1`. `version` (V7, `BIGINT NOT NULL DEFAULT 0`) is the `@Version` optimistic lock that rejects a stale edit with 409. |
| `orders` | `order_number`, `user_id`, `total_amount`, `platform_fee`, `status` | `UNIQUE(order_number)`, `idx_orders_user` | `status` goes PENDING -> PAID / FAILED. A PAID order containing a book is what entitles a buyer to read it. |
| `order_items` | `order_id`, `book_id`, `vendor_profile_id`, `price`, `vendor_earning`, `platform_commission` | FK `order_id ON DELETE CASCADE` | One row per book in the order; keeps the money split at the moment of sale. |
| `payments` | `transaction_id`, `payment_gateway`, `amount`, `status`, `order_id`, `idempotency_key`, `cart_fingerprint` | `UNIQUE(transaction_id)`, **`uk_payments_user_idempotency_key`** = `UNIQUE(user_id, idempotency_key) WHERE idempotency_key IS NOT NULL` (V5), `idx_payments_user_cart_fingerprint` = `(user_id, cart_fingerprint, created_at)` (V6), `idx_payments_user` | `transaction_id` is the idempotency key for webhooks; the row is locked with `SELECT ... FOR UPDATE` while a webhook is processed. `idempotency_key` is the client's key for checkout, so a retried "Buy" cannot create a second order. `cart_fingerprint` (SHA-256 of sorted book ids + gateway) finds a double submit from a client that sent no key; the index makes that "same cart in the last 60 s" lookup cheap. |
| `commissions` | `vendor_profile_id`, `order_item_id`, `gross_amount`, `platform_commission`, `vendor_earning`, `status` | FKs | The vendor's earnings ledger, shown at `GET /api/vendors/me/commissions`. |
| `subscription_plans` | `name`, `plan_type`, `price`, `duration_days`, `is_active` | - | Plans an admin creates; cached for 10 minutes. |
| `user_subscriptions` | `user_id`, `plan_id`, `status`, `start_date`, `end_date` | `idx_user_subscriptions_user`, **`uk_one_active_subscription_per_user`** = `UNIQUE(user_id) WHERE status = 'ACTIVE'` (V3) | Partial unique index: a user can have many CANCELLED / EXPIRED rows but never two ACTIVE ones, even if two subscribe calls race. |
| `reviews` | `user_id`, `book_id`, `rating` (CHECK 1-5), `comment`, `is_moderated` | **`uk_user_book_review` = `UNIQUE(user_id, book_id)`** (V3), `idx_reviews_book` (V3) | One review per user per book; posting again updates it. The index serves the public review list. |
| `favorites` | `user_id`, `book_id` | `uk_user_book_favorite = UNIQUE(user_id, book_id)` | Favouriting twice can never create two rows. |
| `reading_history` | `user_id`, `book_id`, `last_page_read`, `progress_percentage`, `last_read_at` | `uk_user_book_history = UNIQUE(user_id, book_id)` | One progress row per user per book, updated in place. |
| `audit_logs` | `username`, `action`, `entity`, `entity_id`, `ip_address`, `status`, `details` | `idx_audit_logs_user`, FK `user_id ON DELETE SET NULL` | Who did what, from where, success or failure. `SET NULL` keeps the history when a user is deleted. |

### 4.2 Tables that exist but no code uses yet

`authors`, `categories`, `book_files` and `notifications` are in V1 (with entities) for a planned
normalised catalog and in-app notifications. Books currently store `author_name` and `category_name`
as text.

### 4.3 The database techniques in one place

| Problem | Technique | Where |
|---|---|---|
| Two identical inserts at the same moment | `UNIQUE` constraint / partial unique index; the loser gets `DataIntegrityViolationException`, mapped to `409` | `users`, `vendor_profiles`, `favorites`, `reading_history`, `reviews`, `user_subscriptions`, `books.isbn`, `payments.transaction_id`, `payments(user_id, idempotency_key)` |
| Two requests changing the same row (money, sessions) | Pessimistic lock `SELECT ... FOR UPDATE` (`@Lock(PESSIMISTIC_WRITE)`) | `AppUserRepository.findByIdForUpdate` (checkout without a key), `PaymentRepository.findByTransactionIdForUpdate`, `RefreshTokenRepository.findByTokenForUpdate`, `OtpRepository.findValidOtpsForUpdate`, `BookRepository.findByIdForUpdate` (review average) |
| Counters incremented by many users at once | Atomic SQL `UPDATE books SET view_count = view_count + 1` (no read-modify-write) | `BookRepository.incrementViewCount`, `incrementTotalSales` |
| Saving one field of a stale entity overwrites others | `@DynamicUpdate` on `Book`: the UPDATE contains only changed columns | `entity/Book.java` |
| An exception must not undo a security write | `@Transactional(noRollbackFor = AuthenticationException.class)` | `RefreshTokenServiceImpl.rotateRefreshToken`, `OtpServiceImpl.verifyOtp` |
| Deleting data that other rows reference | Soft delete (`deleted_at`) | `BookServiceImpl.deleteBook` |
| Two people editing the same book from stale copies | Optimistic locking: `@Version` on `Book` + the client sends the version it read; a stale one gets `409` | `Book.version`, `BookServiceImpl.rejectStaleVersion`, `GlobalExceptionHandler.handleOptimisticLock` (`BookOptimisticLockIntegrationTest`) |
| A client asking for a huge page (`size=1000000`) | Page-size cap: `size` above `app.pagination.max-page-size` (100) gets `400` | `PageSizeLimitInterceptor`, `WebMvcConfig` (`PageSizeLimitIntegrationTest`) |

---

## 5. API walkthrough

**Response envelope** (`dto/ApiResponse`):

```json
{ "success": true, "message": "Login successful", "data": { "...": "..." }, "timestamp": "2026-12-15T10:00:00" }
```

Errors use the same shape with `success: false` (see [6.2](#62-error-handling)). Paged results put a
`PageResponse` in `data`: `content`, `page`, `size`, `totalElements`, `totalPages`, `first`, `last`.

**Who can call it:** *Public* = no token; *Signed in* = any valid access token (`ROLE_USER`,
`ROLE_VENDOR` or `ROLE_ADMIN`); *Vendor/Admin*; *Admin*. Unless stated otherwise, a missing or bad
token on a protected endpoint gives `401`, and a valid token with the wrong role gives `403`.

**Interview angles** are listed per endpoint; an angle that does not apply is left out.

### 5.1 Auth: `AuthController` -> `AuthServiceImpl`

#### `POST /api/auth/register`
- **Who:** Public. Rate limit 10/min per IP. Audited as `USER_REGISTER`.
- **Request:** `{"username":"asha","email":"asha@example.com","password":"secret123","fullName":"Asha Rao","phoneNumber":"9999999999"}`
- **Response `200`:** `data` = `UserResponse` `{id, name, email, role:"ROLE_USER", subscriptionPlan:"FREE"}`
- **Flow:** `AuthController.register()` -> `AuthServiceImpl.register()` -> `AppUserRepository.findByEmail()`, `existsByUsername()`, `save()` -> table `users`
  1. Bean Validation checks the body (`@NotBlank`, `@Email`, username 3-50 characters, password 6+).
  2. Email or username already exists -> `IllegalArgumentException` -> `400`.
  3. Password is hashed with BCrypt; the role is always `ROLE_USER` (the client cannot choose a role).
  4. Row saved; the response contains no password.
- **Duplicates / concurrency:** the "exists?" check gives a friendly message but is not race proof. If
  two sign-ups with the same email arrive together, both pass the check; `UNIQUE(email)` rejects the
  second insert -> `409`. A duplicate account is impossible.
- **Transaction:** `@Transactional` on `register()`.
- **Security:** BCrypt (salted, slow); the strict per-IP rate limit slows sign-up spam.

#### `POST /api/auth/login`
- **Who:** Public. Rate limit 10/min per IP. Audited as `USER_LOGIN` (the claimed email is recorded even on failure).
- **Request:** `{"email":"asha@example.com","password":"secret123"}`
- **Response `200`:** `data` = `AuthResponse` `{token, refreshToken, user}`. `token` is a 15-minute JWT; `refreshToken` is an opaque random string.
- **Flow:** `AuthController.login()` -> `AuthServiceImpl.login()` -> `AuthenticationManager.authenticate()` (uses `CustomUserDetailsService` + BCrypt) -> `JwtService.generateToken()` -> `RefreshTokenServiceImpl.createRefreshToken()` -> table `refresh_tokens`
  1. Spring Security loads the user by email and compares the BCrypt hash.
  2. Wrong password -> `BadCredentialsException` -> `401 "Invalid email or password"`. Unknown email gives the same message, so emails cannot be probed. Disabled account -> `401 "Account is disabled"`.
  3. A JWT access token is signed (HS256, subject = email, a random `jti` id, no role inside).
  4. A new refresh-token **family** starts: 32 random bytes, only the SHA-256 hash is stored.
- **Concurrency:** two logins create two independent families (two sessions), which is fine.
- **Failure:** DB down -> `500`; Redis down -> login still works (`RedisOutageIntegrationTest`).
- **Security:** brute force is slowed by the 10/min credential budget; roles are re-read from the DB on every request.

#### `POST /api/auth/refresh`
- **Who:** Public (the refresh token is the credential). Not in the stricter credential budget (general 60/min).
- **Request:** `{"refreshToken":"<raw token>"}`  **Response `200`:** `TokenRefreshResponse` `{accessToken, refreshToken}` with a NEW refresh token.
- **Flow:** `AuthController.refreshToken()` -> `AuthServiceImpl.refresh()` -> `RefreshTokenServiceImpl.rotateRefreshToken()` -> `RefreshTokenRepository.findByTokenForUpdate()` / `revokeFamily()` / `save()`
  1. Hash the presented token and load the row **with a row lock** (`SELECT ... FOR UPDATE`).
  2. Not found -> `401`.
  3. Already revoked with reason `ROTATED` -> this is a **replay** (someone copied an old token): revoke every token in the family (`REUSE_DETECTED`) -> `401`. The real user's newest token dies too, so the thief's copy is useless.
  4. Revoked for another reason (logout) or expired -> `401`.
  5. Otherwise issue a new token in the same family and mark the old one `ROTATED` with `replaced_by_token`.
  6. If the account was disabled in the meantime, revoke all its tokens -> `401`.
  7. Sign a new access token.
- **Duplicates / concurrency:** two refreshes with the same token are serialised by the row lock: the first rotates, the second sees `ROTATED` and is treated as a replay (`concurrentRefreshWithSameToken_onlyOneWins`). Strict on purpose.
- **Transaction:** `rotateRefreshToken` uses `@Transactional(noRollbackFor = AuthenticationException.class)`. Without it, throwing the `401` would roll back the family revocation and a stolen family would stay alive. For the same reason `AuthServiceImpl.refresh()` is deliberately **not** `@Transactional` (an outer transaction would roll the revocation back).
- **Security:** only hashes are stored (`refreshTokens_areStoredHashed`); reuse revokes one family, not every device (`reuseInOneFamily_doesNotLogOutOtherDevices`).

#### `POST /api/auth/logout`
- **Who:** Public; body optional. Audited as `USER_LOGOUT`.
- **Request:** header `Authorization: Bearer <access token>` (optional, the React app always sends it) + body `{"refreshToken":"<raw token>"}`  **Response `200`:** always `"Session ended"`.
- **Flow:** `AuthController.logout()` -> `AuthServiceImpl.logout(refreshToken, accessToken)` -> `RefreshTokenServiceImpl.logout()` -> `RefreshTokenRepository.findByToken()` + `revokeFamily()` (reason `LOGOUT`) -> `AuthServiceImpl.denyAccessToken()` -> `AccessTokenDenylist.deny()` -> Redis key `jwt:denylist:<jti>`
  1. The refresh-token family is revoked in PostgreSQL (the session cannot be renewed).
  2. If a correctly signed, unexpired access token was sent, its `jti` is stored in Redis with **TTL = the token's remaining lifetime** (`JwtService.remainingLifetime()`), so Redis deletes the key exactly when the token would have expired anyway.
  3. From the next request on, `JwtAuthenticationFilter` finds the `jti` in the deny-list and leaves the request anonymous -> protected endpoints answer `401` (`logout_revokesTheAccessTokenAtOnce`). Other devices of the same user keep working (`logout_doesNotAffectTheUsersOtherDevices`).
- **Idempotency:** calling it twice, or with an unknown token, still answers `200` (`logout_revokesFamily_andIsIdempotent`), so it cannot be used to test which tokens exist. A forged or expired bearer token is ignored and nothing is stored (`logoutWithAForgedToken_isStill200_andStoresNothing`).
- **Failure (Redis down):** see 6.1, "Access-token deny-list". Logout still answers `200` and the refresh token is still revoked; only the deny-list write is skipped (logged).

#### `POST /api/auth/logout-all`
- **Who:** Signed in (`@PreAuthorize("isAuthenticated()")`). Audited as `USER_LOGOUT_ALL`.
- **Response `200`:** `"N session token(s) revoked"`.
- **Flow:** `AuthController.logoutAll()` -> `AuthServiceImpl.logoutAll(email, accessToken)` -> `RefreshTokenServiceImpl.revokeUserTokens()` -> `RefreshTokenRepository.revokeAllByUserId()` (one bulk UPDATE) -> `AccessTokenDenylist.deny()` for the caller's access token -> `AccessTokenDenylist.denyAllIssuedBefore()` -> Redis key `jwt:revoked-before:<email>` = the current epoch second, TTL = the access-token lifetime
  1. Every refresh token of the user is revoked (no device can renew its session).
  2. The caller's access token is deny-listed by its `jti`.
  3. Every other device's access token is killed too: `JwtAuthenticationFilter` rejects any token of this user whose `iat` is before the stored second. A new login afterwards works (`logoutAll_revokesTheAccessTokensOfEveryDevice_butANewLoginWorks`). The key's TTL is the full token lifetime because after that every older token has expired anyway.
- **Use case:** lost phone or password change: every device must log in again, at once.
- **Precision:** JWT `iat` is in whole seconds, so a token issued in the very same second as the logout-all (before it) is not caught by the cutoff.

### 5.2 Catalog: `BookController` -> `BookServiceImpl`

#### `GET /api/books`
- **Who:** Public. **Query:** `page=0`, `size=12` (max 100, see "Page-size cap" below), `sortBy=title|author|category|price|rating|sales|views|created`, `sortDirection=asc|desc`.
- **Response `200`:** page of `BookResponse` (`id, title, author, category, price, free, published, averageRating, viewCount, totalSales, ...`).
- **Flow:** `BookController.getAllBooks()` -> `BookServiceImpl.getAllBooks()` (`@Cacheable("bookCatalog")`) -> `BookRepository.findByDeletedAtIsNullAndPublishedTrue()`
  1. Cache key = `page:size:sortBy:sortDirection`. A hit is served from Redis with no SQL.
  2. On a miss, query published, non-deleted books. `resolveSortField()` maps the public sort name to a field; unknown names fall back to `title`, so callers cannot sort by arbitrary columns.
- **Caching:** TTL 5 minutes (`app.cache.books-ttl`). Every book write evicts the whole cache (`allEntries = true`), so a deleted or unpublished book disappears on the next read (`unpublish_evictsCatalog_soBookDisappearsImmediately`). Counters such as `viewCount` in a cached page can be up to one TTL old.
- **Failure:** Redis down -> `CacheConfig.LoggingCacheErrorHandler` logs it and the query goes to PostgreSQL (`catalogStillServed_fromDatabase_whenRedisIsDown`).
- **Page-size cap:** before the controller runs, `PageSizeLimitInterceptor.preHandle()` reads `size`; above `app.pagination.max-page-size` (default 100, env `APP_MAX_PAGE_SIZE`), below 1 or not a number -> `IllegalArgumentException` -> `400` `"Page size must be between 1 and 100"`. It is registered for all `/api/**` paths in `WebMvcConfig`, so every list endpoint (search, reviews, orders, audit logs, vendor lists) gets the same limit. Why: one request with `size=1000000` would load the whole table into memory. The controllers take `size` as a plain `@RequestParam int`, not a `Pageable`, which is why `spring.data.web.pageable.max-page-size` would not apply (`PageSizeLimitIntegrationTest`).

#### `GET /api/books/search?keyword=spring`
- **Who:** Public. **Query:** `keyword`, `page`, `size`.
- **Flow:** `BookController.searchBooks()` -> `BookServiceImpl.searchBooks()` -> `BookRepository.searchBooks()`
  1. Blank keyword -> same result as `GET /api/books` sorted by title.
  2. Otherwise case-insensitive `LIKE %keyword%` over title, author, category, ISBN and tags, **published and non-deleted only** (`searchBooks_ShouldNotReturnUnpublishedDrafts`).
- **Not cached** (keywords are too varied). **Performance limit:** a leading-wildcard `LIKE` cannot use a normal index; PostgreSQL full-text search or `pg_trgm` would be the next step.

#### `GET /api/books/{id}`
- **Who:** Public; a token is optional (owners and admins with a token can see drafts).
- **Flow:** `BookController.getBookById()` -> `BookServiceImpl.getBookById()` -> `BookRepository.findByIdAndDeletedAtIsNull()` + `incrementViewCount()`
  1. Not found or soft-deleted -> `404`.
  2. Draft and the caller is not admin or owner (`canSeeDraft()`) -> `404`, not `403`, so the existence of an unreleased title is not revealed.
  3. `view_count` is incremented with an atomic SQL update.
- **Concurrency:** many readers opening the same book are all counted (no lost update). `@DynamicUpdate` on `Book` makes sure a later save of the same book (for example a new average rating) does not overwrite the counter with an old value (`BookCounterLostUpdateIntegrationTest`).
- **Transaction:** `@Transactional` (read and counter update together).

#### `GET /api/books/{id}/access-url`
- **Who:** Signed in. **Response `200`:** `data` = pre-signed S3 URL, valid 60 minutes.
- **Flow:** `BookController.getPresignedAccessUrl()` -> `BookServiceImpl.getPresignedAccessUrl()` -> `isEntitled()` -> `OrderRepository.hasPaidFor()` / `UserSubscriptionRepository.findByUserIdAndStatus()` -> `AwsS3Service.generatePresignedUrl()`
  1. The book must exist.
  2. `isEntitled()` checks, cheapest first: free book -> admin -> owner -> a **PAID** order containing the book -> an ACTIVE subscription whose end date is still in the future.
  3. Not entitled -> `ForbiddenException` -> `403`. No file attached -> `404`.
- **Security:** the URL itself is the credential, so it is short lived and only issued after the entitlement check (`ContentAccessIntegrationTest`: reader without purchase `403`, pending order not enough, buyer / owner / admin allowed, anonymous `401`). The subscription end date is checked even if the nightly expiry job has not run yet (`activeSubscriber_canReadPaidBook_butLapsedOneCannot`).
- **Transaction:** `@Transactional(readOnly = true)`.

#### `POST /api/books`
- **Who:** Vendor/Admin. Audited as `BOOK_CREATE`. **Response `201`.**
- **Request:** `BookRequest` `{"title":"Clean Java","author":"A. Writer","category":"Technology","isbn":"978-1","price":299,"free":false,"published":false,"description":"..."}`
- **Flow:** `BookController.addBook()` -> `BookServiceImpl.addBook()` -> `checkDuplicateIsbn()` -> `assignOwner()` -> `BookRepository.save()`; `@CacheEvict(bookCatalog)`
  1. Validation: title, author, category required; copies >= 0.
  2. ISBN already used -> `DuplicateResourceException` -> `409`.
  3. `assignOwner()` sets `uploaded_by_user_id` and, for a vendor, links the book to their vendor profile (this is what later allows the vendor to edit it).
- **Duplicates / concurrency:** two creates with the same new ISBN at the same moment can both pass `checkDuplicateIsbn()`; the partial unique index `uk_books_isbn` (V4) rejects the second insert -> `409` (`parallelBookCreatesWithTheSameIsbn_leaveExactlyOneBook`). Before V4 the duplicate row was saved and every later `findByIsbn()` failed with a 500.
- **Caching:** evicts the catalog so the new book shows up at once (if published).

#### `PUT /api/books/{id}`
- **Who:** Vendor (own books only) / Admin (any). Audited as `BOOK_UPDATE`.
- **Request:** `BookRequest` as for create, plus optional `"version": 3` = the `version` the client got from `GET /api/books/{id}` (every `BookResponse` carries it).
- **Flow:** `BookController.updateBook()` -> `BookServiceImpl.updateBook()` -> `findBookOrThrow()` -> `assertCanModify()` -> `rejectStaleVersion()` -> `checkDuplicateIsbn(isbn, id)` -> `saveAndFlush()`; `@CacheEvict`
- **Security (ownership):** the URL rule only says "vendors may PUT books". `assertCanModify()` adds "only your own": the caller must be admin, the uploader, or the user behind the book's vendor profile. Otherwise `403`, and the audit aspect records a `FAILURE` row with the actor and book id (`otherVendor_cannotUpdate_publishOrUnpublish_isForbidden`, `forbiddenAttempt_isAuditedAsFailure`). Reader -> `403`, anonymous -> `401`, unknown id -> `404`.
- **Concurrency (optimistic locking):** `Book.version` is a `@Version` column (V7). Two editors load version 3; the first save succeeds and the row becomes version 4; the second still sends 3, so `rejectStaleVersion()` throws `ObjectOptimisticLockingFailureException` and `GlobalExceptionHandler.handleOptimisticLock()` returns `409` "This record was changed by someone else since you loaded it. Reload it and try again." The row keeps the first edit (`BookOptimisticLockIntegrationTest.twoUpdatesWithTheSameVersion_secondOneGets409`). If two requests with the same correct version run at the exact same moment, both pass the check, but Hibernate's `UPDATE ... WHERE id = ? AND version = ?` matches 0 rows for the second one and throws the same exception -> `409`. `saveAndFlush()` runs the UPDATE inside the method so the response already shows the new version. Optimistic (not pessimistic) because edits of one book rarely collide, so nobody should wait on a lock. The atomic counter updates (`incrementViewCount`, `incrementTotalSales`) do not change `version`, so readers never cause a conflict. Without `version` in the body the check is skipped and last write wins (kept for older clients).
- **Transaction:** one `@Transactional`; an exception leaves the row unchanged.

#### `PATCH /api/books/{id}/publish` and `PATCH /api/books/{id}/unpublish`
- **Who:** Vendor (own) / Admin. Audited as `BOOK_PUBLISH` / `BOOK_UNPUBLISH`.
- **Flow:** `BookController.publishBook()` / `unpublishBook()` -> `BookServiceImpl.publishBook()` / `unpublishBook()` -> `assertCanModify()` -> set `published` and `status` (`PUBLISHED` / `DRAFT`) -> `save()`; `@CacheEvict`
- **Idempotency:** publishing an already published book sets the same values again, so it is safe to retry.
- **Caching:** eviction makes an unpublished book vanish from the public list at once.

#### `DELETE /api/books/{id}`
- **Who:** Admin only. Vendors cannot delete, not even their own books (`vendor_cannotDeleteEvenOwnBook_onlyAdminDeletes`). Audited as `BOOK_DELETE`.
- **Flow:** `BookController.deleteBook()` -> `BookServiceImpl.deleteBook()` -> set `deleted_at`, `published = false`, `status = DELETED` -> `save()`; `@CacheEvict`
- **Why soft delete:** orders, commissions and reviews reference the book; a hard delete would break history or fail on foreign keys. Every catalog query filters `deleted_at IS NULL`.
- **Idempotency:** deleting again gives `404` (the book is already hidden).

#### `POST /api/books/upload` (multipart)
- **Who:** Vendor/Admin. **Parts:** `metadata` (BookRequest JSON), `file`. **Response `201`.**
- **Flow:** `BookController.uploadContent()` -> `BookServiceImpl.uploadPartnerContent()` -> `checkDuplicateIsbn()` -> `FileStorageService.store()` (`S3FileStorageService`, `@Primary`) -> `BookRepository.save()`; `@CacheEvict`
  1. The ISBN is checked **before** the file is stored, so a duplicate does not leave an orphan upload.
  2. The file goes to S3 under `books/<uuid>.<ext>` (only logged in mock mode).
  3. **Orphan cleanup:** right after a successful `putObject`, `AwsS3ServiceImpl.deleteIfTransactionRollsBack()` registers a `TransactionSynchronization` on the running transaction. Its `afterCompletion(status)` deletes the object again when `status == STATUS_ROLLED_BACK`; on commit it does nothing.
- **Failure:** S3 upload error -> `RuntimeException` -> `500`, nothing was stored. The book insert fails after the upload (constraint error, any exception) -> the transaction rolls back and the uploaded object is deleted (`storage/S3UploadRollbackCleanupIntegrationTest`). Oversized file -> `413`.

#### `POST /api/books/upload/zip` (multipart)
- **Who:** Vendor/Admin. **Part:** `file` = a `.zip` with `metadata.json`, a cover image and a book file (pdf / epub / mobi / txt).
- **Flow:** `BookController.uploadZipBundle()` -> `BookServiceImpl.uploadZipBundle()` -> `ZipProcessingServiceImpl.processZipFile()` -> `AwsS3Service.uploadFile()` -> `BookRepository.save()`; `@CacheEvict`
  1. Not a `.zip`, or empty -> `400`.
  2. Each entry is extracted to a temp folder. **Zip Slip guard:** an entry such as `../../etc/passwd` that resolves outside the temp folder is refused (`catalog/ZipProcessingServiceTest`).
  3. Cover and book file are uploaded to S3; `metadata.json` fills title, author, category, ISBN and price, with defaults (a bad price is ignored and logged).
  4. The temp folder is always deleted in `finally`.
  5. Both S3 uploads happen inside `uploadZipBundle()`'s transaction, so the same rollback cleanup applies: if the ISBN from `metadata.json` already exists (checked after the uploads) or the book insert fails, the cover and the book file are deleted from S3 (`zipBundleWithADuplicateIsbn_bothUploadedFilesAreDeleted`).
  6. The book is created as **published**.
- **Failure:** a corrupt archive or a Zip Slip attempt ends as `500` with the generic error message.

### 5.3 Reviews, favourites, reading history, recommendations: `LibraryEngagementController` -> `LibraryEngagementServiceImpl`

#### `POST /api/books/{bookId}/reviews`
- **Who:** Signed in. **Request:** `{"rating":5,"comment":"Great"}`. **Response `201`.**
- **Flow:** `LibraryEngagementController.addReview()` -> `LibraryEngagementServiceImpl.addReview()` -> `BookRepository.findByIdForUpdate()` -> `ReviewRepository.findByUserIdAndBookId()` -> `save()` -> `updateBookAverageRating()` (`ReviewRepository.getAverageRatingByBookId()` = SQL `AVG`, then `BookRepository.save()`)
  1. Rating must be 1-5 (Bean Validation and a DB `CHECK`).
  2. The book row is loaded **with a row lock** (`SELECT ... FOR UPDATE`).
  3. If this user already reviewed this book, the existing review is **updated** (upsert); otherwise a new one is inserted.
  4. The book's average is recomputed from all moderated reviews.
- **Concurrency (average):** two readers reviewing the same book at once: without the lock, each computed `AVG` without the other's uncommitted review and the last commit stored a wrong average. With the lock, the second reviewer waits, then sees the first review (`secondReviewerWaitsForTheFirst_soBothRatingsAreInTheAverage`).
- **Duplicates / concurrency:** a double click sent twice at the same moment can pass the "already reviewed?" check twice; `UNIQUE(user_id, book_id)` (V3) rejects the second insert -> `409`. Proven by `parallelReviewPosts_leaveExactlyOneReview_andNoServerErrors` (6 parallel posts -> exactly one row, only `201` / `409`).
- **Transaction:** the review and the average rating commit together.

#### `GET /api/books/{bookId}/reviews`
- **Who:** Public. Page of moderated reviews. **Flow:** `LibraryEngagementServiceImpl.getBookReviews()` -> `ReviewRepository.findByBookIdAndModeratedTrue()` (uses `idx_reviews_book`).

#### `GET /api/users/me/reviews`
- **Who:** Signed in. The caller's own reviews. **Flow:** `getMyReviews()` -> `ReviewRepository.findByUserId()`. The user comes from the token, never from the URL, so nobody can list another user's reviews.

#### `DELETE /api/reviews/{reviewId}`
- **Who:** Signed in, **own review only**.
- **Flow:** `LibraryEngagementController.deleteReview()` -> `LibraryEngagementServiceImpl.deleteReview()` -> `ReviewRepository.findById()` -> ownership check -> `BookRepository.findByIdForUpdate()` -> `delete()` -> `updateBookAverageRating()`
- **Security:** someone else's review -> `ForbiddenException` -> `403`; unknown id -> `404`.
- **Last review:** when the last review is deleted, `AVG` returns null and the average is reset to 0 (`deletingTheLastReview_resetsTheAverageToZero`).

#### `POST /api/books/{bookId}/favorite`
- **Who:** Signed in. **Response `200`.**
- **Flow:** `addFavorite()` -> `FavoriteRepository.existsByUserIdAndBookId()` -> `save()`
- **Idempotency:** favouriting twice keeps one row and still answers `200`. If two requests race, `uk_user_book_favorite` rejects the second insert -> `409`.

#### `DELETE /api/books/{bookId}/favorite`
- **Who:** Signed in. **Flow:** `removeFavorite()` -> `FavoriteRepository.deleteByUserIdAndBookId()`. Idempotent: removing a book that is not a favourite is a no-op `200`.

#### `GET /api/users/me/favorites`
- **Who:** Signed in. Page of the caller's favourite books. **Flow:** `getMyFavorites()` -> `FavoriteRepository.findByUserId()`.

#### `GET /api/books/{bookId}/favorite/status`
- **Who:** Signed in. `data` = `true` / `false`. **Flow:** `isFavorite()` -> `FavoriteRepository.existsByUserIdAndBookId()`.

#### `POST /api/books/{bookId}/progress?lastPage=42&progress=35.5`
- **Who:** Signed in. `SecurityConfig` has an explicit rule for it; before that rule existed, the broader "POST /api/books/** is Vendor/Admin" rule gave readers `403`.
- **Flow:** `LibraryEngagementController.updateProgress()` -> `LibraryEngagementServiceImpl.updateReadingProgress()` -> `ReadingHistoryRepository.findByUserIdAndBookId()` -> `save()`; first time only: `BookRepository.incrementViewCount()`
  1. Existing row for (user, book) -> update page, percentage and `last_read_at`; otherwise insert one.
  2. First time reading -> the book view is counted with the atomic increment.
- **Duplicates / concurrency:** `uk_user_book_history` guarantees one row per user and book; a race on the very first save gives `409` to the loser. The view increment is atomic (`firstReadingProgress_countsAView_atomically`).
- **Idempotency:** sending the same progress twice leaves the same state.

#### `GET /api/users/me/reading-history`
- **Who:** Signed in. Page ordered by `last_read_at` newest first. **Flow:** `getMyReadingHistory()` -> `ReadingHistoryRepository.findByUserIdOrderByLastReadAtDesc()`.

#### `GET /api/books/recommendations?limit=10`
- **Who:** Signed in (`@PreAuthorize`; anonymous -> `401`).
- **Flow:** `LibraryEngagementServiceImpl.getRecommendations()` -> `ReadingHistoryRepository.findReadCategoriesByUserId()` -> `BookRepository.findRecommendedByCategory()` or `findPopularBooks()`
  1. Take the first category the user has read.
  2. Return the best-rated published books in it.
  3. No history, or nothing found -> best sellers.
- **Honest scope:** a simple content-based rule, not machine learning.

### 5.4 OTP: `OtpController` -> `OtpServiceImpl`

#### `POST /api/otps/send`
- **Who:** Signed in. Rate limit 10/min per IP. **Request:** `{"target":"asha@example.com","type":"REGISTRATION","channel":"EMAIL"}`
- **Flow:** `OtpController.sendOtp()` -> `AppUserRepository.findByEmail()` -> `OtpServiceImpl.generateAndSendOtp()` -> `OtpRepository.countRecentOtps()`, `findValidOtps()`, `save()` -> `AwsNotificationService.sendEmail()` / `sendSms()`
  1. 5 codes already sent to this target in the last hour -> the 6th request gets `401 "Too many OTP requests"` (a per-target limit on top of the per-IP limit).
  2. Older unused codes for the same target and type are marked used, so only the newest code works (`requestingANewCode_invalidatesThePreviousOne`).
  3. A 6-digit code from `SecureRandom`, valid 5 minutes, sent by SES / SNS (or logged in mock mode).
- **Failure:** SES / SNS errors are caught and logged; the request still succeeds (the user can resend).

#### `POST /api/otps/verify`
- **Who:** Signed in. Rate limit 10/min per IP. **Request:** `{"target":"...","type":"REGISTRATION","code":"123456"}`
- **Flow:** `OtpController.verifyOtp()` -> `OtpServiceImpl.verifyOtp()` -> `OtpRepository.findValidOtpsForUpdate()` -> `save()`
  1. Load the newest valid code **with a row lock** (`SELECT ... FOR UPDATE`). No valid code -> `401`.
  2. Already 3 attempts -> the code is burned -> `401`.
  3. The attempt counter goes up by one.
  4. Constant-time compare (`MessageDigest.isEqual`).
  5. Wrong -> `401 "N attempt(s) remaining"`.
  6. Right -> the code is marked used (single use).
- **Transaction:** `@Transactional(noRollbackFor = AuthenticationException.class)`: the attempt counter must be saved even though we throw `401`; otherwise it would roll back and allow unlimited guessing (`wrongGuesses_areCounted_andLockTheCodeAfterThree`).
- **Concurrency:** without the lock, eight guesses sent in parallel all read `attempt_count = 0` and all got compared, so an attacker had eight tries instead of three. With the lock they run one after another: three are checked, the rest see the counter at 3 and are refused (`parallelWrongGuesses_cannotGetMoreThanThreeTries`).

#### `POST /api/otps/resend`
- Same as send (`OtpServiceImpl.resendOtp()` calls `generateAndSendOtp()`), with the same limits.

### 5.5 Payments: `PaymentController` -> `PaymentServiceImpl`

#### `POST /api/payments/checkout`
- **Who:** Signed in. Audited as `PAYMENT_CHECKOUT`. **Response `201`.**
- **Request:** `{"bookIds":[3,5],"paymentGateway":"MOCK"}`, optional header `Idempotency-Key: <one new value per purchase attempt>` (at most 100 characters; the React app sends one).
- **Response:** `PaymentResponse` `{id, orderId, orderNumber, paymentGateway, transactionId, amount, currency:"INR", status}`
- **Flow:** `PaymentController.checkout()` -> `PaymentServiceImpl.initiateCheckout()` -> `PaymentRepository.findByUserIdAndIdempotencyKey()` -> `resolveGateway()` -> (no key) `findRecentDuplicateCheckout()` -> `AppUserRepository.findByIdForUpdate()` + `PaymentRepository.findRecentSameCart()` -> `loadPurchasableBooks()` -> `createOrderWithItems()` -> `CommissionServiceImpl.calculateAndRecordCommission()` -> (MOCK) `completeMockPayment()` -> `PaymentRepository.save()`; tables `orders`, `order_items`, `commissions`, `payments`, `books`
  1. With an `Idempotency-Key` that this user already used, return the earlier payment and stop (no new order). The retried body is not compared.
     - **No key sent (server-side fallback):** compute `cartFingerprint()` = SHA-256 of the sorted, de-duplicated book ids + gateway. Lock the buyer's `users` row (`SELECT ... FOR UPDATE`), then look for this user's non-FAILED payment with the same fingerprint created in the last `app.checkout.duplicate-window-seconds` (60). Found -> return it and stop. The lock makes a second checkout of the same user wait until the first commits, so its lookup sees the first payment.
  2. Duplicate ids in the request are removed, so a book cannot be charged twice in one order.
  3. Every book must exist, be published and not deleted, otherwise `404`.
  4. The gateway defaults to MOCK; MOCK is refused (`400`) when `PAYMENT_MOCK_ENABLED=false`.
  5. The order (PENDING) and one item per book are saved; the items are flushed so they have ids.
  6. For each item the commission is computed with `BigDecimal` (platform = price x rate / 100, HALF_UP to 2 decimals; vendor = price - platform; a book with no vendor gives the platform 100%) and a `commissions` row is written.
  7. MOCK: payment SUCCESS, order PAID, `total_sales` incremented atomically per book, receipt email (published as `EmailRequestedEvent`, sent by `EmailAfterCommitListener` only after the checkout transaction commits). Real gateways: the payment stays PENDING until the webhook.
- **Transaction:** the whole checkout is **one** `@Transactional`. If anything fails, order, items, commissions and payment all roll back: no half-created orders.
- **Duplicates / idempotency:** with an `Idempotency-Key`, a retry or double click returns the first payment (`sameKeyTwice_createsOneOrder_andReturnsTheSamePayment`). If two requests with the same key arrive at the same moment, both miss the lookup; the payment row is inserted with `saveAndFlush` before the sale is counted or an email is sent, so the second insert hits `uk_payments_user_idempotency_key`, its whole transaction (order, items, commissions) rolls back and it gets `409` (`parallelDoubleClicksWithOneKey_chargeOnce`). The key is unique per user, so two users can use the same value. **Without a key**, the same cart from the same user within 60 seconds returns the first payment (`withoutKey_sameCartTwice_returnsTheFirstPayment`); six parallel submits all get `201` with the same transaction id and only one order exists (`withoutKey_parallelDoubleSubmit_createsOneOrder`; it fails if the user-row lock is removed). A different cart, the same cart after 60 seconds, or a retry after a FAILED payment is a new order (`withoutKey_differentCart_orAfterTheWindow_orAfterAFailure_isANewOrder`).
- **Why a lock and not a unique constraint for the fallback:** "the same cart within 60 seconds" is a time window, which a unique index cannot express, and a unique "one PENDING order per user" index would not stop MOCK double clicks (MOCK orders are PAID before commit) and would block a user forever behind an abandoned PENDING order. Checkouts of one user are rare, so serialising them costs nothing.
- **Concurrency:** two buyers of the same book at once -> both sales are counted (`UPDATE ... total_sales + 1`).

#### `POST /api/payments/webhook/{gateway}`
- **Who:** Public at the URL level (gateways cannot send a JWT); trusted **only** through the HMAC signature. Never rate limited.
- **Header:** `X-Webhook-Signature: sha256=<hex>` or `t=<epochSeconds>,v1=<hex>`.
- **Body:** `{"transactionId":"TXN-...","status":"SUCCESS"}` (or `FAILED`), or a bare transaction id (treated as SUCCESS) for MOCK.
- **Flow:** `PaymentController.handleWebhook()` -> `PaymentServiceImpl.handleWebhook()` -> `verifyWebhookSignature()` -> `parseWebhook()` -> `PaymentRepository.findByTransactionIdForUpdate()` -> `markPaymentFailed()` / `markPaymentSucceeded()` -> `BookRepository.incrementTotalSales()`
  1. **Signature first:** HMAC-SHA256 of the raw body with the gateway's secret. A gateway with no secret configured is rejected (fail closed). The comparison is constant time. The `t=` form signs `"<t>.<body>"` and rejects timestamps more than 5 minutes off (replay window). Any failure -> `401`.
  2. Malformed JSON or unknown status -> `400`; unknown transaction -> `404`; webhook from a different gateway than the payment's -> `400`.
  3. **Lock** the payment row (`SELECT ... FOR UPDATE`).
  4. Payment already SUCCESS -> return `200` and change nothing.
  5. FAILED event -> payment and order FAILED.
  6. SUCCESS event -> payment SUCCESS, order PAID, sales counted, confirmation email.
- **Duplicates / idempotency:** gateways retry webhooks. SUCCESS is a terminal state, so a repeated SUCCESS or a late FAILED is a harmless `200` (`duplicateDeliveries_creditTheOrderOnce`, `lateFailedEvent_doesNotUndoSuccess`). We answer `200` rather than `409` so the gateway stops retrying.
- **Concurrency:** six identical deliveries fired at once: the row lock makes them run one by one; the first credits the order, the other five see SUCCESS (`concurrentDuplicateDeliveries_creditTheOrderOnce`).
- **Why a lock and not a "processed events" table:** the payment row already is the idempotency record. An event table keyed by the gateway's event id would be better once one payment can receive many event types (refunds, disputes).
- **Transaction:** one `@Transactional`; the lock is held until commit.

#### `GET /api/payments/me`
- **Who:** Signed in. Page of the caller's payments. **Flow:** `PaymentServiceImpl.getUserPayments()` -> `PaymentRepository.findByUserId()`. The user comes from the token only.

### 5.6 Subscriptions: `SubscriptionController` -> `SubscriptionServiceImpl`

#### `GET /api/subscriptions/plans`
- **Who:** Signed in. There is no public URL rule for it, so `anyRequest().authenticated()` applies.
- **Flow:** `SubscriptionServiceImpl.getActivePlans()` (`@Cacheable("subscriptionPlans")`, TTL 10 minutes) -> `SubscriptionPlanRepository.findByActiveTrue()`
- **Caching:** proven by `plans_areCachedInRedis_andEvictedWhenAdminAddsAPlan` (a row inserted behind the service stays invisible until an admin write evicts the cache).

#### `POST /api/subscriptions/plans`
- **Who:** Admin. **Request:** `{"name":"Yearly","planType":"YEARLY","price":1999,"durationDays":365,"maxDownloadsPerMonth":50}`. **Response `201`.**
- **Flow:** `SubscriptionServiceImpl.createPlan()` -> `SubscriptionPlanRepository.save()`; `@CacheEvict(subscriptionPlans, allEntries = true)` so the plan shows up at once.

#### `POST /api/subscriptions/subscribe/{planId}`
- **Who:** Signed in. **Response `201`:** `UserSubscriptionResponse` `{plan, status:"ACTIVE", startDate, endDate}`.
- **Flow:** `SubscriptionController.subscribe()` -> `SubscriptionServiceImpl.subscribeUser()` -> `SubscriptionPlanRepository.findById()` -> `UserSubscriptionRepository.findByUserIdAndStatus("ACTIVE")` -> `saveAndFlush()` (old one CANCELLED) -> `save()` (new one ACTIVE) -> email
  1. Unknown plan -> `404`. Paid plan while the mock gateway is off -> `400` (paid plans cannot be self-granted in production).
  2. The current ACTIVE subscription, if any, is cancelled; then the new one is inserted with end date = now + plan duration.
- **Duplicates / concurrency:** `uk_one_active_subscription_per_user` (partial unique index, V3) allows only one ACTIVE row per user. Two parallel subscribe calls -> exactly one ACTIVE, the loser gets `409` (`parallelSubscribeCalls_leaveExactlyOneActiveSubscription`).
- **Why `saveAndFlush`:** Hibernate would otherwise send the INSERT of the new row before the pending UPDATE of the old row, and the unique index would see two ACTIVE rows (`resubscribing_cancelsTheOldSubscription_insteadOfHittingTheUniqueIndex` fails without it).
- **Transaction:** cancel and insert commit together, or neither does.

#### `GET /api/subscriptions/me`
- **Who:** Signed in. The ACTIVE subscription, else the most recent one, else `data: null` with `"No active subscription found"`.
- **Flow:** `SubscriptionServiceImpl.getCurrentSubscription()` -> `findByUserIdAndStatus()` / `findByUserIdOrderByCreatedAtDesc()`.
- **Background job:** `SubscriptionExpiryScheduler` runs at midnight and calls `processExpiredSubscriptions()` (ACTIVE with end date passed -> EXPIRED, plus an email). Entitlement checks never rely on the job alone; they also check the end date.

### 5.7 Vendors: `VendorController` -> `VendorServiceImpl`

#### `POST /api/vendors/apply`
- **Who:** Signed in. Audited as `VENDOR_APPLY`. **Request:** `{"storeName":"Asha Books","bio":"..."}`. **Response `201`** (status PENDING).
- **Flow:** `VendorServiceImpl.applyForVendor()` -> `VendorProfileRepository.existsByUserId()` -> `save()`
- **Duplicates:** a second application -> `409` (`applyingTwice_is409`); if two race, `UNIQUE(vendor_profiles.user_id)` rejects the second -> `409`.

#### `GET /api/vendors/me`
- **Who:** Signed in. The caller's vendor profile (any status), or `404`. **Flow:** `getVendorProfile()` -> `VendorProfileRepository.findByUserEmail()`.

#### `GET /api/vendors/pending`
- **Who:** Admin. Page of PENDING applications, oldest first. **Flow:** `getPendingApplications()` -> `VendorProfileRepository.findByStatus("PENDING")`. Non-admin -> `403` (`nonAdmin_cannotListOrApprove_403_notServerError`).

#### `PUT /api/vendors/{id}/approve`
- **Who:** Admin. Audited as `VENDOR_APPROVE`. **Body (optional):** `{"commissionRate":12.5}`.
- **Flow:** `VendorServiceImpl.approveVendor()` -> `VendorProfileRepository.findById()` -> validate the rate -> status APPROVED -> user role becomes `ROLE_VENDOR` (`AppUserRepository.save()`) -> email
- **Validation:** a rate outside 0-100 -> `400` (`commissionRateOutsideZeroToHundred_isRejected`).
- **Security:** the new role works on the user's next request with the same token, because roles are read from the DB on every request (`fullOnboarding_flow`).
- **Transaction:** profile and role change commit together. **Idempotency:** approving twice sets the same state again.

#### `PUT /api/vendors/{id}/reject`
- **Who:** Admin. Audited as `VENDOR_REJECT`. **Body (optional):** `{"rejectionReason":"..."}`.
- **Flow:** `VendorServiceImpl.rejectVendor()` -> status REJECTED -> email with the reason. The reason itself is not stored; there is no column for it.

#### `GET /api/vendors/me/books`
- **Who:** Vendor. The vendor's non-deleted books, drafts included. **Flow:** `getVendorBooks()` -> `BookRepository.findByVendorProfileUserEmailAndDeletedAtIsNull()`.

#### `GET /api/vendors/me/commissions`
- **Who:** Vendor. Earnings per sold item. **Flow:** `getVendorCommissions()` -> `CommissionRepository.findByVendorProfileUserEmail()`. The data is scoped by the email in the token, so a vendor only sees their own money.

### 5.8 Admin tools

#### `GET /api/admin/audit-logs`, `GET /api/admin/audit-logs/by-user?username=`, `GET /api/admin/audit-logs/by-action?action=`
- **Who:** Admin (URL rule `/api/admin/**` and `@PreAuthorize`).
- **Flow:** `AuditLogController.getLogs()` / `getByUser()` / `getByAction()` -> `AuditLogRepository.findAllByOrderByCreatedAtDesc()` / `findByUsernameOrderByCreatedAtDesc()` / `findByActionOrderByCreatedAtDesc()`. Read-only, newest first, paged (default size 20).

#### `POST /api/admin/ai/ask`
- **Who:** Admin. **Request:** `{"prompt":"Summarise..."}` (at most 500 characters). **Response:** `{answer}`.
- **Flow:** `AiController.ask()` -> `AiServiceImpl.ask()` -> Spring AI `ChatClient` -> Gemini.
- **Why `@Lazy`:** without an API key `OptionalAiKeyEnvironmentPostProcessor` sets `spring.ai.model.chat=none` (Spring AI would otherwise fail startup with "Incomplete Google GenAI configuration"), so there is no `ChatModel` bean; `@Lazy` lets the app start anyway and builds the AI service on first use.
- **Failure:** a model error, or no key configured -> `500` with the generic message. Tests replace `AiService` with a mock (`AiControllerTest`: admin `200`, user `403`, anonymous `401`).
- **Limits:** admin only and 500-character prompts keep cost and abuse down; there is no per-user token quota.

### 5.9 Files and health

#### `GET /api/files/{fileName}`
- **Who:** Public. Serves a file stored by `LocalFileStorageService`.
- **Flow:** `FileController.getFile()` -> resolve inside the storage folder -> `UrlResource`.
- **Security:** path traversal guard: the normalised path must stay inside the storage folder and be a regular file, otherwise `404` (`fileEndpoint_doesNotServeOutsideStorageFolder`). Paid content is not served here; it goes through pre-signed S3 URLs.

#### `GET /api/health`
- **Who:** Public. Never rate limited.
- **Flow:** `HealthController.health()` -> `SELECT 1` on PostgreSQL, `PING` on Redis.
- **Result:** DB down -> `503 "Database unavailable"`; Redis down -> `200 "Degraded: Redis unavailable, running without cache"` (Redis is optional); all good -> `200 "All systems operational"`.

---

## 6. Cross-cutting concerns

### 6.1 Security flow
1. `RateLimitFilter` (`429` if over budget)
2. `JwtAuthenticationFilter` (sets the user, or leaves the request anonymous)
3. URL rules in `SecurityConfig.securityFilterChain()`
4. `@PreAuthorize` on the controller method
5. Object-level checks in services (`assertCanModify`, review ownership, entitlement)

- **401 vs 403:** 401 = we do not know who you are (no, invalid, expired or forged token; disabled or deleted account), written by the authentication entry point. 403 = we know you, but you may not do this, written by the access-denied handler or thrown as `ForbiddenException`. `GlobalExceptionHandler` re-throws `AccessDeniedException` from `@PreAuthorize` so Spring Security can choose 401 for anonymous and 403 for signed-in callers.
- **Tokens:** access JWT 15 minutes (HS256, subject = email, no role inside). Refresh token = random 256 bits, stored as SHA-256, rotated on every use, family revoked on reuse. Expired refresh tokens are purged nightly (`RefreshTokenServiceImpl.purgeExpired`, 03:30).
- **Access-token deny-list (early revocation):** every access token has a random `jti`. Logout stores it in Redis (`AccessTokenDenylist`, key `jwt:denylist:<jti>`, TTL = remaining lifetime); logout-all also stores `jwt:revoked-before:<email>` (epoch second, TTL = token lifetime). `JwtAuthenticationFilter` reads both keys in one `MGET` per request and rejects a deny-listed token, so a logged-out token gets `401` at once instead of living up to 15 minutes. **Redis down = fail open (default):** `isDenied()` answers "not denied" and logs a WARN, so signed-in users keep working during a Redis outage (`RedisOutageIntegrationTest.signedInCallsStillWork_whenRedisIsDown`). Why: the token lives only 15 minutes, its refresh token is already revoked in PostgreSQL, and the rest of the app (cache, rate limiter) is also built to survive Redis outages; failing closed would log every user out whenever Redis blips. The cost: a token logged out during an outage works until it expires. Set `APP_JWT_DENYLIST_FAIL_CLOSED=true` to reject every bearer token while Redis is unreachable instead (`AccessTokenDenylistTest`). After a Redis error the deny-list does not ask Redis again for 30 seconds (like the rate limiter), so an outage does not add a Redis timeout to every request (`afterARedisFailure_redisIsNotAskedAgainForAWhile`).
- **Passwords:** BCrypt. **CORS:** explicit origin allow-list (`APP_CORS_ALLOWED_ORIGINS`) with credentials, no wildcard. **CSRF:** disabled because the API is stateless and no cookie carries authentication.

### 6.2 Error handling
`GlobalExceptionHandler` maps: `ResourceNotFoundException` 404, `DuplicateResourceException` 409,
`AuthenticationException` / `BadCredentialsException` / `DisabledException` 401, `ForbiddenException` 403,
`IllegalArgumentException` 400, validation errors 400 with a field -> message map, malformed JSON /
missing parameters / wrong types 400, file too large 413, wrong method 405, unknown path 404,
`DataIntegrityViolationException` (unique constraint) 409, `ObjectOptimisticLockingFailureException` 409 with a "reload and try again" message (`handleOptimisticLock`), page size over the cap 400,
anything else 500 with a generic message (the stack trace is only logged, never returned).

### 6.3 Caching
| Cache | Method | Key | TTL | Evicted by |
|---|---|---|---|---|
| `bookCatalog` | `BookServiceImpl.getAllBooks` | `page:size:sortBy:sortDirection` | 5 min | every book write (`@CacheEvict(allEntries = true)`) |
| `subscriptionPlans` | `SubscriptionServiceImpl.getActivePlans` | default | 10 min | `createPlan` |

Redis is the store when `SPRING_CACHE_TYPE=redis` (tests and Docker), otherwise `simple` (in memory).
The cache **fails open**: `CacheConfig.LoggingCacheErrorHandler` logs Redis errors and the method runs
against PostgreSQL. Redis timeouts are 500 ms so a dead Redis does not hang requests. There is no
stampede protection (`sync = true` is not set).

### 6.4 Rate limiting
`RedisFallbackRateLimiter` uses a fixed one-minute window with key `rl:<api|auth>:<ip>:<minute>` and one
atomic Lua script (`INCR` + `PEXPIRE`) per request, shared by every backend instance. When Redis is down
it uses a per-instance Bucket4j bucket with the same budget and skips Redis for 30 seconds, so each
request does not wait for a timeout. `ClientIpResolver` trusts `X-Forwarded-For` only from private or
loopback peers (our nginx) and takes the right-most entry, so a client cannot forge its IP to escape the
limit. `/api/health` and `/api/payments/webhook/**` are never limited.

### 6.5 Logging and audit
`@Audited` is on: register, login, logout, logout-all, book create / update / delete / publish /
unpublish, checkout, vendor apply / approve / reject. `AuditAspect` records action, entity, the first
`@PathVariable` as entity id, the user (or the email claimed in a login / register body), client IP,
SUCCESS / FAILURE and the error message. It runs at the controller boundary, after the service
transaction: an audit insert failure is logged and never rolls back the business change, and failed
calls are still recorded. Security events (token reuse, forbidden edits, rate-limit hits) are logged
at WARN.

### 6.6 Configuration
All settings live in `application.properties` and can be overridden with environment variables:

| Variable | Default | Purpose |
|---|---|---|
| `SPRING_DATASOURCE_URL` / `_USERNAME` / `_PASSWORD` | local PostgreSQL | database |
| `APP_JWT_SECRET` | development value | HS256 key (32+ bytes); set a real one in production |
| `APP_JWT_EXPIRATION_MS` / `APP_JWT_REFRESH_EXPIRATION_DAYS` | `900000` / `7` | token lifetimes |
| `APP_JWT_DENYLIST_FAIL_CLOSED` | `false` | `true` = reject all bearer tokens while Redis is down (default: accept them, see 6.1) |
| `SPRING_CACHE_TYPE`, `REDIS_HOST`, `REDIS_PORT` | `simple`, `localhost`, `6379` | cache and rate limiter |
| `RATE_LIMIT_ENABLED`, `RATE_LIMIT_RPM`, `RATE_LIMIT_AUTH_RPM` | `true`, `60`, `10` | per-IP budgets |
| `STRIPE_WEBHOOK_SECRET`, `RAZORPAY_WEBHOOK_SECRET`, `MOCK_WEBHOOK_SECRET` | empty, empty, development value | webhook HMAC secrets (empty = reject) |
| `PAYMENT_MOCK_ENABLED` | `true` | instant MOCK checkout and self-activated paid plans (demo only) |
| `AWS_MOCK_ENABLED` | `true` | log instead of calling S3 / SES / SNS |
| `GOOGLE_GENAI_API_KEY` | empty | enables the admin AI endpoint; empty = AI endpoint off, the rest of the app starts normally (`OptionalAiKeyEnvironmentPostProcessor`) |
| `SEED_DEMO_DATA` | `true` | demo accounts with public passwords; disable wherever real users exist |
| `CHECKOUT_DUPLICATE_WINDOW_SECONDS` | `60` | without an Idempotency-Key, the same cart again within this time returns the first payment |
| `APP_MAX_PAGE_SIZE` | `100` | largest `size` a list endpoint accepts (`app.pagination.max-page-size`); bigger -> 400 |
| `APP_CORS_ALLOWED_ORIGINS` | `http://localhost:3000,http://127.0.0.1:3000` | browser origins allowed to call the API |

### 6.7 Frontend (React)
The React app talks to the API only through one axios instance, `frontend/src/api/axios.js`
(`baseURL` = `REACT_APP_API_BASE_URL` or `/api`).

| Piece | File | What it does |
|---|---|---|
| Request interceptor | `src/api/axios.js` | reads `accessToken` from `localStorage` and adds `Authorization: Bearer <token>` to every call |
| Response interceptor | `src/api/axios.js` | on a 401 it calls `POST /api/auth/refresh` once, saves the new access and refresh tokens, and replays the failed call |
| Auth state | `src/context/AuthContext.jsx` | `login()`, `logout()`, `register()`; `isAuthenticated` is true when a `user` is stored |
| Route guard | `src/components/common/ProtectedRoute.jsx` | used as a layout route in `App.js`: no user -> `/login`, role not in `allowedRoles` -> `/unauthorized`, else renders the page |

**Refresh flow, step by step**
1. A call comes back 401 and its config has no `_retry` flag yet.
2. If a refresh is already running (`isRefreshing`), the call waits in `failedQueue` and is replayed
   with the new token when the refresh finishes. So ten parallel 401s in one tab cause **one**
   refresh call. This matters because the backend treats a reused refresh token as theft and revokes
   the whole family (see `POST /api/auth/refresh`).
3. Otherwise it marks the call `_retry = true` (so a second 401 does not loop), sends the refresh with
   plain `axios` (not `api`, so the refresh itself does not go through this interceptor), stores the
   new tokens and replays the call.
4. No refresh token, or the refresh fails -> the queued calls are rejected, tokens and `user` are
   removed from `localStorage`, and the browser goes to `/login`.

**Security note:** `ProtectedRoute` only hides pages; the real check is the backend (401 / 403). The UI
never decides what data a user may see.

**Dependencies:** `axios` 1.22, `react-router-dom` 7.18.7 (pulls `react-router` 7.18.7) and
`follow-redirects` 1.16.3 are on patched versions; `npm audit --omit=dev --audit-level=high` reports 0
vulnerabilities and CI fails if a high or critical runtime advisory appears.

### 6.8 Emails are sent only after the transaction commits
Services never call SES directly inside their `@Transactional` method any more. They publish an
`EmailRequestedEvent(toEmail, subject, body)` with Spring's `ApplicationEventPublisher`.
`EmailAfterCommitListener.sendEmail()` is a `@TransactionalEventListener(phase = AFTER_COMMIT,
fallbackExecution = true)`:
1. The service publishes the event; Spring parks it on the current transaction.
2. The transaction commits -> the listener calls `AwsNotificationService.sendEmail()`.
3. The transaction rolls back -> the event is dropped, no email.
4. No transaction at all -> `fallbackExecution = true` sends it at once instead of losing it.
5. SES throws after the commit -> the listener logs the error and swallows it, because the data is
   already saved and the HTTP call must not turn into a 500.

Used by: checkout receipt and webhook confirmation (`PaymentServiceImpl`), vendor approve / reject
(`VendorServiceImpl`), subscribe and nightly expiry (`SubscriptionServiceImpl`), OTP email
(`OtpServiceImpl`). SMS OTPs still go out directly. Proved by `notification/EmailAfterCommitIntegrationTest`
(rollback -> no email, commit -> exactly one email, SES failure after commit -> request still succeeds).

---

## 7. How to run and how to test

### Run locally
```powershell
docker compose up -d postgres redis                                # from the repo root
cd backend; mvn spring-boot:run -Dspring-boot.run.profiles=local   # http://localhost:8000/api/health
cd frontend; npm install; npm start                                # http://localhost:3000
```
Or everything in Docker: `docker compose up --build`.

`DataInitializer` seeds demo data into an empty database (it skips what already exists):

| Role | Email | Password |
|---|---|---|
| Admin | admin@library.com | admin123 |
| Reader | user@library.com | user123 |
| Vendor | vendor@library.com | vendor123 |

These are local demo accounts only. Set `SEED_DEMO_DATA=false` anywhere real users exist.

### Test
```bash
cd backend
mvn -B verify      # needs Docker: Testcontainers starts PostgreSQL 16 and Redis 7
```
134 tests. Integration tests extend `BaseIntegrationTest`: one PostgreSQL and one Redis container per
run, schema built by the real Flyway migrations and validated by Hibernate, and every test starts from
truncated tables and an empty Redis. Real engines are used (not H2) because the behaviour under test
depends on them: `FOR UPDATE`, unique and partial indexes, Lua scripts, TTLs. Coverage report:
`backend/target/site/jacoco/index.html`.

| Test class | What it proves |
|---|---|
| `auth/RefreshTokenRotationIntegrationTest` | rotation, reuse revokes the family, concurrent refresh, logout / logout-all, hashed storage |
| `security/AccessTokenDenylistIntegrationTest` | tokens carry a unique `jti`; after logout the same access token gets `401` while other devices still work; after logout-all every device's token gets `401` and a new login works; Redis key TTLs; forged token on logout stores nothing |
| `security/AccessTokenDenylistTest` | jti deny-list and logout-all cutoff rules (before / same second / after); Redis down: fail-open accepts, fail-closed rejects, Redis skipped for 30 s after a failure, logout does not throw; TTL and skipped (expired / id-less) tokens |
| `security/JwtAuthenticationIntegrationTest` | expired / forged / malformed / disabled-account JWT = 401; role read from the DB |
| `security/AuthSecurityIntegrationTest`, `ai/AiControllerTest` | login 200 / 401; admin routes 401 vs 403 vs 200 |
| `startup/ProductionWiringIntegrationTest` | the app starts with the production `application.properties` and the real Gemini `ChatModel` from Spring AI auto-configuration (dummy key, no call made); with no Gemini key it still starts and only the AI endpoint is off (`OptionalAiKeyEnvironmentPostProcessor`) |
| `catalog/BookOwnershipIntegrationTest` | vendors edit only their own books, forbidden attempts audited, only admins delete, drafts hidden |
| `catalog/BookCatalogIntegrationTest` | public list and search hide drafts |
| `catalog/ZipProcessingServiceTest` | ZIP bundle: metadata read, cover and book file uploaded with the right content type, a `../` entry refused before anything is written or uploaded, empty or non-zip upload rejected |
| `catalog/CatalogCacheIntegrationTest` | catalog cached in Redis, evicted on write, TTL set |
| `catalog/ContentAccessIntegrationTest`, `subscription/SubscriptionIntegrationTest` | paid file URL only for buyers / subscribers / owners / admins; path traversal blocked; plan cache |
| `security/PaymentWebhookIdempotencyIntegrationTest`, `security/PaymentWebhookSecurityIntegrationTest` | signature, timestamp, tampering, duplicate and concurrent duplicate deliveries, checkout + commission |
| `concurrency/DuplicateProtectionIntegrationTest` | one review per user and book, one ACTIVE subscription, one book per ISBN; parallel requests leave 1 row and get 409 |
| `concurrency/CheckoutIdempotencyIntegrationTest` | same Idempotency-Key = one order and the same payment, also under parallel double clicks; keys are per user; without a key the same cart within 60 s (also 6 parallel submits) = one order, different cart / after the window / after a failure = new order |
| `concurrency/ReviewAverageIntegrationTest` | two simultaneous reviews both count in the average; deleting the last review resets it to 0 |
| `concurrency/BookCounterLostUpdateIntegrationTest` | counters do not lose concurrent increments; readers can save progress |
| `concurrency/BookOptimisticLockIntegrationTest` | two book edits with the same `version`: first 200 (version becomes 1), second 409 and the first edit is kept |
| `web/PageSizeLimitIntegrationTest` | `size=100` accepted; `size=101`, `size=1000000`, `0` and `abc` -> 400 |
| `otp/OtpServiceIntegrationTest` | single use, 3-attempt lock (also under parallel guesses), newest code only, 5 per hour |
| `ratelimit/RateLimitFilterTest`, `web/ClientIpResolverTest` | 429 + Retry-After, stricter auth budget, health / webhook not limited, spoofed XFF ignored |
| `ratelimit/RedisFallbackRateLimiterIntegrationTest` | Redis counter shared across instances; fallback still limits when Redis is down |
| `resilience/RedisOutageIntegrationTest` | the app works with Redis down (catalog, login, signed-in calls, health degraded) |
| `vendor/VendorOnboardingIntegrationTest` | onboarding flow, duplicate application 409, commission rate validation |
| `engagement/EngagementIntegrationTest` | reviews and favourites basic flow |
| `storage/S3UploadRollbackCleanupIntegrationTest` | real S3 code path with a mocked `S3Client`: book insert fails or the transaction rolls back -> the uploaded object is deleted; a ZIP bundle with a duplicate ISBN -> both uploaded files deleted; commit -> it is kept |
| `notification/EmailAfterCommitIntegrationTest` | checkout rolled back -> no email; committed -> exactly one email; an SES error after commit does not fail the request |

Frontend tests (Jest + jsdom, the runner that ships with `react-scripts`; no extra test library):
```bash
cd frontend
npm ci --legacy-peer-deps
npm run test:ci    # react-scripts test --watchAll=false
```

| Test file | What it proves |
|---|---|
| `src/__tests__/axiosInterceptors.test.js` | the stored access token is sent as `Bearer`; no header when logged out; a 401 triggers one refresh, saves the new tokens and replays the call; two parallel 401s share a single refresh |
| `src/__tests__/ProtectedRoute.test.jsx` | logged out -> `/login`; wrong role -> `/unauthorized`; allowed role sees the page |

The tests replace axios's network adapter with a fake function, so no backend is needed.
`src/setupTests.js` adds Node's `TextEncoder` (react-router 7 needs it and the jsdom in
`react-scripts` 5 lacks it), and `package.json` maps `react-router/dom` to its CommonJS file because
the Jest 27 inside `react-scripts` does not read package `exports`.

CI (`.github/workflows/ci-cd.yml`) runs `mvn -B verify` (no secrets needed), the frontend tests (`npm run test:ci`) and build, and the
traffic-bot tests on pushes to `main`, `develop` and `upgrade/**` branches and on pull requests to `main`. Image build and EC2 deploy run only when started by
hand on `main`. On pushes a dependency-audit job also runs: OWASP Dependency-Check for the backend (only
when an `NVD_API_KEY` secret exists) and `npm audit --omit=dev --audit-level=high` for the
frontend. Only runtime packages are audited because `react-scripts` and its dev server are build
tools (`devDependencies`); nginx serves the compiled files.

---

## Algorithms used

Every row names the real class and method in `backend/` that runs it (grep the name to jump there).

| Algorithm / technique | Where (class.method) | Why this one | Alternatives, best to worst for this case | Complexity |
|---|---|---|---|---|
| Fixed-window rate limit in Redis (`INCR` + `PEXPIRE` in one Lua script), key per client per minute | `RedisFallbackRateLimiter.tryAcquire` -> `RedisFallbackRateLimiter.redisDecision`, called from `RateLimitFilter` | One atomic round trip; all app instances share the same counter | Fixed window in Redis (simple, shared) > sliding window log in a sorted set (exact, more memory) > per-instance limit only (limit x instances) | O(1) per request |
| Local token bucket fallback (Bucket4j) when Redis is down | `RedisFallbackRateLimiter.localDecision`, `RedisFallbackRateLimiter.newBucket` | Keeps limiting during a Redis outage instead of failing open | Local bucket fallback > fail open (no limit) > fail closed (whole API down with Redis) | O(1); O(keys) memory |
| Backoff before retrying Redis (`redisRetryAt`) | `RedisFallbackRateLimiter.tryAcquire`, `AccessTokenDenylist.isDenied` | After one failure, skip Redis for a while instead of paying a timeout on every request | Fixed backoff window > exponential backoff (better for long outages) > retry every call (timeouts pile up) | O(1) |
| Pessimistic row locks (`@Lock(PESSIMISTIC_WRITE)` = `SELECT ... FOR UPDATE`) | `RefreshTokenRepository.findByTokenForUpdate`, `OtpRepository.findValidOtpsForUpdate`, `PaymentRepository.findByTransactionIdForUpdate`, `BookRepository.findByIdForUpdate`, `AppUserRepository.findByIdForUpdate` | These rows are hot only briefly; locking is simpler than retry loops and stops double refresh, double OTP use, double webhook apply | Pessimistic lock > optimistic `@Version` + retry (better when conflicts are rare and reads dominate) > no lock (lost updates, double spend) | O(1) per row, waits under contention |
| Atomic in-database increment (`SET x = x + 1`) | `BookRepository.incrementViewCount` (from `BookServiceImpl.getBookById`), `BookRepository.incrementTotalSales` (from `PaymentServiceImpl`) | No read-modify-write, so no lost counts | DB atomic update > Redis `INCR` + periodic flush (faster at huge scale) > read, add, save (lost updates) | O(1) |
| Idempotency-Key per user (unique lookup returns the first payment) | `PaymentServiceImpl.initiateCheckout`, `PaymentServiceImpl.normaliseIdempotencyKey`, `PaymentRepository.findByUserIdAndIdempotencyKey` | A retried checkout returns the same payment, no second charge | Client key + DB lookup > server fingerprint only > nothing (double orders) | O(log n) index lookup |
| Cart fingerprint: SHA-256 of sorted book ids + gateway, for duplicate checkout without a key | `PaymentServiceImpl.cartFingerprint`, `PaymentServiceImpl.findRecentDuplicateCheckout` (under `AppUserRepository.findByIdForUpdate`) | Same cart in any order gives the same hash; the user row lock serialises two clicks | Hash of sorted ids > compare item lists (slower) > no check | O(k log k) for k books |
| HMAC-SHA256 webhook signature with constant-time compare | `PaymentServiceImpl.verifyWebhookSignature`, `PaymentServiceImpl.hmacSha256Hex` (`MessageDigest.isEqual`) | Proves the gateway sent the payload; constant-time compare avoids timing leaks | HMAC (what gateways use) > IP allow-list (spoofable, brittle) > shared token in a header (replayable) | O(payload size) |
| Refresh-token rotation with family-based reuse detection; only SHA-256 of the token stored | `RefreshTokenServiceImpl.rotateRefreshToken`, `RefreshTokenServiceImpl.issue`, `RefreshTokenServiceImpl.hash` (SHA-256) | A stolen and replayed token revokes the whole family; a leaked table holds no usable tokens | Rotation + hash + family > long-lived refresh token (stolen token works for days) > store raw token (leak = takeover) | O(1) + one index lookup |
| Access-token deny list in Redis (by `jti` and per-user cutoff time) | `AccessTokenDenylist.isDenied`, `AccessTokenDenylist.deny` and `AccessTokenDenylist.denyAllIssuedBefore` from `AuthServiceImpl.logout` / `AuthServiceImpl.logoutAll` | Logout kills a JWT before it expires | Deny list with TTL = token life > very short tokens only > nothing (logout does not end the token) | O(1) per request |
| HMAC-signed JWT (HS256 via `Keys.hmacShaKeyFor`) | `JwtService.generateToken`, `JwtService` signing key | One backend signs and verifies | HS256 > RS256 (needed when other services verify) > server sessions | O(token size) |
| BCrypt password hashing | `SecurityConfig` (`BCryptPasswordEncoder`), `AuthServiceImpl.register` | Slow, salted, tunable cost | BCrypt > Argon2 (memory-hard, more tuning) > SHA-256 (too fast for passwords) | ~2^cost per check |
| OTP: 6-digit code from `SecureRandom`, 5-minute expiry, attempt limit, locked rows | `OtpServiceImpl.generateOtpCode`, `OtpServiceImpl.verifyOtp` | `SecureRandom` is unpredictable; attempt cap stops brute force of 10^6 codes | SecureRandom + attempt cap > TOTP app (stronger, needs setup) > `Random` (predictable) | O(1) |
| Cache-aside with Redis, TTL per cache, evict-all on write | `BookServiceImpl.getAllBooks` (`@Cacheable`), `@CacheEvict(allEntries = true)` on `addBook`, `updateBook`, `publishBook`, `deleteBook` etc.; TTLs in `CacheConfig` | Catalog is read-heavy; clearing the whole cache on a write is simple and always correct | Evict-all + TTL > per-key eviction (fewer misses, easy to miss a key) > write-through (more code) | O(1) get; O(entries) on clear |
| Keyword search: case-insensitive `LIKE` over title/author/category/ISBN/tags | `BookRepository.searchBooks` from `BookServiceImpl.searchBooks` | Small catalog, no extra system | `LIKE` (fine at this size) > Postgres full-text with GIN index (ranking, scales) > Elasticsearch (best ranking, another service) | O(n) scan (leading `%` cannot use a B-tree) |
| Ranking: popular = `ORDER BY totalSales DESC`, recommended = same category `ORDER BY averageRating DESC` | `BookRepository.findPopularBooks`, `BookRepository.findRecommendedByCategory`, `LibraryEngagementServiceImpl.getRecommendations` | Explainable, no training data needed | Simple sort > collaborative filtering (needs much more data) > random | O(n log n) or index scan |
| Offset pagination (`Pageable`, page + size) with a max page size guard | Repositories returning `Page<...>`, `PageSizeLimitInterceptor.preHandle` | Simple for UI page numbers | Offset (fine for small tables) > keyset/cursor (stable and fast for deep pages) > no paging | O(offset + size) |
| Random file names: UUID v4 prefix | `LocalFileStorageService` (`UUID.randomUUID()`) | No clashes between uploads with the same name | UUID > timestamp (clashes) > original name (overwrites) | O(1) |

Concepts explained in depth: ARGOD2213/system-design (private), docs/03-rate-limiting.md, docs/05-resilience.md, docs/06-caching.md, docs/12-concurrency-and-locking.md, docs/13-idempotency.md, docs/17-unique-ids.md, docs/18-search-and-ranking.md

## 8. Not implemented / known limits

- **No real Stripe / Razorpay checkout.** The MOCK gateway completes payment instantly. Real gateways'
  webhooks are verified if a secret is set, but creating a checkout session is not implemented.
- **Checkout without a key relies on a 60-second window.** A client that sends no `Idempotency-Key`
  is protected only against the same cart within `app.checkout.duplicate-window-seconds`; a user who
  really wants to buy the same cart twice within a minute gets the first payment back. A retry with a
  used key is not compared with the first request's body.
- **Optimistic locking covers book edits only.** `PUT /api/books/{id}` checks `version` only when the client sends it (otherwise last write wins), and publish / unpublish / delete do not take a version. The frontend does not send `version` yet. Other entities have no `@Version`.
- **Access-token revocation needs Redis.** While Redis is down the deny-list is not checked (fail-open,
  configurable); it retries Redis every 30 seconds. The logout-all cutoff has one-second precision
  (JWT `iat`). Each authenticated request costs one extra Redis `MGET`.
- **Emails are sent after commit, but only once and in the request thread.** If SES fails after the
  commit, the email is lost (it is logged, not retried); a transactional outbox table would be needed
  for guaranteed delivery. The send also adds SES latency to the response. SMS OTPs are not deferred.
- **S3 cleanup is best effort.** An upload is deleted when its transaction rolls back, but if the JVM
  dies between the upload and the commit, or the S3 delete itself fails (logged), the object stays.
  A periodic sweep of keys with no `books` row would catch those; it is not implemented. The local
  storage (`LocalFileStorageService`) has no rollback cleanup.
- **Mock S3 mode** (and a failed real presign) returns a placeholder URL
  `http://localhost:8000/api/files/download?key=...` that does not serve the file.
- **Commission status stays PENDING:** there is no vendor payout flow. The vendor rejection reason is
  emailed but not stored.
- **Search uses `LIKE '%word%'`**, which cannot use an index; fine for a small catalog only.
- **Rate limiting** is a fixed window (a client can send 2x the limit across a minute boundary), and
  during a Redis outage each instance enforces its own budget (N instances = N x limit).
- **Cache stampede** is not handled; **open-in-view** is left at Spring's default.
- **`authors`, `categories`, `book_files`, `notifications` tables are unused** (planned features).
- **Frontend tokens live in `localStorage`**, so an XSS bug could read them; an httpOnly cookie for
  the refresh token would be safer. The single-refresh queue works per browser tab only: two tabs
  refreshing at the same moment can still trip the backend's reuse detection and log the user out.
- **Frontend tests are few** (interceptor and route guard only); pages and forms have no tests.
- **Build-tool advisories remain:** `react-scripts` 5 (a devDependency) still pulls old packages with
  advisories. They do not reach the static files nginx serves, which is why CI audits with `--omit=dev`.
- **The AI endpoint** has no per-user quota and no retrieval; it sends the prompt straight to Gemini for
  admins.
