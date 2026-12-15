package com.digitallibrary.security;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.digitallibrary.entity.Order;
import com.digitallibrary.entity.OrderItem;
import com.digitallibrary.entity.Payment;
import com.digitallibrary.entity.VendorProfile;
import com.digitallibrary.repository.CommissionRepository;
import com.digitallibrary.repository.OrderRepository;
import com.digitallibrary.repository.VendorProfileRepository;
import com.digitallibrary.service.PaymentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Exactly-once effects for payment webhooks: duplicates (sequential or concurrent)
 * never credit an order twice; signatures, timestamps and state transitions are enforced.
 */
class PaymentWebhookIdempotencyIntegrationTest extends BaseIntegrationTest {

    private static final String SECRET = "test-mock-webhook-secret";

    @Autowired private PaymentService paymentService;
    @Autowired private OrderRepository orderRepository;
    @Autowired private VendorProfileRepository vendorProfileRepository;
    @Autowired private CommissionRepository commissionRepository;

    private Book book;

    private Payment pendingOrderPayment(String txn) {
        AppUser buyer = createUser("buyer-" + txn + "@example.com", "ROLE_USER");
        AppUser vendor = createUser("seller-" + txn + "@example.com", "ROLE_VENDOR");
        book = createOwnedBook("Paid Book " + txn, vendor, new BigDecimal("250.00"));

        Order order = new Order("ORD-" + txn, buyer, new BigDecimal("250.00"));
        order.setStatus("PENDING");
        order.getItems().add(new OrderItem(order, book, null, new BigDecimal("250.00"), BigDecimal.ZERO, BigDecimal.ZERO));
        order = orderRepository.save(order);

        Payment payment = new Payment(buyer, "MOCK", txn, new BigDecimal("250.00"), "INR", "PENDING");
        payment.setOrder(order);
        return paymentRepository.save(payment);
    }

    private static String hmac(String content) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(content.getBytes(StandardCharsets.UTF_8)));
    }

    private int salesOf(Book b) {
        return bookRepository.findById(b.getId()).orElseThrow().getTotalSales();
    }

    @Test
    void duplicateDeliveries_creditTheOrderOnce() throws Exception {
        Payment payment = pendingOrderPayment("TXN-DUP");
        String body = "{\"transactionId\":\"TXN-DUP\",\"status\":\"SUCCESS\"}";
        String sig = hmac(body);

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(post("/api/payments/webhook/mock")
                            .header("X-Webhook-Signature", sig)
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("SUCCESS"));
        }

        assertThat(salesOf(book)).isEqualTo(1);
        assertThat(orderRepository.findById(payment.getOrder().getId()).orElseThrow().getStatus()).isEqualTo("PAID");
    }

    @Test
    void concurrentDuplicateDeliveries_creditTheOrderOnce() throws Exception {
        pendingOrderPayment("TXN-RACE");
        String body = "{\"transactionId\":\"TXN-RACE\",\"status\":\"SUCCESS\"}";
        String sig = hmac(body);

        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return paymentService.handleWebhook("mock", body, sig);
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get();
        }
        pool.shutdown();

        assertThat(salesOf(book)).isEqualTo(1);
        assertThat(paymentRepository.findByTransactionId("TXN-RACE").orElseThrow().getStatus()).isEqualTo("SUCCESS");
    }

    @Test
    void lateFailedEvent_doesNotUndoSuccess() throws Exception {
        pendingOrderPayment("TXN-LATE");
        String ok = "{\"transactionId\":\"TXN-LATE\",\"status\":\"SUCCESS\"}";
        String failed = "{\"transactionId\":\"TXN-LATE\",\"status\":\"FAILED\"}";

        mockMvc.perform(post("/api/payments/webhook/mock").header("X-Webhook-Signature", hmac(ok)).content(ok))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/payments/webhook/mock").header("X-Webhook-Signature", hmac(failed)).content(failed))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCESS"));
    }

    @Test
    void failedEvent_marksPaymentAndOrderFailed_withoutCrediting() throws Exception {
        Payment payment = pendingOrderPayment("TXN-FAIL");
        String failed = "{\"transactionId\":\"TXN-FAIL\",\"status\":\"FAILED\"}";

        mockMvc.perform(post("/api/payments/webhook/mock").header("X-Webhook-Signature", hmac(failed)).content(failed))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"));

        assertThat(salesOf(book)).isZero();
        assertThat(orderRepository.findById(payment.getOrder().getId()).orElseThrow().getStatus()).isEqualTo("FAILED");
    }

    @Test
    void timestampedSignature_isAccepted_whenFresh_andRejected_whenStale() throws Exception {
        pendingOrderPayment("TXN-TS");
        String body = "{\"transactionId\":\"TXN-TS\",\"status\":\"SUCCESS\"}";

        long stale = Instant.now().minusSeconds(3600).getEpochSecond();
        mockMvc.perform(post("/api/payments/webhook/mock")
                        .header("X-Webhook-Signature", "t=" + stale + ",v1=" + hmac(stale + "." + body))
                        .content(body))
                .andExpect(status().isUnauthorized());
        assertThat(salesOf(book)).isZero();

        long fresh = Instant.now().getEpochSecond();
        mockMvc.perform(post("/api/payments/webhook/mock")
                        .header("X-Webhook-Signature", "t=" + fresh + ",v1=" + hmac(fresh + "." + body))
                        .content(body))
                .andExpect(status().isOk());
        assertThat(salesOf(book)).isEqualTo(1);
    }

    @Test
    void tamperedBody_isRejected() throws Exception {
        pendingOrderPayment("TXN-TAMPER");
        String signed = "{\"transactionId\":\"TXN-TAMPER\",\"status\":\"FAILED\"}";
        String sent = "{\"transactionId\":\"TXN-TAMPER\",\"status\":\"SUCCESS\"}";

        mockMvc.perform(post("/api/payments/webhook/mock").header("X-Webhook-Signature", hmac(signed)).content(sent))
                .andExpect(status().isUnauthorized());
        assertThat(salesOf(book)).isZero();
    }

    @Test
    void malformedPayload_is400_andUnknownTransaction_is404() throws Exception {
        String bad = "{\"status\":\"SUCCESS\"}";
        mockMvc.perform(post("/api/payments/webhook/mock").header("X-Webhook-Signature", hmac(bad)).content(bad))
                .andExpect(status().isBadRequest());
        String unknown = "{\"transactionId\":\"NOPE\"}";
        mockMvc.perform(post("/api/payments/webhook/mock").header("X-Webhook-Signature", hmac(unknown)).content(unknown))
                .andExpect(status().isNotFound());
    }

    @Test
    void mockCheckout_paysImmediately_recordsVendorCommission_andCountsSale() throws Exception {
        AppUser vendor = createUser("shop@example.com", "ROLE_VENDOR");
        VendorProfile profile = vendorProfileRepository.save(new VendorProfile(vendor, "Shop", "bio"));
        Book paid = createOwnedBook("Checkout Book", vendor, new BigDecimal("100.00"));
        paid.setVendorProfile(profile);
        bookRepository.save(paid);
        AppUser buyer = createUser("reader@example.com", "ROLE_USER");

        mockMvc.perform(post("/api/payments/checkout")
                        .header("Authorization", "Bearer " + tokenFor(buyer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bookIds\":[" + paid.getId() + "," + paid.getId() + "],\"paymentGateway\":\"MOCK\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("SUCCESS"))
                .andExpect(jsonPath("$.data.amount").value(100.00));

        assertThat(salesOf(paid)).isEqualTo(1);
        assertThat(commissionRepository.count()).isEqualTo(1);
    }

    @Test
    void checkout_ofUnpublishedBook_is404() throws Exception {
        Book draft = createBook("Draft", "Technology", false);
        AppUser buyer = createUser("reader2@example.com", "ROLE_USER");

        mockMvc.perform(post("/api/payments/checkout")
                        .header("Authorization", "Bearer " + tokenFor(buyer))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bookIds\":[" + draft.getId() + "],\"paymentGateway\":\"MOCK\"}"))
                .andExpect(status().isNotFound());
    }
}
