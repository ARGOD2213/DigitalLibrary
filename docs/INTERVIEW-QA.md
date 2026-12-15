# Digital Library - interview Q&A

Short answers in my own words, then the exact places in this repo. Paths are under
`backend/src/main/java/com/digitallibrary/` and tests under `backend/src/test/java/com/digitallibrary/`.
Longer background is in [INTERVIEW-NOTES.md](INTERVIEW-NOTES.md).

## Security

### Explain your JWT authentication flow
The user logs in with email and password, Spring Security checks the BCrypt hash, and I return a
short-lived access JWT (15 minutes) plus an opaque refresh token. Every later request sends the
access token in the `Authorization: Bearer` header. A filter reads it, checks the signature and expiry,
loads the user from the database and puts them in the security context.

In this repo: `AuthController.login` -> `AuthServiceImpl.login` -> `JwtService.generateToken` and
`RefreshTokenServiceImpl.createRefreshToken`. Each request goes through `JwtAuthenticationFilter.doFilterInternal`.

### How does Spring Security process an incoming request?
The request passes through a chain of servlet filters before it reaches the controller. My filters
(rate limit, then JWT) run before `UsernamePasswordAuthenticationFilter`; then the URL rules decide
if the caller may enter; then `@PreAuthorize` on methods can check again. If anything fails,
`ExceptionTranslationFilter` turns it into 401 or 403.

In this repo: `SecurityConfig` registers `RateLimitFilter` and `JwtAuthenticationFilter` with
`addFilterBefore(..., UsernamePasswordAuthenticationFilter.class)`, sets `SessionCreationPolicy.STATELESS`,
the `requestMatchers(...)` rules, `@EnableMethodSecurity`, `unauthorizedEntryPoint()` and `accessDeniedHandler()`.

### Authentication vs authorization
Authentication answers "who are you?" (valid token, real enabled user). Authorization answers
"are you allowed to do this?" (role, and whether this record is yours).

In this repo: authentication in `JwtAuthenticationFilter` + `CustomUserDetailsService`; authorization in
the `SecurityConfig` URL rules (`hasRole`, `hasAnyRole`) and in object checks like
`BookServiceImpl.assertCanModify` and `LibraryEngagementServiceImpl.deleteReview`.

### Where do you validate JWT tokens?
Only in one place, the JWT filter, so controllers never parse tokens. It checks signature and expiry with
the same HMAC key, checks the Redis deny-list (logged-out tokens), and checks the user still exists and is enabled.

In this repo: `JwtAuthenticationFilter.doFilterInternal` calls `JwtService.extractEmail`,
`JwtService.isTokenValid` and `AccessTokenDenylist.isDenied`. Tests: `JwtAuthenticationIntegrationTest`
(`expiredToken_is401`, `tokenSignedWithAnotherKey_is401`, `garbageOrMalformedHeader_is401`,
`tokenOfDisabledAccount_is401_evenBeforeExpiry`).

### How do you implement role-based access control?
Roles are stored on the user row, not trusted from the token, so a demotion works on the next request.
URL rules give coarse access by role, for example only ADMIN can delete books.

In this repo: `UserRole` enum; `SecurityConfig` rules like
`.requestMatchers("/api/admin/**").hasRole("ADMIN")` and
`.requestMatchers(HttpMethod.DELETE, "/api/books/**").hasRole("ADMIN")`. Test:
`JwtAuthenticationIntegrationTest.roleIsReadFromDatabase_soDemotionTakesEffectImmediately`,
`BookOwnershipIntegrationTest.vendor_cannotDeleteEvenOwnBook_onlyAdminDeletes`.

### How do you prevent users from accessing another user's records?
A role is not enough, so the service checks ownership. "My" endpoints never take a user id from the client;
they use the logged-in email from the `Principal` and query by that user. For shared records like books,
the service compares the owner with the caller and throws 403.

In this repo: `BookServiceImpl.assertCanModify` and `BookServiceImpl.isOwner`;
`LibraryEngagementServiceImpl.deleteReview` (throws `ForbiddenException`);
`PaymentServiceImpl.getUserPayments` and `LibraryEngagementServiceImpl.getMyReadingHistory` take the email
from the controller's `Principal`. Drafts of other vendors return 404 in `BookServiceImpl.getBookById`.
Tests: `BookOwnershipIntegrationTest.otherVendor_cannotUpdate_publishOrUnpublish_isForbidden`,
`draft_isHiddenFromPublicAndOtherVendors_butVisibleToOwnerAndAdmin`.

### What happens when a JWT expires?
The filter does not authenticate the request, so a protected endpoint answers 401. The React client
catches the 401, calls `/api/auth/refresh` once, stores the new tokens and repeats the original call.

In this repo: `JwtAuthenticationIntegrationTest.expiredToken_is401`; client side in
`frontend/src/api/axios.js` (response interceptor with `failedQueue`).

### How do you handle refresh tokens?
The refresh token is a random value; I store only its SHA-256 hash. Each refresh rotates it: the old one
is marked `ROTATED` and a new one is issued in the same family. If a rotated token is used again, that is a
replay, so I revoke the whole family. The row is locked with `SELECT ... FOR UPDATE` so two refreshes cannot both win.

In this repo: `AuthController.refresh` -> `AuthServiceImpl.refresh` -> `RefreshTokenServiceImpl`
(method annotated `@Transactional(noRollbackFor = AuthenticationException.class)` so the revocation commits)
and `RefreshTokenRepository`. Tests: `RefreshTokenRotationIntegrationTest`
(`replayingRotatedToken_revokesWholeFamily...`, `concurrentRefreshWithSameToken_onlyOneWins`).
Logout puts the access token's `jti` on the Redis deny-list: `AccessTokenDenylist.deny`, `denyAllIssuedBefore`.

### 401 vs 403
401 means I don't know who you are: no token, bad signature, expired, or disabled account. 403 means
I know you, but you are not allowed, like a reader calling an admin endpoint or a vendor editing another vendor's book.

In this repo: `SecurityConfig.unauthorizedEntryPoint()` (401) and `SecurityConfig.accessDeniedHandler()` (403);
`GlobalExceptionHandler.handleAuthException` (401) and `handleForbidden` (403); `handleAccessDenied` re-throws
so Spring Security picks 401 vs 403 instead of a 500.

### How would you investigate an authorization defect?
First reproduce it with the exact token and role, and note the status code: 401 points to the filter,
403 points to URL rules or the service check. Then I check the order of `requestMatchers`, because the first
matching rule wins, and then the service ownership check. I write a failing test first, fix, and keep the test.

In this repo: a real case - `POST /api/books/**` (Vendor/Admin) caught `POST /api/books/{id}/progress`, so
readers got 403. Fixed by adding the specific `authenticated()` rule earlier in `SecurityConfig`; proved by
`BookCounterLostUpdateIntegrationTest.firstReadingProgress_countsAView_atomically`. Failed attempts are also in
the audit log (`BookOwnershipIntegrationTest.forbiddenAttempt_isAuditedAsFailure`).

## Errors and validation

### How do you handle exceptions globally?
One `@RestControllerAdvice` turns exceptions into the same JSON shape with the right status, so controllers
have no try/catch. Unknown errors become 500 with a generic message and are logged.

In this repo: `GlobalExceptionHandler` - `handleNotFound` (404), `handleDuplicate` and `handleConflict`
(409, also for `DataIntegrityViolationException`), `handleValidation` (400), `handleTooLarge`,
`handleUnexpected` (500). Response wrapper: `ApiResponse`.

### How do you validate requests?
Request DTOs carry Bean Validation annotations and controllers use `@Valid`, so bad input is rejected
with 400 and a field-to-message map before the service runs. Business rules (duplicate ISBN, ownership) are
checked in the service.

In this repo: `@Valid` in `AuthController`, `BookController`, `PaymentController` and others; DTOs like
`RegisterRequest`, `CheckoutRequest`; `GlobalExceptionHandler.handleValidation` for
`MethodArgumentNotValidException`; `BookServiceImpl.checkDuplicateIsbn`.

## Transactions and JPA

### @Transactional, and what an unchecked exception does inside it
By default a `RuntimeException` marks the transaction for rollback, and checked exceptions don't. I hit a
real bug with this: refresh-token reuse revoked the family and then threw, so the revocation was rolled back.
The fix was `noRollbackFor` on the method that must keep its write.

In this repo: `RefreshTokenServiceImpl` and `OtpServiceImpl.verifyOtp` use
`@Transactional(noRollbackFor = AuthenticationException.class)`. `AuthServiceImpl.refresh` is deliberately not
transactional so an outer transaction can't undo it. `PaymentServiceImpl.initiateCheckout` is one transaction for
order, items, commissions and payment.

### Why does @Transactional fail on self-invocation?
Spring adds transactions with a proxy around the bean. If a method calls another method of the same class
with `this.method()`, the call never goes through the proxy, so the annotation on the inner method is ignored.
Fixes: move the method to another bean, or put the annotation on the public entry method.

In this repo: I keep the transaction on the public service method that the controller calls (for example
`PaymentServiceImpl.initiateCheckout`), and helpers like `findRecentDuplicateCheckout` just run inside it.
The same proxy limit applies to `@Audited` in `AuditAspect`.

### N+1 problem
N+1 is one query for a list and then one more query per row when a lazy relation is touched. I fix it with a
fetch join or an entity graph for the screens that need the relation.

In this repo: `RefreshTokenRepository` uses `JOIN FETCH r.user` because the user is always needed.
Not fully solved elsewhere: `BookServiceImpl.isOwner` reads the lazy `vendorProfile`, and open-in-view is
left at Spring's default, so a list that touched it could run extra queries. No batch-fetch setting is configured.

### Lazy vs eager
Lazy loads a relation only when you touch it; eager always loads it. I make `@ManyToOne` lazy, because
JPA's default for it is eager and that pulls in data most screens don't use.

In this repo: every relation in `entity/` is `@ManyToOne(fetch = FetchType.LAZY)` (for example `Book`,
`Payment`, `OrderItem`, `ReadingHistory`).

### Pagination
Lists take `page`, `size` and sort, and the repository returns a Spring Data `Page`, which I map to a small
`PageResponse` so the JSON is stable. The sort field is whitelisted so a client can't sort by any column.

In this repo: `BookController` (`page` default 0, `size` default 12) -> `BookServiceImpl.getAllBooks` with
`PageRequest.of(...)` and `resolveSortField`; `PageResponse.fromPage`; `PaymentRepository.findByUserId(Long, Pageable)`.
Page-size cap: `PageSizeLimitInterceptor` (registered in `WebMvcConfig` for `/api/**`) rejects `size` above
`app.pagination.max-page-size` (default 100), below 1 or not a number with 400, so nobody can load a whole table
in one request. Test: `PageSizeLimitIntegrationTest.sizeAboveTheLimit_isRejectedWith400`.

### How do you find duplicate records?
In SQL I group by the business key and keep groups with `HAVING COUNT(*) > 1`. To stop new duplicates I add
a unique constraint, because a "check first" in code loses the race when two requests arrive together.

In this repo: `V3__duplicate_guards.sql` removes existing duplicate reviews and active subscriptions and then
adds `UNIQUE(user_id, book_id)` and a partial unique index for ACTIVE subscriptions; `V4__unique_book_isbn.sql`
adds a partial unique ISBN index. Test: `DuplicateProtectionIntegrationTest.parallelReviewPosts_leaveExactlyOneReview_andNoServerErrors`.

## Caching, rate limiting, idempotency, locking

### Redis caching strategy and cache invalidation
I cache read-heavy public data with a TTL: catalog pages for 5 minutes and subscription plans for 10.
Every book write evicts the whole catalog cache, which is coarse but always correct for paged lists.
If Redis is down, cache errors are logged and the request goes to PostgreSQL.

In this repo: `BookServiceImpl.CATALOG_CACHE` with `@Cacheable` on `getAllBooks` and `@CacheEvict(allEntries = true)`
on writes; `CacheConfig` (TTLs, `LoggingCacheErrorHandler`). Tests: `CatalogCacheIntegrationTest`, `RedisOutageIntegrationTest`.

### Rate limiting
A filter counts requests per client per minute in Redis with one Lua script (INCR + expire), so all instances
share the count. Auth endpoints have a stricter budget. If Redis is down it falls back to in-memory Bucket4j
buckets per instance instead of failing open or closed.

In this repo: `RateLimitFilter`, `RedisFallbackRateLimiter`, `ClientIpResolver`. Tests:
`RedisFallbackRateLimiterIntegrationTest.redisCounter_isSharedAcrossLimiterInstances`, `RateLimitFilterTest`, `ClientIpResolverTest`.

### Idempotency of checkout and payment webhooks
Checkout accepts an `Idempotency-Key` header; the same key returns the same payment, and a unique index makes
the second parallel request fail with 409. Without a key, a short per-user lock plus a 60-second cart fingerprint
check stops double clicks. For webhooks I lock the payment row; SUCCESS is final, so a repeat returns 200 with no side effects.

In this repo: `PaymentController` (`Idempotency-Key` header) -> `PaymentServiceImpl.initiateCheckout`,
`findRecentDuplicateCheckout`; `PaymentServiceImpl.handleWebhook` with `PaymentRepository.findByTransactionIdForUpdate`;
`V5__checkout_idempotency_key.sql`, `V6__checkout_cart_fingerprint.sql`. Tests:
`CheckoutIdempotencyIntegrationTest` (`parallelDoubleClicksWithOneKey_chargeOnce`, `withoutKey_parallelDoubleSubmit_createsOneOrder`),
`PaymentWebhookIdempotencyIntegrationTest.concurrentDuplicateDeliveries_creditTheOrderOnce`, `PaymentWebhookSecurityIntegrationTest`.

### Optimistic vs pessimistic locking
Optimistic locking uses a `@Version` column and fails the second writer at commit, good when conflicts are rare.
Pessimistic locking (`SELECT ... FOR UPDATE`) makes the second writer wait, good when conflicts are likely and
must be serialised, like the same webhook arriving twice.

In this repo: pessimistic locks - `findByTransactionIdForUpdate`, `RefreshTokenRepository.findByTokenForUpdate`,
`BookRepository.findByIdForUpdate`, `OtpRepository.findValidOtpsForUpdate`. Counters use atomic
`UPDATE ... SET total_sales = total_sales + 1`, and `Book` has `@DynamicUpdate` (`BookCounterLostUpdateIntegrationTest`).
Optimistic locking: `Book.version` is a `@Version` column (`V7__book_version.sql`, `BIGINT NOT NULL DEFAULT 0`).
`PUT /api/books/{id}` takes the `version` the client read; `BookServiceImpl.rejectStaleVersion` refuses a stale one,
and Hibernate's `WHERE version = ?` catches two saves at the same instant. Both end in
`ObjectOptimisticLockingFailureException` -> `GlobalExceptionHandler.handleOptimisticLock` -> 409 "reload and try again".
I chose optimistic here because two edits of one book rarely collide. Test:
`BookOptimisticLockIntegrationTest.twoUpdatesWithTheSameVersion_secondOneGets409`.

### Filters vs interceptors
A servlet filter runs before Spring MVC, on every request, and works with raw request/response - right for
security and rate limiting. An interceptor runs inside Spring MVC around a known controller handler.
AOP goes one level deeper, around bean methods.

In this repo: filters - `JwtAuthenticationFilter` and `RateLimitFilter` (both `OncePerRequestFilter`).
Interceptor - `PageSizeLimitInterceptor` (a `HandlerInterceptor`, registered in `WebMvcConfig`) checks the `size`
parameter of list endpoints; it throws inside Spring MVC, so `GlobalExceptionHandler` turns it into a normal 400.
Cross-cutting method logic uses AOP (`AuditAspect`).

### AOP audit logging
I mark controller methods with `@Audited`, and an aspect writes an audit row after success or failure with the
user, action, entity id, IP and status. Writing it outside the service transaction means a failed audit
insert can't roll back the business change.

In this repo: `Audited` annotation, `AuditAspect` (`@AfterReturning` / `@AfterThrowing`), `AuditLogRepository`,
read via `AuditLogController`. Test: `BookOwnershipIntegrationTest.forbiddenAttempt_isAuditedAsFailure`,
`JwtAuthenticationIntegrationTest.loginAttempts_areAudited_withClaimedEmail`.

### How are S3, SES and SNS used?
S3 stores book files; downloads use a pre-signed URL that expires, and only buyers, subscribers, owners or admins
get one. If the database insert fails after an upload, a rollback hook deletes the S3 object. SES sends emails
like receipts after the transaction commits, and SNS sends OTP SMS.

In this repo: `AwsS3ServiceImpl.uploadFile`, `deleteIfTransactionRollsBack`, `generatePresignedUrl`;
`BookServiceImpl.getPresignedAccessUrl`; `AwsNotificationServiceImpl.sendEmail` (SES) and `sendSms` (SNS);
`EmailAfterCommitListener` (`@TransactionalEventListener(phase = AFTER_COMMIT)`); `OtpServiceImpl` sends SMS OTPs;
clients in `AwsConfig`. Tests: `S3UploadRollbackCleanupIntegrationTest`, `EmailAfterCommitIntegrationTest`, `ContentAccessIntegrationTest`.
Not in this repo: retry or an outbox for SES - a failed email after commit is logged and lost.
