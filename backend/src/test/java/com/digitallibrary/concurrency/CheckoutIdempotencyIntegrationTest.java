package com.digitallibrary.concurrency;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Checkout with an Idempotency-Key header: a retried or double-clicked "Buy" with the
 * same key returns the first payment instead of charging again. Without a key, the
 * server-side fallback does the same for the same cart within 60 seconds.
 */
class CheckoutIdempotencyIntegrationTest extends BaseIntegrationTest {

    @Test
    void sameKeyTwice_createsOneOrder_andReturnsTheSamePayment() throws Exception {
        AppUser buyer = createUser("idem-buyer@example.com", "ROLE_USER");
        Book book = createOwnedBook("Idempotent Book", createUser("idem-owner@example.com", "ROLE_VENDOR"),
                new BigDecimal("50.00"));
        String token = "Bearer " + tokenFor(buyer);

        String first = checkout(token, book, "buy-123").getResponse().getContentAsString();
        String second = checkout(token, book, "buy-123").getResponse().getContentAsString();

        assertThat(transactionIdOf(second)).isEqualTo(transactionIdOf(first));
        assertThat(count("orders")).isEqualTo(1);
        assertThat(count("payments")).isEqualTo(1);
        assertThat(salesOf(book)).isEqualTo(1);
    }

    @Test
    void withoutKey_orWithDifferentKeys_eachCheckoutIsANewOrder() throws Exception {
        AppUser buyer = createUser("idem-many@example.com", "ROLE_USER");
        Book book = createOwnedBook("Many Orders Book", createUser("idem-owner2@example.com", "ROLE_VENDOR"),
                new BigDecimal("20.00"));
        String token = "Bearer " + tokenFor(buyer);

        checkout(token, book, null);
        checkout(token, book, "key-a");
        checkout(token, book, "key-b");

        assertThat(count("payments")).isEqualTo(3);
    }

    @Test
    void theSameKeyFromTwoUsers_doesNotCollide() throws Exception {
        Book book = createOwnedBook("Shared Key Book", createUser("idem-owner3@example.com", "ROLE_VENDOR"),
                new BigDecimal("10.00"));
        String tokenA = "Bearer " + tokenFor(createUser("idem-a@example.com", "ROLE_USER"));
        String tokenB = "Bearer " + tokenFor(createUser("idem-b@example.com", "ROLE_USER"));

        assertThat(checkout(tokenA, book, "same-key").getResponse().getStatus()).isEqualTo(201);
        assertThat(checkout(tokenB, book, "same-key").getResponse().getStatus()).isEqualTo(201);
        assertThat(count("payments")).isEqualTo(2);
    }

    @Test
    void parallelDoubleClicksWithOneKey_chargeOnce() throws Exception {
        AppUser buyer = createUser("idem-race@example.com", "ROLE_USER");
        Book book = createOwnedBook("Race Checkout Book", createUser("idem-owner4@example.com", "ROLE_VENDOR"),
                new BigDecimal("75.00"));
        String token = "Bearer " + tokenFor(buyer);

        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startSignal = new CountDownLatch(1);
        List<Integer> statuses = new ArrayList<>();
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    startSignal.await();
                    return checkout(token, book, "double-click").getResponse().getStatus();
                }));
            }
            startSignal.countDown();
            for (Future<Integer> future : futures) {
                statuses.add(future.get());
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(statuses).allMatch(status -> status == 201 || status == 409);
        assertThat(count("payments")).isEqualTo(1);
        assertThat(count("orders")).isEqualTo(1);
        assertThat(salesOf(book)).isEqualTo(1);
    }

    @Test
    void withoutKey_sameCartTwice_returnsTheFirstPayment() throws Exception {
        AppUser buyer = createUser("nokey-twice@example.com", "ROLE_USER");
        Book book = createOwnedBook("No Key Book", createUser("nokey-owner1@example.com", "ROLE_VENDOR"),
                new BigDecimal("40.00"));
        String token = "Bearer " + tokenFor(buyer);

        String first = checkout(token, book, null).getResponse().getContentAsString();
        String second = checkout(token, book, null).getResponse().getContentAsString();

        assertThat(transactionIdOf(second)).isEqualTo(transactionIdOf(first));
        assertThat(count("orders")).isEqualTo(1);
        assertThat(salesOf(book)).isEqualTo(1);
    }

    @Test
    void withoutKey_parallelDoubleSubmit_createsOneOrder() throws Exception {
        AppUser buyer = createUser("nokey-race@example.com", "ROLE_USER");
        Book book = createOwnedBook("No Key Race Book", createUser("nokey-owner2@example.com", "ROLE_VENDOR"),
                new BigDecimal("75.00"));
        String token = "Bearer " + tokenFor(buyer);

        int threads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startSignal = new CountDownLatch(1);
        List<String> bodies = new ArrayList<>();
        try {
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    startSignal.await();
                    return checkout(token, book, null);
                }));
            }
            startSignal.countDown();
            for (Future<MvcResult> future : futures) {
                MvcResult result = future.get();
                assertThat(result.getResponse().getStatus()).isEqualTo(201);
                bodies.add(result.getResponse().getContentAsString());
            }
        } finally {
            pool.shutdownNow();
        }

        // The user-row lock makes the requests run one after another: the first creates the
        // order, every later one finds it and returns the same payment.
        String firstTransaction = transactionIdOf(bodies.get(0));
        assertThat(bodies).allMatch(body -> transactionIdOf(body).equals(firstTransaction));
        assertThat(count("orders")).isEqualTo(1);
        assertThat(count("payments")).isEqualTo(1);
        assertThat(salesOf(book)).isEqualTo(1);
    }

    @Test
    void withoutKey_differentCart_orAfterTheWindow_orAfterAFailure_isANewOrder() throws Exception {
        AppUser buyer = createUser("nokey-new@example.com", "ROLE_USER");
        AppUser owner = createUser("nokey-owner3@example.com", "ROLE_VENDOR");
        Book bookA = createOwnedBook("Cart A", owner, new BigDecimal("10.00"));
        Book bookB = createOwnedBook("Cart B", owner, new BigDecimal("12.00"));
        String token = "Bearer " + tokenFor(buyer);

        checkout(token, bookA, null);
        checkout(token, bookB, null);                       // different cart
        assertThat(count("payments")).isEqualTo(2);

        jdbcTemplate.update("UPDATE payments SET created_at = created_at - INTERVAL '2 minutes'");
        checkout(token, bookA, null);                       // same cart, but outside the 60 s window
        assertThat(count("payments")).isEqualTo(3);

        jdbcTemplate.update("UPDATE payments SET status = 'FAILED'");
        checkout(token, bookA, null);                       // the earlier attempt failed: buying again is allowed
        assertThat(count("payments")).isEqualTo(4);
    }

    @Test
    void tooLongKey_isRejected() throws Exception {
        AppUser buyer = createUser("idem-long@example.com", "ROLE_USER");
        Book book = createOwnedBook("Long Key Book", createUser("idem-owner5@example.com", "ROLE_VENDOR"),
                new BigDecimal("5.00"));

        int status = checkout("Bearer " + tokenFor(buyer), book, "k".repeat(101)).getResponse().getStatus();

        assertThat(status).isEqualTo(400);
        assertThat(count("payments")).isZero();
    }

    private MvcResult checkout(String token, Book book, String idempotencyKey) throws Exception {
        var request = post("/api/payments/checkout")
                .header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"bookIds\":[" + book.getId() + "],\"paymentGateway\":\"MOCK\"}");
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        return mockMvc.perform(request).andReturn();
    }

    private String transactionIdOf(String json) {
        int start = json.indexOf("\"transactionId\":\"") + "\"transactionId\":\"".length();
        return json.substring(start, json.indexOf('"', start));
    }

    private int count(String table) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private int salesOf(Book book) {
        return jdbcTemplate.queryForObject("SELECT total_sales FROM books WHERE id = ?", Integer.class, book.getId());
    }
}
