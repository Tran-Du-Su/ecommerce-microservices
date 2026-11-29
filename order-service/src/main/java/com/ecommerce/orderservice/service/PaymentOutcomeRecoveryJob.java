package com.ecommerce.orderservice.service;

import java.time.Duration;
import java.time.Instant;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.ecommerce.orderservice.client.InventoryServiceGateway;
import com.ecommerce.orderservice.client.PaymentServiceGateway;
import com.ecommerce.orderservice.domain.OrderStatus;
import com.ecommerce.orderservice.domain.SagaStep;
import com.ecommerce.orderservice.dto.PaymentResponse;
import com.ecommerce.orderservice.entity.Order;
import com.ecommerce.orderservice.repository.OrderRepository;

import lombok.extern.slf4j.Slf4j;

/**
 * Finishes orders left {@code PENDING} after the payment request may have gone out (the payment
 * timed out, or the service died around the call). Unlike {@link OrderRecoveryJob}, it cannot
 * guess: the customer may have paid, so it asks payment-service for the outcome under the order's
 * idempotency key and applies that, exactly as the request would have. If nothing is recorded
 * yet, payment-service closes the key ({@code ABANDONED}) in the same call, so the payment request
 * cannot arrive later and charge for an order this job has cancelled.
 *
 * <p>The request may still be applying the same outcome. Both sides then do the same thing
 * (release is idempotent per order), and the order's version lets only one of the saves through.
 */
@Slf4j
@Component
public class PaymentOutcomeRecoveryJob {

    private final OrderRepository orderRepository;
    private final PaymentServiceGateway paymentGateway;
    private final InventoryServiceGateway inventoryGateway;
    private final Duration stuckAfter;

    public PaymentOutcomeRecoveryJob(OrderRepository orderRepository, PaymentServiceGateway paymentGateway,
            InventoryServiceGateway inventoryGateway,
            @Value("${order.recovery.stuck-after:PT1M}") Duration stuckAfter) {
        this.orderRepository = orderRepository;
        this.paymentGateway = paymentGateway;
        this.inventoryGateway = inventoryGateway;
        this.stuckAfter = stuckAfter;
    }

    @Scheduled(fixedDelayString = "${order.recovery.interval:PT30S}",
            initialDelayString = "${order.recovery.interval:PT30S}")
    public void recoverOrdersStuckAfterPaymentRequest() {
        Instant cutoff = Instant.now().minus(stuckAfter);
        for (Order order : orderRepository.findMaybeCharged(OrderStatus.PENDING, SagaStep.PAYMENT_REQUESTED, cutoff)) {
            try {
                recover(order);
            } catch (ObjectOptimisticLockingFailureException e) {
                // The request applied the outcome first: nothing left to do
                log.info("Order {} changed while recovering it, left to its request", order.getId());
            } catch (RuntimeException e) {
                // Outcome still unknown (payment-service down...): asking again later is always safe
                log.warn("Could not recover order {}, will retry on the next run", order.getId(), e);
            }
        }
    }

    private void recover(Order order) {
        // Closes the key if no payment is recorded under it (a payment request may still be in
        // flight, and "nothing yet" is not "never"); otherwise answers the recorded payment
        PaymentResponse payment = paymentGateway.abandon(order.paymentIdempotencyKey(), order.getId());
        switch (payment.status()) {
            case SUCCESS -> {
                order.confirm();
                orderRepository.save(order);
                log.info("Recovered order {}: payment succeeded, order confirmed", order.getId());
            }
            // Both mean no money was taken, and none can be any more: give the stock back
            case FAILED, ABANDONED -> {
                releaseAndCancel(order);
                log.info("Recovered order {}: payment {}, stock released, order cancelled", order.getId(),
                        payment.status());
            }
            // payment-service does not know yet either (its provider has not answered): ask again
            case PENDING -> log.info("Order {}: payment still pending, asking again on the next run", order.getId());
            // No refund flow exists, so a refunded payment for an unfinished order is a bug: surface it
            case REFUNDED -> throw new IllegalStateException("Unexpected REFUNDED payment for order " + order.getId());
        }
    }

    /** Release before cancel, as in the request: a failed release leaves the order to the next run. */
    private void releaseAndCancel(Order order) {
        inventoryGateway.releaseStock(order.getId()).join();
        order.cancel();
        orderRepository.save(order);
    }
}
