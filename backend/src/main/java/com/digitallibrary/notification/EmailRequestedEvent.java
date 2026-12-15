package com.digitallibrary.notification;

/**
 * "Please send this email" - published by services instead of calling SES directly.
 *
 * <p>Services publish it inside their @Transactional method. {@link EmailAfterCommitListener}
 * only sends it once that transaction has committed, so a rolled-back order, approval or
 * subscription never produces an email.
 */
public record EmailRequestedEvent(String toEmail, String subject, String body) {
}
