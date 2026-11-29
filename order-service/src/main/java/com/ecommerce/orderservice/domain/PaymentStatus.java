package com.ecommerce.orderservice.domain;

/**
 * Payment outcome as reported by payment-service.
 *
 * <p>Duplicated on purpose (no shared module between services). Must stay a superset of the values
 * payment-service can return, otherwise deserialization of its response fails.
 */
public enum PaymentStatus {
    /** Outcome unknown yet; the charge may or may not have happened. */
    PENDING,
    /** Money was taken. */
    SUCCESS,
    /** Provider explicitly declined; no money was taken. */
    FAILED,
    /** Money was taken and later returned. */
    REFUNDED,
    /**
     * Recovery closed the payment's key before any charge was recorded: final, no money was taken,
     * and a payment request still in flight under the key will not be charged.
     */
    ABANDONED
}
