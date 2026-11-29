package com.ecommerce.paymentservice.domain;

public enum PaymentStatus {
    PENDING,
    SUCCESS,
    REFUNDED,
    FAILED,
    /**
     * Tombstone: the caller gave up on this idempotency key before any charge was recorded under
     * it. Final, and no money was taken; a payment request arriving later under the same key gets
     * this answer instead of being charged.
     */
    ABANDONED
}
