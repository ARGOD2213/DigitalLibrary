# Digital Library - interview notes

Answers to the questions this project usually gets, written from what the code
actually does. File references are under `backend/src/main/java/com/digitallibrary/`.

## Authentication and sessions

**How does login work?**
`AuthController.login` only calls `AuthServiceImpl.login`, which authenticates email +
password with Spring Security's `DaoAuthenticationProvider` (BCrypt). It returns a
15-minute HS256 access JWT (`JwtService`) and an opaque refresh token from
`RefreshTokenServiceImpl.createRefreshToken`. All auth logic lives in `AuthServiceImpl`;
the controller is HTTP only.

**Two people register with the same email at the same moment?**
Both can pass the "email exists?" check, but `users.email` is `UNIQUE`, so the second
insert fails with `DataIntegrityViolationException`, which the global handler maps to
409. The check is for a friendly 400 message; the constraint is the real guarantee.

**Why is the refresh token opaque and not a JWT?**
It must be revocable and checked against server state on every use anyway, so a
random 256-bit value is enough. Only its SHA-256 digest is stored
(`refresh_tokens.token`), so a database leak does not expose live sessions. A
fast hash is fine here because the input has 256 bits of entropy (no dictionary
attack possible, unlike passwords).

**Walk me through rotation and reuse detection.**
Every login starts a *family* (`family_id`). `/api/auth/refresh`:
1. `findByTokenForUpdate` loads the row with `SELECT ... FOR UPDATE`.
2. If it is already revoked with reason `ROTATED`, someone is replaying an old
   token: every token in the family is revoked (`REUSE_DETECTED`) and the call
   returns 401. The legitimate client's newest token dies too, forcing a fresh login.
3. If revoked for another reason (logout), or expired: 401.
4. Otherwise a new token is issued in the same family and the old one is marked
   `ROTATED` with `replaced_by_token` pointing at the new hash.

**There was a bug here. What was it?**
The original code revoked the user's tokens and then threw an exception inside the
same `@Transactional` method. Runtime exceptions roll the transaction back, so the
revocation never committed: replay was "detected" but nothing was revoked. The fix
is `@Transactional(noRollbackFor = AuthenticationException.class)`. For the same
reason `AuthServiceImpl.refresh` is deliberately not `@Transactional`: an outer
transaction would be marked rollback-only by the exception and undo the revocation.
`RefreshTokenRotationIntegrationTest.replayingRotatedToken_revokesWholeFamily...`
fails if that attribute is removed. The same bug existed in `OtpServiceImpl.verifyOtp`
(the failed-attempt counter was rolled back, allowing unlimited OTP guesses) and is
fixed the same way.

**What happens if two tabs refresh at the same time with the same token?**
The row lock serialises them. The first rotates; the second then sees a `ROTATED`
token and is treated as a replay, so the family is revoked
(`concurrentRefreshWithSameToken_onlyOneWins`). This is a deliberate strict choice;
a production variant could allow a few seconds of grace by returning the already
issued successor instead.

**How does the React app handle an expired access token?**
`frontend/src/api/axios.js` has a response interceptor. On a 401 it calls
`/api/auth/refresh` once, saves the new tokens and replays the call. While one refresh
is running, other 401s in the same tab wait in `failedQueue` instead of starting their
own refresh, so the backend never sees the same refresh token twice from one tab. If the
refresh fails, tokens are cleared and the user goes to `/login`. Proved by
`src/__tests__/axiosInterceptors.test.js`. Two different tabs can still race (see the
answer above).

**Why revoke the family and not all of the user's tokens?**
A replay proves one session's token leaked, not the user's password. Other devices
keep working (`reuseInOneFamily_doesNotLogOutOtherDevices`). `/api/auth/logout-all`
exists for "I lost my phone" or a password change.

**Logout - what about the access token?**
It is revoked at once. Every access token carries a random `jti`. Logout (and
logout-all) stores that `jti` in Redis as `jwt:denylist:<jti>` with TTL = the
token's remaining lifetime, and `JwtAuthenticationFilter` treats a deny-listed token
as invalid -> 401. The TTL means the list cleans itself: the key disappears exactly
when the token would have expired anyway. `AccessTokenDenylistIntegrationTest`
proves it against a real Redis. Disabling an account also takes effect immediately
because the filter loads the user on each request and checks `isEnabled()`.

**Redis is down. Fail open or fail closed for the deny-list?**
Fail open by default: the token is accepted and a WARN is logged. Reasons: the
access token lives at most 15 minutes, the refresh token is revoked in PostgreSQL
(so the session cannot be extended), and the rest of the app is designed to keep
working without Redis. Fail closed would log out every user during any Redis blip.
The risk accepted: a token logged out during the outage works until it expires.
`app.jwt.denylist.fail-closed=true` flips it for stricter deployments
(`AccessTokenDenylistTest` covers both).

**Does logout-all kill the other devices' access tokens too?**
Yes. We only know the `jti` of the caller's token, so logout-all also writes
`jwt:revoked-before:<email>` = now (epoch second) with TTL = the access-token
lifetime. The filter rejects any token of that user whose `iat` is earlier. A fresh
login afterwards has a later `iat` and works. Both keys are read in one `MGET`.
Precision is one second because JWT `iat` is in seconds.

**Where do roles come from?**
Not from the token. `JwtAuthenticationFilter` loads the user by email on each
request, so demotion or approval as a vendor applies to the next request with the
same token (`roleIsReadFromDatabase_soDemotionTakesEffectImmediately`,
`VendorOnboardingIntegrationTest`). Cost: one indexed lookup per request; it could
be cached briefly if it ever showed up in profiles.

## Authorization

**401 vs 403?**
401: the server does not know who you are (missing, malformed, expired, forged
token, disabled account) - produced by the `AuthenticationEntryPoint`. 403: you are
known but not allowed - produced by the `AccessDeniedHandler` or `ForbiddenException`.
`@PreAuthorize` failures are re-thrown from `GlobalExceptionHandler` so Spring
Security's `ExceptionTranslationFilter` can choose 401 for anonymous and 403 for
authenticated callers. Before this, the catch-all handler turned them into 500.

**How do you stop vendor A editing vendor B's book?**
URL rules only say "vendors may PUT books". `BookServiceImpl.assertCanModify`
adds object-level authorization: admins may change anything, others only books
where `uploaded_by_user_id` or the linked vendor profile is theirs. Otherwise 403,
which the audit aspect records as a FAILURE with the actor and book id.

**Can anyone see unpublished drafts?**
`GET /api/books/{id}` is public, but drafts return 404 unless the caller is an admin
or the owner (404 instead of 403 so the existence of a draft is not revealed). The
public list and `GET /api/books/search` only return published, non-deleted books
(search used to leak drafts; `searchBooks_ShouldNotReturnUnpublishedDrafts`).

**A URL rule that was too broad?**
`POST /api/books/**` is Vendor/Admin, which also caught `POST /api/books/{id}/progress`,
so readers got 403 when saving reading progress. An explicit "authenticated" rule for
that path now comes before the broad one (`firstReadingProgress_countsAView_atomically`).
Spring Security uses the first matching rule, so specific rules go first.

**Can a reader download a paid book without buying it?**
No. `getPresignedAccessUrl` issues a 60-minute S3 pre-signed URL only for free
books, admins, the owner, buyers with a `PAID` order containing the book, or users
with an `ACTIVE` subscription whose end date has not passed. (Previously any
signed-in user got a 48-hour URL for anything.)

## Payments

**How is the webhook authenticated?**
It is `permitAll` (gateways cannot send a JWT) and trusted only through an
HMAC-SHA256 of the raw body with a per-gateway secret. No secret configured = reject
(fail closed). Comparison is constant time (`MessageDigest.isEqual`). The optional
`t=<epoch>,v1=<hex>` form signs `"<t>.<body>"` and rejects timestamps older than 5
minutes, which bounds replay of captured requests.

**The same webhook arrives twice. Why is the order not credited twice?**
`PaymentRepository.findByTransactionIdForUpdate` locks the payment row. Inside the
lock, `SUCCESS` is a terminal state: a repeated SUCCESS or a late FAILED returns
200 without side effects. Concurrent duplicates wait on the lock and then see
SUCCESS (`concurrentDuplicateDeliveries_creditTheOrderOnce` fires six at once).
Returning 200 for duplicates matters: a 4xx/5xx would make the gateway keep retrying.

**Why a lock and not a unique "processed events" table?**
Both work. The lock reuses the payment row as the idempotency record and needs no
extra table; an event table keyed by the gateway's event id is the better choice
when one payment can legitimately receive several different events (refunds,
disputes). The current model has only SUCCESS/FAILED.

**Why `UPDATE books SET total_sales = total_sales + 1`?**
Read-modify-write through JPA (`book.setTotalSales(book.getTotalSales() + 1)`)
loses updates when two transactions read the same value. The single UPDATE is
atomic in PostgreSQL. Same for `view_count`, including the first reading-progress
save, which used to do read-modify-write.

**But a later `save(book)` could still write an old counter back?**
It could: Hibernate's default UPDATE contains every column, so saving a book loaded
before other users' increments (for example to store a new average rating) would
write the stale `view_count` back. `Book` has `@DynamicUpdate`, so the UPDATE only
contains the columns that changed (`BookCounterLostUpdateIntegrationTest` fails
without it). `Book` also has a `@Version` column now, but the counter updates are bulk
JPQL queries that do not touch it, so readers never cause a version conflict.

**Two vendors/admins edit the same book at once - who wins?**
The first save. `PUT /api/books/{id}` takes the `version` from the last GET; if the book
changed since then, `BookServiceImpl.rejectStaleVersion` throws
`ObjectOptimisticLockingFailureException` and `GlobalExceptionHandler.handleOptimisticLock`
returns 409 "reload and try again". Two saves at the very same instant are caught by
Hibernate's `UPDATE ... WHERE version = ?` (`BookOptimisticLockIntegrationTest`).

**Can a client ask for a million rows in one page?**
No. `PageSizeLimitInterceptor` rejects `size` above `app.pagination.max-page-size`
(default 100) with 400 on every `/api/**` list endpoint (`PageSizeLimitIntegrationTest`).

**What is the MOCK gateway?**
A demo path: checkout completes instantly and paid subscription plans activate
without payment. `PAYMENT_MOCK_ENABLED=false` switches both off. Stripe/Razorpay
checkout session creation is not implemented; their webhooks are verified if a
secret is configured.

**Transactions in checkout?**
`initiateCheckout` is one transaction: order, items, commissions, payment. Items are
flushed (cascade from the managed order) before commissions reference them - the
earlier order of operations threw `TransientPropertyValueException` (500) for any
book that had a vendor profile. The receipt email is not sent inside the
transaction: the service publishes an `EmailRequestedEvent` and
`EmailAfterCommitListener` (`@TransactionalEventListener(phase = AFTER_COMMIT)`) sends it
only after the commit, so a rollback can never send a receipt.

**Why AFTER_COMMIT and not just "send at the end of the method"?**
The end of the method is still inside the transaction; the commit can fail after it
(constraint checked at flush, connection lost). AFTER_COMMIT runs only when the
database has really saved the data. On rollback Spring drops the event.
`EmailAfterCommitIntegrationTest` proves both cases.

**What if SES fails after the commit?**
The listener logs it and swallows the exception, so the user still gets a 200 for an
order that exists. The email is lost; guaranteed delivery would need an outbox table
plus a retrying sender. That is a known limit.

**The file is uploaded to S3 but the book insert fails. Orphan file?**
No. S3 is not part of the database transaction, so we compensate: after each
successful `putObject`, `AwsS3ServiceImpl.deleteIfTransactionRollsBack()` registers a
`TransactionSynchronization` whose `afterCompletion` deletes the object when the
transaction ROLLED BACK. Commit -> nothing happens. Covers single uploads and both
files of a ZIP bundle. `S3UploadRollbackCleanupIntegrationTest` proves it with a
mocked `S3Client`. Limit: if the process crashes between upload and commit, the
callback never runs; a periodic orphan sweep would be the backstop.

**Why not upload after the commit instead?**
Then a failed upload would leave a book row pointing to a file that does not exist,
which users would see. A short-lived extra object that we delete is the smaller harm.

## Caching

**What is cached and how is it invalidated?**
Public catalog pages (`bookCatalog`, key = page:size:sort:direction, TTL 5 min) and
subscription plans (TTL 10 min), in Redis with JDK serialization. Every book write
in `BookServiceImpl` has `@CacheEvict(allEntries = true)`, so any change is visible
on the next read. Coarse but always correct; per-key eviction is hard for paged,
sorted lists. View counts in cached pages can be up to one TTL stale.

**What if Redis goes down?**
`CacheConfig.LoggingCacheErrorHandler` logs and swallows cache errors, so
`@Cacheable` methods just hit PostgreSQL. Redis timeouts are 500 ms so requests do
not hang. A failed eviction is logged at ERROR because the entry may then be stale
until its TTL. The access-token deny-list fails open (see "Redis is down. Fail open
or fail closed for the deny-list?"). `RedisOutageIntegrationTest` boots the whole app
against a closed Redis port and checks catalog, login, a signed-in call and health.

**Cache stampede?**
Not handled: when a hot key expires, concurrent misses all query PostgreSQL. For
this catalog the query is cheap; `@Cacheable(sync = true)` would collapse misses
per instance if needed.

## Duplicates and concurrency, per feature

**Two identical reviews at the same moment?**
`addReview` is an upsert (find by user + book, update or insert), but two parallel
requests can both see "no review". V3 adds `UNIQUE(user_id, book_id)` on `reviews`;
the loser gets 409. `parallelReviewPosts_leaveExactlyOneReview_andNoServerErrors`
fires six posts at once and expects one row and only 201/409.

**Two subscribe calls at once?**
V3 adds a partial unique index: `UNIQUE(user_id) WHERE status = 'ACTIVE'`. A user can
have many cancelled/expired rows but only one ACTIVE. Resubscribing cancels the old
row with `saveAndFlush` first, because Hibernate would otherwise run the INSERT before
the UPDATE and hit the index (`resubscribing_cancelsTheOldSubscription_...`).

**Two readers review the same book at the same moment. Is the average right?**
It was not. Each transaction inserted its review and ran `AVG` before the other one
committed, so each saw only its own rating, and whichever committed last stored a
wrong average. `addReview` and `deleteReview` now load the book with
`BookRepository.findByIdForUpdate` (`SELECT ... FOR UPDATE`) first, so the second
reviewer waits and then sees the first review. The test holds reader A's transaction
open while reader B reviews (`secondReviewerWaitsForTheFirst_soBothRatingsAreInTheAverage`).
Deleting the last review now resets the average to 0 instead of keeping the old value.

**Favourites, reading history, vendor applications?**
All have database unique constraints (`uk_user_book_favorite`, `uk_user_book_history`,
`vendor_profiles.user_id`). The service checks first for a friendly answer; the
constraint catches the race and becomes 409.

**Two vendors create a book with the same new ISBN at once?**
Both pass `checkDuplicateIsbn`; V4's partial unique index
`UNIQUE(isbn) WHERE isbn IS NOT NULL AND isbn <> ''` rejects the second insert (409).
Partial, because many books have no ISBN. Before V4 the duplicate was saved and every
later lookup by that ISBN failed with a 500 (`parallelBookCreatesWithTheSameIsbn_leaveExactlyOneBook`).

**Can an attacker get more than three OTP guesses by sending them in parallel?**
Not any more. Without a lock, eight parallel guesses all read `attempt_count = 0` and
all were compared. `verifyOtp` now loads the code with `findValidOtpsForUpdate`
(`SELECT ... FOR UPDATE`), so guesses run one after another and only three are checked
(`parallelWrongGuesses_cannotGetMoreThanThreeTries`).

**The user double-clicks "Buy". Two orders?**
Not when the client sends an `Idempotency-Key` header (the React app creates one per
purchase attempt). `initiateCheckout` first looks for this user's payment with that
key and returns it. Two requests at the same instant both miss the lookup, so the
payment row is inserted early with `saveAndFlush`; the second one hits the partial
unique index `UNIQUE(user_id, idempotency_key)`, its whole transaction rolls back and
it answers 409 (`parallelDoubleClicksWithOneKey_chargeOnce`).

**And if the client sends no key?**
Server-side fallback in `PaymentServiceImpl.findRecentDuplicateCheckout`: compute a cart
fingerprint (SHA-256 of sorted book ids + gateway), lock the buyer's `users` row with
`SELECT ... FOR UPDATE`, then look for a non-failed payment of this user with the same
fingerprint from the last 60 seconds. If found, return it. The lock is what makes it
race-safe: the second request waits for the first to commit, then its query sees the
first payment. `withoutKey_parallelDoubleSubmit_createsOneOrder` sends six at once and
gets one order (it fails if the lock line is removed). V6 adds the column and an index
`(user_id, cart_fingerprint, created_at)`.

**Why not a unique constraint on (user_id) WHERE status = 'PENDING'?**
MOCK checkout turns the order PAID inside the same transaction, so two parallel MOCK
checkouts would both pass that index. It would also block a user forever behind an
abandoned PENDING order. A time window cannot be a unique index; a short per-user
lock is simpler and correct. Trade-off: buying the exact same cart twice within 60 s
returns the first payment.

## Rate limiting

**How does it work across several instances?**
`RedisFallbackRateLimiter` runs one Lua script per request: `INCR rl:<key>:<minute>`
and `PEXPIRE` on first use. Atomic, one round trip, shared by all replicas
(`redisCounter_isSharedAcrossLimiterInstances`). Login/register/OTP have a separate,
stricter budget. Responses carry `Retry-After` and `X-RateLimit-*`.

**Fixed window weakness?**
A client can send `limit` requests at 00:59 and `limit` at 01:00. Acceptable for
abuse protection; a sliding-window log or token bucket in Redis would smooth it at
higher cost.

**Redis outage - fail open or closed?**
Neither fully. Failing closed would turn a cache outage into an API outage; failing
open would remove brute-force protection. The limiter falls back to per-instance
Bucket4j buckets with the same budget (effective limit becomes N x limit for N
instances) and skips Redis for 30 s so each request does not pay a timeout.

**How do you get the client IP behind nginx?**
`ClientIpResolver`: `X-Forwarded-For` is honoured only when the direct peer is a
private/loopback address (our nginx). Then the right-most entry is used - the one
nginx appended - because left-most entries are whatever the client sent. A request
hitting port 8000 directly from the internet is keyed by its socket address, so a
forged header cannot rotate its rate-limit key.

## Audit logging

**How does `@Audited` work?**
`AuditAspect` has `@AfterReturning` and `@AfterThrowing` advice on methods annotated
with `@Audited`. It records action, entity, the first `@PathVariable` as entity id,
user (or the email claimed in a login/register body), client IP, status and the
error for failures. It is applied to controller methods, i.e. outside the service
transaction: a failed audit insert can never roll back the business change, and a
failed business call is still recorded. Audit write errors are logged, not thrown.

**Limitation?**
Proxy-based AOP: self-invocation inside the same bean is not intercepted, and only
Spring beans are advised. The audit insert is synchronous; at high volume it could
go to a queue.

## Database and migrations

- Flyway owns the schema (`V1__init_schema.sql`, `V2__refresh_token_families.sql`,
  `V3__duplicate_guards.sql`, `V4__unique_book_isbn.sql`,
  `V5__checkout_idempotency_key.sql`, `V6__checkout_cart_fingerprint.sql`);
  Hibernate runs with `ddl-auto=validate`. Tests run the real migrations on
  PostgreSQL 16, so entity/migration drift fails the build.
- V2 deletes existing refresh tokens because they were stored in plaintext without a
  family; users simply log in again.
- V3 first removes existing duplicates (keeps the newest review, cancels older
  ACTIVE subscriptions) and then adds the unique guards, so it applies cleanly to a
  database that already has bad rows.
- Soft delete for books (`deleted_at`); catalog queries filter it.
- `authors`, `categories`, `book_files`, `notifications` exist in V1 but no code
  uses them yet; books keep author and category as text.

## Testing approach

- Integration tests use Testcontainers PostgreSQL + Redis (not H2) because the
  behaviour under test depends on the real engines: `FOR UPDATE` locking, Lua
  scripts, TTLs, Flyway SQL.
- Concurrency is tested directly with threads released together by a
  `CountDownLatch`, against the service layer and over HTTP
  (`concurrency/DuplicateProtectionIntegrationTest`, `concurrency/BookCounterLostUpdateIntegrationTest`).
- Several tests were written to fail against the old behaviour (reuse rollback, OTP
  counter, vendor checkout 500, paid-content URL).

## Known gaps (honest answers)

- No real Stripe/Razorpay checkout-session creation; MOCK gateway is the demo path.
- Checkout without an Idempotency-Key is protected only by the 60-second same-cart window. Optimistic locking (`@Version`) covers book edits only, and only when the client sends `version`.
- Access-token revocation depends on Redis: while Redis is down the deny-list is skipped
  (fail-open by default); the logout-all cutoff has one-second precision.
- Emails are sent after commit but with no retry: an SES failure after commit loses
  that email (no outbox table).
- Open-in-view is left at Spring's default (enabled) to keep existing lazy-loading
  endpoints working.
