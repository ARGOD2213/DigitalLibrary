package com.digitallibrary.notification;

import com.digitallibrary.service.AwsNotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Sends the emails that services asked for with {@link EmailRequestedEvent}.
 *
 * <p>Why AFTER_COMMIT: an email cannot be taken back. If it were sent inside the
 * transaction and the commit then failed, the user would get a receipt for an order
 * that does not exist. Spring holds the event until the commit succeeds; on rollback
 * the event is simply dropped.
 *
 * <p>fallbackExecution = true: if an event is published with no transaction running
 * (for example from a test or a future non-transactional caller), it is sent at once
 * instead of being silently lost.
 */
@Component
public class EmailAfterCommitListener {

    private static final Logger log = LoggerFactory.getLogger(EmailAfterCommitListener.class);

    private final AwsNotificationService notificationService;

    public EmailAfterCommitListener(AwsNotificationService notificationService) {
        this.notificationService = notificationService;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void sendEmail(EmailRequestedEvent event) {
        try {
            notificationService.sendEmail(event.toEmail(), event.subject(), event.body());
        } catch (RuntimeException e) {
            // The data is already committed at this point. A mail failure must not turn a
            // successful request into an error response, so it is only logged.
            log.error("Email to {} with subject '{}' could not be sent", event.toEmail(), event.subject(), e);
        }
    }
}
