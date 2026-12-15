package com.digitallibrary.service.impl;

import com.digitallibrary.dto.CheckoutRequest;
import com.digitallibrary.dto.PageResponse;
import com.digitallibrary.dto.PaymentResponse;
import com.digitallibrary.entity.*;
import com.digitallibrary.exception.AuthenticationException;
import com.digitallibrary.exception.ResourceNotFoundException;
import com.digitallibrary.repository.*;
import com.digitallibrary.service.AwsNotificationService;
import com.digitallibrary.service.CommissionService;
import com.digitallibrary.service.PaymentService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
public class PaymentServiceImpl implements PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentServiceImpl.class);

    private final PaymentRepository paymentRepository;
    private final OrderRepository orderRepository;
    private final BookRepository bookRepository;
    private final AppUserRepository appUserRepository;
    private final CommissionService commissionService;
    private final AwsNotificationService awsNotificationService;

    @Value("${app.payment.webhook-secret.stripe:}")
    private String stripeWebhookSecret;

    @Value("${app.payment.webhook-secret.razorpay:}")
    private String razorpayWebhookSecret;

    @Value("${app.payment.webhook-secret.mock:}")
    private String mockWebhookSecret;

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
                              AwsNotificationService awsNotificationService) {
        this.paymentRepository = paymentRepository;
        this.orderRepository = orderRepository;
        this.bookRepository = bookRepository;
        this.appUserRepository = appUserRepository;
        this.commissionService = commissionService;
        this.awsNotificationService = awsNotificationService;
    }

    @Override
    @Transactional
    public PaymentResponse initiateCheckout(String userEmail, CheckoutRequest request) {
        AppUser user = appUserRepository.findByEmail(userEmail)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        List<Long> requestedIds = request.getBookIds().stream().distinct().toList();
        List<Book> books = bookRepository.findAllById(requestedIds).stream()
                .filter(b -> b.getDeletedAt() == null && b.isPublished())
                .toList();
        if (books.size() != requestedIds.size()) {
            throw new ResourceNotFoundException("One or more books are not available for purchase");
        }
        String gateway = request.getPaymentGateway() != null
                ? request.getPaymentGateway().toUpperCase(Locale.ROOT) : "MOCK";
        if ("MOCK".equals(gateway) && !mockGatewayEnabled) {
            throw new IllegalArgumentException("The MOCK payment gateway is disabled");
        }

        BigDecimal totalAmount = BigDecimal.ZERO;
        for (Book book : books) {
            totalAmount = totalAmount.add(book.getPrice());
        }

        // Create order
        String orderNumber = "ORD-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        Order order = new Order(orderNumber, user, totalAmount);
        order.setStatus("PENDING");
        Order savedOrder = orderRepository.save(order);

        // Create order items, flush so they are persisted (cascade from the managed order),
        // then record commissions, which reference the persisted items.
        for (Book book : books) {
            OrderItem item = new OrderItem(savedOrder, book, book.getVendorProfile(),
                    book.getPrice(), BigDecimal.ZERO, BigDecimal.ZERO);
            savedOrder.getItems().add(item);
        }
        orderRepository.flush();
        for (OrderItem item : savedOrder.getItems()) {
            commissionService.calculateAndRecordCommission(item);
        }

        // Calculate platform fee
        BigDecimal platformFee = BigDecimal.ZERO;
        for (OrderItem item : savedOrder.getItems()) {
            platformFee = platformFee.add(item.getPlatformCommission());
        }
        savedOrder.setPlatformFee(platformFee);
        orderRepository.save(savedOrder);

        // Create payment record (simulating gateway — in production, this would create a Stripe/Razorpay session)
        String transactionId = "TXN-" + UUID.randomUUID().toString().substring(0, 12).toUpperCase();
        Payment payment = new Payment(user, gateway, transactionId, totalAmount, "INR", "PENDING");
        payment.setOrder(savedOrder);
        payment.setPaymentIntentId("pi_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24));

        // For MOCK gateway, immediately succeed
        if ("MOCK".equalsIgnoreCase(gateway)) {
            payment.setStatus("SUCCESS");
            savedOrder.setStatus("PAID");
            orderRepository.save(savedOrder);

            // Atomic increments: concurrent purchases of the same book cannot lose updates
            for (Book book : books) {
                bookRepository.incrementTotalSales(book.getId());
            }

            // Send email receipt
            String subject = "Payment Confirmation - Digital Library";
            String body = "Your payment of " + totalAmount + " INR for order " + orderNumber + " was successful. Transaction ID: " + transactionId;
            awsNotificationService.sendEmail(user.getEmail(), subject, body);
        }

        Payment savedPayment = paymentRepository.save(payment);
        log.info("Checkout initiated for user {} with order {} and payment {}", userEmail, orderNumber, transactionId);
        return PaymentResponse.fromEntity(savedPayment);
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
        verifyWebhookSignature(gateway, payload, signature);
        WebhookEvent event = parseWebhook(payload);

        Payment payment = paymentRepository.findByTransactionIdForUpdate(event.transactionId())
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found for transaction: " + event.transactionId()));

        if (!payment.getPaymentGateway().equalsIgnoreCase(gateway)) {
            throw new IllegalArgumentException("Webhook gateway does not match the payment's gateway");
        }

        if ("SUCCESS".equals(payment.getStatus())) {
            // Already processed: gateways retry webhooks, so this must be a no-op, not a re-count.
            log.info("Webhook for transaction {} ignored: payment already SUCCESS (event status {})",
                    payment.getTransactionId(), event.status());
            return PaymentResponse.fromEntity(payment);
        }

        if ("FAILED".equals(event.status())) {
            payment.setStatus("FAILED");
            payment.setRawResponse("webhook_failed_at=" + LocalDateTime.now());
            if (payment.getOrder() != null) {
                payment.getOrder().setStatus("FAILED");
            }
            return PaymentResponse.fromEntity(paymentRepository.save(payment));
        }

        payment.setStatus("SUCCESS");
        payment.setRawResponse("webhook_verified_at=" + LocalDateTime.now());

        if (payment.getOrder() != null) {
            Order order = payment.getOrder();
            order.setStatus("PAID");
            orderRepository.save(order);

            for (OrderItem item : order.getItems()) {
                bookRepository.incrementTotalSales(item.getBook().getId());
            }
        }

        Payment savedPayment = paymentRepository.save(payment);

        String subject = "Payment Confirmed - Digital Library";
        String body = "Your payment has been confirmed. Transaction: " + payment.getTransactionId();
        awsNotificationService.sendEmail(payment.getUser().getEmail(), subject, body);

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
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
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
