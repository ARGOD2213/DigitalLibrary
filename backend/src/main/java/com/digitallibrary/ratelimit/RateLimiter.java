package com.digitallibrary.ratelimit;

/** Decides whether one more request for {@code key} fits in the current window. */
public interface RateLimiter {

    Decision tryAcquire(String key, int limitPerMinute);

    /**
     * @param allowed       whether the request may proceed
     * @param remaining     requests left in the current window (best effort)
     * @param retryAfterSec seconds until the window resets (when rejected)
     * @param backend       which store made the decision: "redis" or "local"
     */
    record Decision(boolean allowed, long remaining, long retryAfterSec, String backend) {}
}
