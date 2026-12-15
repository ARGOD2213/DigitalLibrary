package com.digitallibrary.concurrency;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.entity.Book;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Lost-update check for the book counters. Request A loads a book, request B
 * increments view_count atomically and commits, then A saves an unrelated change
 * (average rating). With @DynamicUpdate on Book, A's UPDATE touches only
 * average_rating, so B's increment survives.
 */
class BookCounterLostUpdateIntegrationTest extends BaseIntegrationTest {

    @Autowired private PlatformTransactionManager transactionManager;

    @Test
    void savingAnotherFieldOfAStaleBook_doesNotOverwriteConcurrentCounterIncrements() {
        Book book = createBook("Counter Book", "Technology", true);
        Long bookId = book.getId();

        TransactionTemplate requestA = new TransactionTemplate(transactionManager);
        TransactionTemplate requestB = new TransactionTemplate(transactionManager);
        requestB.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        requestA.executeWithoutResult(status -> {
            Book staleCopy = bookRepository.findById(bookId).orElseThrow();   // view_count = 0 here

            // Another request counts five views and commits while A is still running.
            requestB.executeWithoutResult(inner -> {
                for (int i = 0; i < 5; i++) {
                    bookRepository.incrementViewCount(bookId);
                }
            });

            staleCopy.setAverageRating(new BigDecimal("4.50"));
            bookRepository.save(staleCopy);
        });

        Integer viewCount = jdbcTemplate.queryForObject(
                "SELECT view_count FROM books WHERE id = ?", Integer.class, bookId);
        assertThat(viewCount).isEqualTo(5);
    }

    /** Also proves a plain reader (ROLE_USER) may save progress; the URL rules used to answer 403. */
    @Test
    void firstReadingProgress_countsAView_atomically() throws Exception {
        Book book = createBook("Progress Book", "Technology", true);
        String token = "Bearer " + tokenFor(createUser("progress@example.com", "ROLE_USER"));

        mockMvc.perform(post("/api/books/" + book.getId() + "/progress")
                        .param("lastPage", "3").param("progress", "10.5")
                        .header("Authorization", token))
                .andExpect(status().isOk());

        Integer viewCount = jdbcTemplate.queryForObject(
                "SELECT view_count FROM books WHERE id = ?", Integer.class, book.getId());
        assertThat(viewCount).isEqualTo(1);
    }
}
