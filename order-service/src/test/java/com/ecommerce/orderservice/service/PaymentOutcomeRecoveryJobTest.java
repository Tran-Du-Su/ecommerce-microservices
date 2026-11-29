package com.ecommerce.orderservice.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import com.ecommerce.orderservice.client.InventoryServiceGateway;
import com.ecommerce.orderservice.client.PaymentServiceGateway;
import com.ecommerce.orderservice.domain.OrderStatus;
import com.ecommerce.orderservice.domain.PaymentStatus;
import com.ecommerce.orderservice.domain.SagaStep;
import com.ecommerce.orderservice.dto.PaymentResponse;
import com.ecommerce.orderservice.entity.Order;
import com.ecommerce.orderservice.exception.ServiceUnavailableException;
import com.ecommerce.orderservice.repository.OrderRepository;

/**
 * Decisions of the payment-outcome job, with mocks. That a late payment request is refused once
 * the key is abandoned is payment-service's guarantee, tested there on a real database
 * ({@code PaymentAbandonTest}).
 */
@ExtendWith(MockitoExtension.class)
class PaymentOutcomeRecoveryJobTest {

    private static final Duration STUCK_AFTER = Duration.ofMinutes(1);

    @Mock
    private OrderRepository orderRepository;
    @Mock
    private PaymentServiceGateway paymentGateway;
    @Mock
    private InventoryServiceGateway inventoryGateway;

    private PaymentOutcomeRecoveryJob job;

    /** Releases and saves in call order, each save as the status it wrote at that moment. */
    private final List<String> timeline = new ArrayList<>();

    @BeforeEach
    void setUp() {
        job = new PaymentOutcomeRecoveryJob(orderRepository, paymentGateway, inventoryGateway, STUCK_AFTER);
    }

    @Test
    void recover_shouldAbandonUnderTheOrdersOwnKey() {
        stubFind(stuckOrder(232L));
        stubPayment(232L, PaymentStatus.PENDING);

        job.recoverOrdersStuckAfterPaymentRequest();

        // The key the request charged under; any other value would close a key nobody uses
        verify(paymentGateway).abandon("order-232", 232L);
    }

    /** The order-232 case: nothing was recorded, the key is now closed, so nothing can be charged. */
    @Test
    void recover_shouldReleaseThenCancel_whenPaymentAbandoned() {
        stubFind(stuckOrder(232L));
        stubPayment(232L, PaymentStatus.ABANDONED);
        recordRelease(232L);
        recordSaves();

        job.recoverOrdersStuckAfterPaymentRequest();

        assertThat(timeline).containsExactly("release 232", "save CANCELLED");
    }

    @Test
    void recover_shouldReleaseThenCancel_whenPaymentFailed() {
        stubFind(stuckOrder(232L));
        stubPayment(232L, PaymentStatus.FAILED);
        recordRelease(232L);
        recordSaves();

        job.recoverOrdersStuckAfterPaymentRequest();

        assertThat(timeline).containsExactly("release 232", "save CANCELLED");
    }

    /** The customer paid: the order must be confirmed and keep its stock. */
    @Test
    void recover_shouldConfirmWithoutReleasing_whenPaymentSucceeded() {
        stubFind(stuckOrder(232L));
        stubPayment(232L, PaymentStatus.SUCCESS);
        recordSaves();

        job.recoverOrdersStuckAfterPaymentRequest();

        assertThat(timeline).containsExactly("save CONFIRMED");
        verify(inventoryGateway, never()).releaseStock(anyLong());
    }

    /** payment-service does not know either: change nothing, ask again on the next run. */
    @Test
    void recover_shouldLeaveOrderUntouched_whenPaymentStillPending() {
        Order order = stuckOrder(232L);
        stubFind(order);
        stubPayment(232L, PaymentStatus.PENDING);

        job.recoverOrdersStuckAfterPaymentRequest();

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING);
        verify(orderRepository, never()).save(any());
        verify(inventoryGateway, never()).releaseStock(anyLong());
    }

    /** A failed release leaves the order PENDING for the next run, never cancelled with stock held. */
    @Test
    void recover_shouldKeepOrderPending_andRecoverTheOthers_whenOneReleaseFails() {
        Order failing = stuckOrder(232L);
        Order healthy = stuckOrder(233L);
        stubFind(failing, healthy);
        stubPayment(232L, PaymentStatus.ABANDONED);
        stubPayment(233L, PaymentStatus.ABANDONED);
        when(inventoryGateway.releaseStock(232L)).thenReturn(
                CompletableFuture.failedFuture(new ServiceUnavailableException("inventory-service", null)));
        when(inventoryGateway.releaseStock(233L)).thenReturn(CompletableFuture.completedFuture(null));

        job.recoverOrdersStuckAfterPaymentRequest();

        assertThat(failing.getStatus()).isEqualTo(OrderStatus.PENDING);
        assertThat(healthy.getStatus()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void recover_shouldAskOnlyAboutOldPendingOrders_atPaymentRequested() {
        when(orderRepository.findMaybeCharged(any(), any(), any())).thenReturn(List.of());

        Instant before = Instant.now();
        job.recoverOrdersStuckAfterPaymentRequest();
        Instant after = Instant.now();

        verify(orderRepository).findMaybeCharged(eq(OrderStatus.PENDING), eq(SagaStep.PAYMENT_REQUESTED),
                argThat(cutoff -> !cutoff.isBefore(before.minus(STUCK_AFTER))
                        && !cutoff.isAfter(after.minus(STUCK_AFTER))));
    }

    private void stubFind(Order... orders) {
        when(orderRepository.findMaybeCharged(any(), any(), any())).thenReturn(List.of(orders));
    }

    private void stubPayment(Long orderId, PaymentStatus status) {
        when(paymentGateway.abandon("order-" + orderId, orderId)).thenReturn(
                new PaymentResponse(1L, orderId, new BigDecimal("90000000.00"), status, null, null));
    }

    private void recordSaves() {
        when(orderRepository.save(any(Order.class))).thenAnswer(invocation -> {
            Order order = invocation.getArgument(0);
            timeline.add("save " + order.getStatus());
            return order;
        });
    }

    private void recordRelease(Long orderId) {
        when(inventoryGateway.releaseStock(orderId)).thenAnswer(invocation -> {
            timeline.add("release " + orderId);
            return CompletableFuture.completedFuture(null);
        });
    }

    private Order stuckOrder(Long id) {
        return Order.builder()
                .id(id)
                .status(OrderStatus.PENDING)
                .sagaStep(SagaStep.PAYMENT_REQUESTED)
                .totalAmount(new BigDecimal("90000000.00"))
                .createdAt(Instant.now().minus(Duration.ofMinutes(5)))
                .build();
    }
}
