package com.ecommerce.orderservice.repository;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import com.ecommerce.orderservice.domain.OrderStatus;
import com.ecommerce.orderservice.domain.SagaStep;
import com.ecommerce.orderservice.entity.Order;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

@Repository
public interface OrderRepository extends JpaRepository<Order, Long> {

    @EntityGraph(attributePaths = { "items" })
    List<Order> findByUserId(Long userId);

    /**
     * Orders stuck at one of {@code sagaSteps} since before {@code createdBefore}. A {@code NULL} step
     * never matches ({@code saga_step IN (...)} is not true for NULL in SQL), so pre-saga orders are
     * not picked up.
     */
    List<Order> findByStatusAndSagaStepInAndCreatedAtBefore(OrderStatus status, Collection<SagaStep> sagaSteps,
            Instant createdBefore);

    /**
     * {@code PENDING} orders whose payment may have gone out: at {@code PAYMENT_REQUESTED}, or with no
     * step at all (created before steps were recorded, so nothing tells whether they were charged).
     * {@code IS NULL} is spelled out because {@code saga_step = ...} is never true for NULL.
     */
    @Query("SELECT o FROM Order o WHERE o.status = :status"
            + " AND (o.sagaStep = :sagaStep OR o.sagaStep IS NULL) AND o.createdAt < :createdBefore")
    List<Order> findMaybeCharged(@Param("status") OrderStatus status, @Param("sagaStep") SagaStep sagaStep,
            @Param("createdBefore") Instant createdBefore);
}
