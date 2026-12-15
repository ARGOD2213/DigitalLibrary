package com.digitallibrary.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Caps the "size" query parameter of every list endpoint (books, reviews, orders, audit logs...).
 *
 * <p>Why: without a cap, GET /api/books?size=1000000 makes one request load the whole table
 * into memory and return it, which is an easy way to slow down or crash the server.
 *
 * <p>The controllers take page/size as plain @RequestParam ints (not a Pageable), so
 * spring.data.web.pageable.max-page-size would not apply to them. Checking here keeps the rule
 * in one place. An IllegalArgumentException is mapped to 400 by GlobalExceptionHandler.
 */
@Component
public class PageSizeLimitInterceptor implements HandlerInterceptor {

    private final int maxPageSize;

    public PageSizeLimitInterceptor(@Value("${app.pagination.max-page-size:100}") int maxPageSize) {
        this.maxPageSize = maxPageSize;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String sizeParam = request.getParameter("size");
        if (sizeParam == null) {
            return true; // the endpoint's own default size is used
        }

        int size;
        try {
            size = Integer.parseInt(sizeParam.trim());
        } catch (NumberFormatException notANumber) {
            throw new IllegalArgumentException("Page size must be a number");
        }

        if (size < 1 || size > maxPageSize) {
            throw new IllegalArgumentException("Page size must be between 1 and " + maxPageSize);
        }
        return true;
    }
}
