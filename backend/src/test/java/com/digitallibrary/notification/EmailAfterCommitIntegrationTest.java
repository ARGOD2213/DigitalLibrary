package com.digitallibrary.notification;

import com.digitallibrary.BaseIntegrationTest;
import com.digitallibrary.dto.CheckoutRequest;
import com.digitallibrary.entity.AppUser;
import com.digitallibrary.entity.Book;
import com.digitallibrary.service.AwsNotificationService;
import com.digitallibrary.service.PaymentService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Proves that emails go out only after the database transaction commits.
 * The real checkout (MOCK gateway, which sends a receipt) runs inside an outer
 * transaction that the test either commits or rolls back.
 */
class EmailAfterCommitIntegrationTest extends BaseIntegrationTest {

    @MockitoBean
    private AwsNotificationService notificationService;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Test
    void checkoutRolledBack_sendsNoEmail() {
        AppUser buyer = createUser("mail-rollback@example.com", "ROLE_USER");
        Book book = createOwnedBook("Rollback Book", createUser("mail-owner1@example.com", "ROLE_VENDOR"),
                new BigDecimal("30.00"));

        transactionTemplate.executeWithoutResult(status -> {
            paymentService.initiateCheckout(buyer.getEmail(), checkoutOf(book), null);
            status.setRollbackOnly();   // the commit "fails": everything is undone
        });

        verify(notificationService, never()).sendEmail(anyString(), anyString(), anyString());
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payments", Integer.class)).isZero();
    }

    @Test
    void checkoutCommitted_sendsExactlyOneEmail() {
        AppUser buyer = createUser("mail-commit@example.com", "ROLE_USER");
        Book book = createOwnedBook("Commit Book", createUser("mail-owner2@example.com", "ROLE_VENDOR"),
                new BigDecimal("30.00"));

        transactionTemplate.executeWithoutResult(status ->
                paymentService.initiateCheckout(buyer.getEmail(), checkoutOf(book), null));

        verify(notificationService, times(1))
                .sendEmail(eq("mail-commit@example.com"), eq("Payment Confirmation - Digital Library"), anyString());
    }

    @Test
    void emailFailureAfterCommit_doesNotFailTheRequest() {
        AppUser buyer = createUser("mail-fail@example.com", "ROLE_USER");
        Book book = createOwnedBook("Mail Down Book", createUser("mail-owner3@example.com", "ROLE_VENDOR"),
                new BigDecimal("30.00"));
        doThrow(new RuntimeException("SES down"))
                .when(notificationService).sendEmail(anyString(), anyString(), anyString());

        // No outer transaction here: initiateCheckout's own @Transactional commits.
        paymentService.initiateCheckout(buyer.getEmail(), checkoutOf(book), null);

        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM payments", Integer.class)).isEqualTo(1);
    }

    private CheckoutRequest checkoutOf(Book book) {
        CheckoutRequest request = new CheckoutRequest();
        request.setBookIds(List.of(book.getId()));
        request.setPaymentGateway("MOCK");
        return request;
    }
}
