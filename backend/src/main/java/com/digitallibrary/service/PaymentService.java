package com.digitallibrary.service;

import com.digitallibrary.dto.CheckoutRequest;
import com.digitallibrary.dto.PageResponse;
import com.digitallibrary.dto.PaymentResponse;

public interface PaymentService {
    /**
     * @param idempotencyKey optional client key; a repeated key returns the first payment
     *                       instead of creating a new order
     */
    PaymentResponse initiateCheckout(String userEmail, CheckoutRequest request, String idempotencyKey);
    PaymentResponse handleWebhook(String gateway, String payload, String signature);
    PageResponse<PaymentResponse> getUserPayments(String userEmail, int page, int size);
}
