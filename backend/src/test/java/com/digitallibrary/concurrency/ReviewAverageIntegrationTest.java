package com.digitallibrary.concurrency;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.dto.CreateReviewRequest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.digitallibrary.service.LibraryEngagementService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * books.average_rating is recalculated after each review change. These tests check it
 * stays equal to the real average when two readers review the same book at the same time,
 * and when the last review is removed.
 */
class ReviewAverageIntegrationTest extends BaseIntegrationTest {

    @Autowired private LibraryEngagementService engagementService;
    @Autowired private PlatformTransactionManager transactionManager;

    /**
     * Reader A's review is written but not committed yet when reader B reviews the same
     * book. B must wait for A and then include A's rating; otherwise B computes the
     * average without A's review and overwrites the correct value after A commits.
     */
    @Test
    void secondReviewerWaitsForTheFirst_soBothRatingsAreInTheAverage() throws Exception {
        Book book = createBook("Popular Book", "Technology", true);
        createUser("avg-a@example.com", "ROLE_USER");
        createUser("avg-b@example.com", "ROLE_USER");
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        CountDownLatch firstReviewWritten = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = pool.submit(() -> transaction.executeWithoutResult(status -> {
                engagementService.addReview("avg-a@example.com", book.getId(), review(5));
                firstReviewWritten.countDown();
                awaitQuietly(releaseFirst); // keep A's transaction open
            }));
            assertThat(firstReviewWritten.await(10, TimeUnit.SECONDS)).isTrue();

            Future<?> second = pool.submit(() ->
                    engagementService.addReview("avg-b@example.com", book.getId(), review(1)));
            Thread.sleep(500); // let B run as far as it can while A is still open
            releaseFirst.countDown();

            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        // (5 + 1) / 2 = 3.00
        assertThat(averageOf(book)).isEqualByComparingTo("3.00");
    }

    @Test
    void deletingTheLastReview_resetsTheAverageToZero() throws Exception {
        Book book = createBook("Briefly Reviewed", "Technology", true);
        AppUser reader = createUser("avg-delete@example.com", "ROLE_USER");
        String token = "Bearer " + tokenFor(reader);
        postReview(token, book, 4);
        assertThat(averageOf(book)).isEqualByComparingTo("4.00");

        Long reviewId = reviewRepository.findByUserIdAndBookId(reader.getId(), book.getId()).orElseThrow().getId();
        int status = mockMvc.perform(delete("/api/reviews/" + reviewId).header("Authorization", token))
                .andReturn().getResponse().getStatus();

        assertThat(status).isEqualTo(200);
        assertThat(averageOf(book)).isEqualByComparingTo("0.00");
    }

    private static CreateReviewRequest review(int rating) {
        CreateReviewRequest request = new CreateReviewRequest();
        request.setRating(rating);
        request.setComment("ok");
        return request;
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private int postReview(String token, Book book, int rating) throws Exception {
        return mockMvc.perform(post("/api/books/" + book.getId() + "/reviews")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rating\":" + rating + ",\"comment\":\"ok\"}"))
                .andReturn().getResponse().getStatus();
    }

    private BigDecimal averageOf(Book book) {
        return jdbcTemplate.queryForObject("SELECT average_rating FROM books WHERE id = ?", BigDecimal.class, book.getId());
    }
}
