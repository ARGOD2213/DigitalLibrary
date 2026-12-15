package com.digitallibrary.concurrency;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.digitallibrary.entity.Review;
import com.digitallibrary.entity.SubscriptionPlan;
import com.digitallibrary.entity.UserSubscription;
import com.digitallibrary.repository.SubscriptionPlanRepository;
import com.digitallibrary.repository.UserSubscriptionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Proves the V3/V4 database constraints: even when requests race past the service's
 * "already exists?" check, the database keeps exactly one row and the losers get
 * 409 Conflict, never 500.
 */
class DuplicateProtectionIntegrationTest extends BaseIntegrationTest {

    private static final int PARALLEL_REQUESTS = 6;

    @Autowired private SubscriptionPlanRepository planRepository;
    @Autowired private UserSubscriptionRepository userSubscriptionRepository;

    @Test
    void database_rejectsASecondReviewForTheSameUserAndBook() {
        AppUser user = createUser("dup-review@example.com", "ROLE_USER");
        Book book = createBook("Unique Review Book", "Technology", true);
        reviewRepository.saveAndFlush(new Review(user, book, 4, "first"));

        assertThatThrownBy(() -> reviewRepository.saveAndFlush(new Review(user, book, 5, "second")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void database_rejectsASecondActiveSubscriptionForTheSameUser() {
        AppUser user = createUser("dup-sub@example.com", "ROLE_USER");
        SubscriptionPlan plan = planRepository.save(
                new SubscriptionPlan("Monthly", "MONTHLY", new BigDecimal("199"), 30, 10));
        LocalDateTime now = LocalDateTime.now();
        UserSubscription first = new UserSubscription(user, plan, now, now.plusDays(30));
        first.setStatus("ACTIVE");
        userSubscriptionRepository.saveAndFlush(first);

        UserSubscription second = new UserSubscription(user, plan, now, now.plusDays(30));
        second.setStatus("ACTIVE");
        assertThatThrownBy(() -> userSubscriptionRepository.saveAndFlush(second))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void parallelReviewPosts_leaveExactlyOneReview_andNoServerErrors() throws Exception {
        AppUser user = createUser("race-review@example.com", "ROLE_USER");
        Book book = createBook("Race Review Book", "Technology", true);
        String token = "Bearer " + tokenFor(user);

        List<Integer> statuses = runInParallel(() -> mockMvc.perform(post("/api/books/" + book.getId() + "/reviews")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rating\":5,\"comment\":\"double click\"}"))
                .andReturn().getResponse().getStatus());

        assertThat(statuses).allMatch(status -> status == 201 || status == 409);
        assertThat(reviewRepository.findAll()).hasSize(1);
    }

    @Test
    void parallelSubscribeCalls_leaveExactlyOneActiveSubscription() throws Exception {
        AppUser user = createUser("race-sub@example.com", "ROLE_USER");
        SubscriptionPlan plan = planRepository.save(
                new SubscriptionPlan("Monthly", "MONTHLY", new BigDecimal("199"), 30, 10));
        String token = "Bearer " + tokenFor(user);

        List<Integer> statuses = runInParallel(() -> mockMvc.perform(post("/api/subscriptions/subscribe/" + plan.getId())
                        .header("Authorization", token))
                .andReturn().getResponse().getStatus());

        assertThat(statuses).allMatch(status -> status == 201 || status == 409);
        long activeCount = 0;
        for (UserSubscription subscription : userSubscriptionRepository.findAll()) {
            if ("ACTIVE".equals(subscription.getStatus())) {
                activeCount++;
            }
        }
        assertThat(activeCount).isEqualTo(1);
    }

    @Test
    void resubscribing_cancelsTheOldSubscription_insteadOfHittingTheUniqueIndex() throws Exception {
        AppUser user = createUser("resub@example.com", "ROLE_USER");
        SubscriptionPlan plan = planRepository.save(
                new SubscriptionPlan("Monthly", "MONTHLY", new BigDecimal("199"), 30, 10));
        String token = "Bearer " + tokenFor(user);

        for (int i = 0; i < 2; i++) {
            int status = mockMvc.perform(post("/api/subscriptions/subscribe/" + plan.getId())
                    .header("Authorization", token)).andReturn().getResponse().getStatus();
            assertThat(status).isEqualTo(201);
        }
        assertThat(userSubscriptionRepository.findByUserIdOrderByCreatedAtDesc(user.getId()))
                .extracting(UserSubscription::getStatus)
                .containsExactlyInAnyOrder("ACTIVE", "CANCELLED");
    }

    @Test
    void database_rejectsASecondBookWithTheSameIsbn_butAllowsBooksWithoutIsbn() {
        Book first = new Book("ISBN Book One", "Author", "Technology", "978-0-00-000001-1", 1);
        bookRepository.saveAndFlush(first);

        Book sameIsbn = new Book("ISBN Book Two", "Author", "Technology", "978-0-00-000001-1", 1);
        assertThatThrownBy(() -> bookRepository.saveAndFlush(sameIsbn))
                .isInstanceOf(DataIntegrityViolationException.class);

        bookRepository.saveAndFlush(new Book("No ISBN A", "Author", "Technology", null, 1));
        bookRepository.saveAndFlush(new Book("No ISBN B", "Author", "Technology", null, 1));
        bookRepository.saveAndFlush(new Book("Blank ISBN A", "Author", "Technology", "", 1));
        bookRepository.saveAndFlush(new Book("Blank ISBN B", "Author", "Technology", "", 1));
    }

    @Test
    void parallelBookCreatesWithTheSameIsbn_leaveExactlyOneBook() throws Exception {
        AppUser admin = createUser("race-isbn@example.com", "ROLE_ADMIN");
        String token = "Bearer " + tokenFor(admin);
        String body = "{\"title\":\"Race ISBN\",\"author\":\"A. Writer\",\"category\":\"Technology\","
                + "\"isbn\":\"978-0-00-000002-2\",\"availableCopies\":1,\"free\":true,\"published\":true}";

        List<Integer> statuses = runInParallel(() -> mockMvc.perform(post("/api/books")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn().getResponse().getStatus());

        assertThat(statuses).allMatch(status -> status == 201 || status == 409);
        assertThat(statuses).contains(201);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM books WHERE isbn = '978-0-00-000002-2'", Integer.class)).isEqualTo(1);
    }

    /** Starts all requests at the same instant (a latch) and returns their HTTP statuses. */
    private List<Integer> runInParallel(Callable<Integer> request) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(PARALLEL_REQUESTS);
        CountDownLatch startSignal = new CountDownLatch(1);
        try {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < PARALLEL_REQUESTS; i++) {
                futures.add(pool.submit(() -> {
                    startSignal.await();
                    return request.call();
                }));
            }
            startSignal.countDown();

            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get());
            }
            return statuses;
        } finally {
            pool.shutdownNow();
        }
    }
}
