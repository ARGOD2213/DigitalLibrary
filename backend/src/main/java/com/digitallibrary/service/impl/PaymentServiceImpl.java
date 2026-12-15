package com.digitallibrary.service.impl;

import com.digitallibrary.notification.EmailRequestedEvent;
import org.springframework.context.ApplicationEventPublisher;
import com.digitallibrary.dto.CheckoutRequest;
import com.digitallibrary.dto.PageResponse;
import com.digitallibrary.dto.PaymentResponse;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.digitallibrary.entity.Order;
import com.digitallibrary.entity.OrderItem;
import com.digitallibrary.entity.Payment;
import com.digitallibrary.exception.AuthenticationException;
import com.digitallibrary.exception.ResourceNotFoundException;
import com.digitallibrary.repository.AppUserRepository;
import com.digitallibrary.repository.BookRepository;
import com.digitallibrary.repository.OrderRepository;
import com.digitallibrary.repository.PaymentRepository;
import com.digitallibrary.service.CommissionService;
import com.digitallibrary.service.PaymentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.TreeSet;
import java.util.UUID;

@Service
public class PaymentServiceImpl implements PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentServiceImpl.class);

    /** Same as the payments.idempotency_key column length. */
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 100;

    private final PaymentRepository paymentRepository;
    private final OrderRepository orderRepository;
    private final BookRepository bookRepository;
    private final AppUserRepository appUserRepository;
    private final CommissionService commissionService;
    private final ApplicationEventPublisher eventPublisher;

    @Value("${app.payment.webhook-secret.stripe:}")
    private String stripeWebhookSecret;

    @Value("${app.payment.webhook-secret.razorpay:}")
    private String razorpayWebhookSecret;

    @Value("${app.payment.webhook-secret.mock:}")
    private String mockWebhookSecret;

    /** Without an Idempotency-Key, the same cart again within this many seconds is a double submit. */
    @Value("${app.checkout.duplicate-window-seconds:60}")
    private long duplicateWindowSeconds;

    /** MOCK checkout completes instantly with no money moving; switch off where real payments are taken. */
    @Value("${app.payment.mock-gateway-enabled:true}")
    private boolean mockGatewayEnabled;

    /** Max age of a timestamped webhook signature (t=...,v1=...) before it is rejected as a replay. */
    @Value("${app.payment.webhook-tolerance-seconds:300}")
    private long webhookToleranceSeconds;

    private final ObjectMapper objectMapper = new ObjectMapper();

    public PaymentServiceImpl(PaymentRepository paymentRepository,
                              OrderRepository orderRepository,
                              BookRepository bookRepository,
                              AppUserRepository appUserRepository,
                              CommissionService commissionService,
                              ApplicationEventPublisher eventPublisher) {
        this.paymentRepository = paymentRepository;
        this.orderRepository = orderRepository;
        this.bookRepository = bookRepository;
        this.appUserRepository = appUserRepository;
        this.commissionService = commissionService;
        this.eventPublisher = eventPublisher;
    }

    /**
     * Creates an order + payment for the requested books.
     *
     * <p>Everything runs in ONE transaction: if any step fails (a book is missing,
     * the commission insert fails, ...) the order, its items, the commissions and the
     * payment are all rolled back together, so there is never a half-created order.
     *
     * <p>Gateway MOCK completes the payment immediately (demo mode). Real gateways
     * leave the payment PENDING; it becomes SUCCESS later via {@link #handleWebhook}.
     *
     * <p>Idempotency: with an Idempotency-Key, a retry returns the payment created by the
     * first request with that key (the retried body is not compared). Two requests with
     * the same key at the same moment both miss the lookup; the unique index
     * uk_payments_user_idempotency_key rejects the second insert, its whole transaction
     * rolls back and it gets 409, so the order is still created only once.
     *
     * <p>No key sent: server-side fallback, see {@link #findRecentDuplicateCheckout}. The same
     * cart from the same user within app.checkout.duplicate-window-seconds returns the first
     * payment instead of creating a second order.
     */
    @Override
    @Transactional
    public PaymentResponse initiateCheckout(String userEmail, CheckoutRequest request, String idempotencyKey) {
        AppUser user = appUserRepository.findByEmail(userEmail)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        String key = normaliseIdempotencyKey(idempotencyKey);
        if (key != null) {
            Optional<Payment> earlier = paymentRepository.findByUserIdAndIdempotencyKey(user.getId(), key);
            if (earlier.isPresent()) {
                log.info("Checkout retried with an already used idempotency key; returning payment {}",
                        earlier.get().getTransactionId());
                return PaymentResponse.fromEntity(earlier.get());
            }
        }

        String gateway = resolveGateway(request.getPaymentGateway());
        String cartFingerprint = cartFingerprint(request.getBookIds(), gateway);
        if (key == null) {
            Optional<Payment> duplicate = findRecentDuplicateCheckout(user, cartFingerprint);
            if (duplicate.isPresent()) {
                log.info("Checkout without key repeated the same cart within {} s; returning payment {}",
                        duplicateWindowSeconds, duplicate.get().getTransactionId());
                return PaymentResponse.fromEntity(duplicate.get());
            }
        }

        List<Book> books = loadPurchasableBooks(request.getBookIds());

        BigDecimal totalAmount = BigDecimal.ZERO;
        for (Book book : books) {
            totalAmount = totalAmount.add(book.getPrice());
        }

        Order order = createOrderWithItems(user, books, totalAmount);

        String transactionId = "TXN-" + UUID.randomUUID().toString().substring(0, 12).toUpperCase();
        Payment payment = new Payment(user, gateway, transactionId, totalAmount, "INR", "PENDING");
        payment.setOrder(order);
        payment.setPaymentIntentId("pi_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24));
        payment.setIdempotencyKey(key);
        payment.setCartFingerprint(cartFingerprint);
        if (key != null) {
            // Insert now: a parallel request with the same key fails here, before any sale
            // is counted or a receipt email is sent.
            payment = paymentRepository.saveAndFlush(payment);
        }

        if ("MOCK".equalsIgnoreCase(gateway)) {
            completeMockPayment(payment, order, books, user);
        }

        Payment savedPayment = paymentRepository.save(payment);
        log.info("Checkout initiated for user {} with order {} and payment {}",
                userEmail, order.getOrderNumber(), transactionId);
        return PaymentResponse.fromEntity(savedPayment);
    }

    /**
     * Double-submit protection for clients that send no Idempotency-Key.
     *
     * <p>1. Lock this user's row (SELECT ... FOR UPDATE). A second checkout of the same
     * user now waits here until the first one commits or rolls back.
     * <p>2. Look for a payment of this user with the same cart fingerprint, created in the
     * last duplicateWindowSeconds, that did not fail. Because the second request only runs
     * this query after the first has committed, it sees the first payment and returns it.
     *
     * <p>Why a lock on the user row and not a unique index: "same cart within 60 seconds"
     * is a time window, which a unique index cannot express. Checkouts of one user are
     * rare, so making them wait for each other costs nothing in practice.
     */
    private Optional<Payment> findRecentDuplicateCheckout(AppUser user, String cartFingerprint) {
        appUserRepository.findByIdForUpdate(user.getId());

        LocalDateTime since = LocalDateTime.now().minusSeconds(duplicateWindowSeconds);
        List<Payment> recent = paymentRepository.findRecentSameCart(user.getId(), cartFingerprint, since);
        if (recent.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(recent.get(0));
    }

    /**
     * Same books (in any order, duplicates ignored) + same gateway = same fingerprint.
     * SHA-256 hex keeps the column a fixed 64 characters however big the cart is.
     */
    private String cartFingerprint(List<Long> bookIds, String gateway) {
        TreeSet<Long> sortedIds = new TreeSet<>();
        for (Long bookId : bookIds) {
            if (bookId != null) {
                sortedIds.add(bookId);
            }
        }
        String cart = sortedIds + "|" + gateway;
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(cart.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** Blank means "no key"; keys longer than the column are rejected with 400. */
    private String normaliseIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        String key = idempotencyKey.trim();
        if (key.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    "Idempotency-Key must be at most " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        return key;
    }

    /**
     * Loads the requested books and makes sure every one of them can be bought
     * (exists, not soft-deleted, published). Duplicate ids in the request are ignored,
     * so the same book cannot be charged twice in one order.
     */
    private List<Book> loadPurchasableBooks(List<Long> requestedBookIds) {
        List<Long> uniqueIds = new ArrayList<>(new LinkedHashSet<>(requestedBookIds));

        List<Book> purchasable = new ArrayList<>();
        for (Book book : bookRepository.findAllById(uniqueIds)) {
            if (book.getDeletedAt() == null && book.isPublished()) {
                purchasable.add(book);
            }
        }
        if (purchasable.size() != uniqueIds.size()) {
            throw new ResourceNotFoundException("One or more books are not available for purchase");
        }
        return purchasable;
    }

    /** Upper-cases the gateway name (default MOCK) and refuses MOCK when it is switched off. */
    private String resolveGateway(String requestedGateway) {
        String gateway;
        if (requestedGateway != null) {
            gateway = requestedGateway.toUpperCase(Locale.ROOT);
        } else {
            gateway = "MOCK";
        }
        if ("MOCK".equals(gateway) && !mockGatewayEnabled) {
            throw new IllegalArgumentException("The MOCK payment gateway is disabled");
        }
        return gateway;
    }

    /**
     * Saves a PENDING order with one item per book, records the vendor commission for
     * each item and stores the platform's total fee on the order.
     */
    private Order createOrderWithItems(AppUser user, List<Book> books, BigDecimal totalAmount) {
        String orderNumber = "ORD-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        Order order = new Order(orderNumber, user, totalAmount);
        order.setStatus("PENDING");
        Order savedOrder = orderRepository.save(order);

        for (Book book : books) {
            OrderItem item = new OrderItem(savedOrder, book, book.getVendorProfile(),
                    book.getPrice(), BigDecimal.ZERO, BigDecimal.ZERO);
            savedOrder.getItems().add(item);
        }
        // Flush so the items get their ids (cascade from the order) before the
        // commission rows, which reference order_items.id, are inserted.
        orderRepository.flush();

        BigDecimal platformFee = BigDecimal.ZERO;
        for (OrderItem item : savedOrder.getItems()) {
            commissionService.calculateAndRecordCommission(item);
            platformFee = platformFee.add(item.getPlatformCommission());
        }
        savedOrder.setPlatformFee(platformFee);
        return orderRepository.save(savedOrder);
    }

    /** Demo gateway: no money moves, the payment succeeds on the spot. */
    private void completeMockPayment(Payment payment, Order order, List<Book> books, AppUser user) {
        payment.setStatus("SUCCESS");
        order.setStatus("PAID");
        orderRepository.save(order);

        // "total_sales = total_sales + 1" runs inside the database, so two buyers
        // paying for the same book at the same moment are both counted.
        for (Book book : books) {
            bookRepository.incrementTotalSales(book.getId());
        }

        String subject = "Payment Confirmation - Digital Library";
        String body = "Your payment of " + payment.getAmount() + " INR for order " + order.getOrderNumber()
                + " was successful. Transaction ID: " + payment.getTransactionId();
        // Not sent here: the listener sends it only after this checkout transaction commits.
        eventPublisher.publishEvent(new EmailRequestedEvent(user.getEmail(), subject, body));
    }

    /**
     * Processes a signed gateway webhook exactly once per payment state change.
     *
     * <ol>
     *   <li>Verify the HMAC signature (and timestamp, if present) before touching the DB.</li>
     *   <li>Lock the payment row (SELECT ... FOR UPDATE) so concurrent duplicate
     *       deliveries are serialised.</li>
     *   <li>SUCCESS is terminal: a repeated SUCCESS or a late FAILED is acknowledged
     *       with 200 but changes nothing, so gateway retries never double-credit.</li>
     * </ol>
     * Payload: JSON {@code {"transactionId": "...", "status": "SUCCESS|FAILED"}}, or a bare
     * transaction id (treated as SUCCESS) for the simple MOCK gateway.
     */
    @Override
    @Transactional
    public PaymentResponse handleWebhook(String gateway, String payload, String signature) {
        // 1. Authenticity first: an unsigned or wrongly signed call never reaches the database.
        verifyWebhookSignature(gateway, payload, signature);
        WebhookEvent event = parseWebhook(payload);

        // 2. Row lock: a second delivery of the same event waits here until the first
        //    one commits, and then sees status SUCCESS below.
        Payment payment = paymentRepository.findByTransactionIdForUpdate(event.transactionId())
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Payment not found for transaction: " + event.transactionId()));

        if (!payment.getPaymentGateway().equalsIgnoreCase(gateway)) {
            throw new IllegalArgumentException("Webhook gateway does not match the payment's gateway");
        }

        // 3. Idempotency: SUCCESS is final. Gateways retry webhooks, so a repeat must be
        //    a harmless no-op (answer 200, change nothing, count no extra sale).
        if ("SUCCESS".equals(payment.getStatus())) {
            log.info("Webhook for transaction {} ignored: payment already SUCCESS (event status {})",
                    payment.getTransactionId(), event.status());
            return PaymentResponse.fromEntity(payment);
        }

        if ("FAILED".equals(event.status())) {
            return markPaymentFailed(payment);
        }
        return markPaymentSucceeded(payment);
    }

    private PaymentResponse markPaymentFailed(Payment payment) {
        payment.setStatus("FAILED");
        payment.setRawResponse("webhook_failed_at=" + LocalDateTime.now());
        if (payment.getOrder() != null) {
            payment.getOrder().setStatus("FAILED");
        }
        return PaymentResponse.fromEntity(paymentRepository.save(payment));
    }

    private PaymentResponse markPaymentSucceeded(Payment payment) {
        payment.setStatus("SUCCESS");
        payment.setRawResponse("webhook_verified_at=" + LocalDateTime.now());

        Order order = payment.getOrder();
        if (order != null) {
            order.setStatus("PAID");
            orderRepository.save(order);
            for (OrderItem item : order.getItems()) {
                bookRepository.incrementTotalSales(item.getBook().getId());
            }
        }
        Payment savedPayment = paymentRepository.save(payment);

        String subject = "Payment Confirmed - Digital Library";
        String body = "Your payment has been confirmed. Transaction: " + payment.getTransactionId();
        eventPublisher.publishEvent(new EmailRequestedEvent(payment.getUser().getEmail(), subject, body));

        return PaymentResponse.fromEntity(savedPayment);
    }

    record WebhookEvent(String transactionId, String status) {}

    WebhookEvent parseWebhook(String payload) {
        if (payload == null || payload.isBlank()) {
            throw new IllegalArgumentException("Empty webhook payload");
        }
        String trimmed = payload.trim();
        if (!trimmed.startsWith("{")) {
            return new WebhookEvent(trimmed, "SUCCESS");
        }
        try {
            JsonNode node = objectMapper.readTree(trimmed);
            String txn = node.path("transactionId").asText(null);
            String status = node.path("status").asText("SUCCESS").toUpperCase(Locale.ROOT);
            if (txn == null || txn.isBlank()) {
                throw new IllegalArgumentException("Webhook payload has no transactionId");
            }
            if (!status.equals("SUCCESS") && !status.equals("FAILED")) {
                throw new IllegalArgumentException("Unsupported webhook status: " + status);
            }
            return new WebhookEvent(txn, status);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Malformed webhook payload");
        }
    }

    /**
     * Rejects the webhook unless {@code signature} is a valid HMAC-SHA256 of {@code payload}
     * under the secret configured for {@code gateway}. A gateway with no configured secret is
     * rejected outright (fail closed) rather than trusted — this endpoint is unauthenticated
     * since real gateways can't attach a user JWT.
     */
    private void verifyWebhookSignature(String gateway, String payload, String signature) {
        String secret = resolveWebhookSecret(gateway);
        if (secret == null || secret.isBlank()) {
            throw new AuthenticationException("Webhook not configured for gateway: " + gateway);
        }
        if (signature == null || signature.isBlank()) {
            throw new AuthenticationException("Missing webhook signature");
        }

        String body = payload == null ? "" : payload;
        String candidate;
        String signedContent;
        if (signature.startsWith("t=") && signature.contains(",v1=")) {
            // Timestamped form "t=<epochSeconds>,v1=<hex>" signs "<t>.<payload>" and bounds replay age.
            String[] parts = signature.split(",v1=", 2);
            long timestamp;
            try {
                timestamp = Long.parseLong(parts[0].substring(2));
            } catch (NumberFormatException e) {
                throw new AuthenticationException("Invalid webhook signature");
            }
            if (Math.abs(Instant.now().getEpochSecond() - timestamp) > webhookToleranceSeconds) {
                throw new AuthenticationException("Webhook timestamp outside tolerance");
            }
            candidate = parts[1];
            signedContent = timestamp + "." + body;
        } else {
            candidate = signature.startsWith("sha256=") ? signature.substring("sha256=".length()) : signature;
            signedContent = body;
        }
        String expected = hmacSha256Hex(secret, signedContent);

        // Constant-time comparison so the signature cannot be guessed byte by byte via timing.
        boolean valid = MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                candidate.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
        if (!valid) {
            throw new AuthenticationException("Invalid webhook signature");
        }
    }

    private String resolveWebhookSecret(String gateway) {
        if (gateway == null) {
            return null;
        }
        return switch (gateway.toLowerCase(Locale.ROOT)) {
            case "stripe" -> stripeWebhookSecret;
            case "razorpay" -> razorpayWebhookSecret;
            case "mock" -> mockWebhookSecret;
            default -> null;
        };
    }

    private String hmacSha256Hex(String secret, String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] hash = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute webhook signature", e);
        }
    }

    @Override
    public PageResponse<PaymentResponse> getUserPayments(String userEmail, int page, int size) {
        AppUser user = appUserRepository.findByEmail(userEmail)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        Page<Payment> payments = paymentRepository.findByUserId(
                user.getId(), PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt")));
        return PageResponse.fromPage(payments.map(PaymentResponse::fromEntity));
    }
}
