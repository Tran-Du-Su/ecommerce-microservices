package com.ecommerce.paymentservice.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.ecommerce.paymentservice.domain.PaymentMethod;
import com.ecommerce.paymentservice.domain.PaymentStatus;
import com.ecommerce.paymentservice.dto.ChargeRequest;
import com.ecommerce.paymentservice.dto.PaymentRequest;
import com.ecommerce.paymentservice.dto.PaymentResponse;
import com.ecommerce.paymentservice.dto.PaymentResult;
import com.ecommerce.paymentservice.dto.RefundRequest;
import com.ecommerce.paymentservice.gateway.PaymentGateway;
import com.ecommerce.paymentservice.repository.PaymentRepository;

/**
 * Abandoning a key (the order-service recovery job giving up) against a payment request for the
 * same key, on a real database with real commits: only the unique key can order the two, so
 * mocks would prove nothing here.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED) // each save commits, as in production
class PaymentAbandonTest {

    private static final int ROUNDS = 50;

    @Autowired
    private PaymentRepository paymentRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    /** Charges actually sent to the provider, per idempotency key. */
    private final Map<String, AtomicInteger> charges = new ConcurrentHashMap<>();
    private PaymentService paymentService;

    @BeforeEach
    void setUp() {
        paymentService = new PaymentService(paymentRepository, List.of(new CountingGateway()));
    }

    @AfterEach
    void cleanUp() {
        paymentRepository.deleteAll();
    }

    /** The order-232 bug: the job asked first, the payment request arrived after it. */
    @Test
    void pay_shouldNotCharge_whenKeyWasAbandonedBeforeItArrived() {
        PaymentResponse jobAnswer = paymentService.abandon("order-1", 1L);
        PaymentResponse latePay = paymentService.pay("order-1", request(1L));

        assertThat(jobAnswer.status()).isEqualTo(PaymentStatus.ABANDONED);
        assertThat(latePay.status()).isEqualTo(PaymentStatus.ABANDONED);
        assertThat(chargesFor("order-1")).isZero();
    }

    @Test
    void abandon_shouldAnswerTheExistingPayment_andLeaveNoTombstone_whenPayCameFirst() {
        paymentService.pay("order-1", request(1L));

        PaymentResponse jobAnswer = paymentService.abandon("order-1", 1L);

        assertThat(jobAnswer.status()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(paymentRepository.count()).isEqualTo(1);
        assertThat(chargesFor("order-1")).isEqualTo(1);
    }

    /** The job retries on its next run if it lost the answer: the second call must change nothing. */
    @Test
    void abandon_shouldBeSafeToRepeat() {
        paymentService.abandon("order-1", 1L);
        PaymentResponse again = paymentService.abandon("order-1", 1L);

        assertThat(again.status()).isEqualTo(PaymentStatus.ABANDONED);
        assertThat(paymentRepository.count()).isEqualTo(1);
    }

    /**
     * Both sides start together, so in many rounds both read "nothing under this key" before
     * either inserts; then only the unique key decides. Whoever wins, the customer is charged
     * exactly when the job was NOT told ABANDONED (the job cancels the order on ABANDONED).
     */
    @Test
    void abandonAndPay_race_shouldChargeOnlyWhenTheJobWasNotToldAbandoned() throws Exception {
        int abandonWon = 0;
        for (int round = 0; round < ROUNDS; round++) {
            String key = "order-" + round;
            long orderId = round;

            List<PaymentResponse> answers = runTogether(
                    () -> paymentService.abandon(key, orderId),
                    () -> paymentService.pay(key, request(orderId)));
            PaymentResponse jobAnswer = answers.get(0);
            PaymentResponse payAnswer = answers.get(1);

            boolean closed = jobAnswer.status() == PaymentStatus.ABANDONED;
            assertThat(chargesFor(key)).as("round %d charges", round).isEqualTo(closed ? 0 : 1);
            assertThat(payAnswer.status() == PaymentStatus.ABANDONED).as("round %d pay answer", round)
                    .isEqualTo(closed);
            assertThat(paymentRepository.findByIdempotencyKey(key)).isPresent();
            if (closed) {
                abandonWon++;
            }
        }
        System.out.printf("abandon won %d/%d rounds, pay won %d%n", abandonWon, ROUNDS, ROUNDS - abandonWon);
    }

    /**
     * Hibernate would generate a database ENUM on H2 holding only the values known at creation,
     * and ddl-auto: update never widens it: ABANDONED would be refused on an existing database.
     */
    @Test
    void statusColumn_shouldBePlainVarchar_soNewStatusesNeedNoSchemaChange() {
        String type = jdbcTemplate.queryForObject("""
                SELECT data_type FROM information_schema.columns
                 WHERE table_name = 'PAYMENTS' AND column_name = 'STATUS'
                """, String.class);

        assertThat(type).isEqualTo("CHARACTER VARYING");
    }

    private int chargesFor(String key) {
        AtomicInteger count = charges.get(key);
        return count == null ? 0 : count.get();
    }

    private static PaymentRequest request(long orderId) {
        return new PaymentRequest(orderId, new BigDecimal("90000.00"), "VND", PaymentMethod.MOMO, "tok_ok", null);
    }

    /** Runs both tasks released by the same gate; any exception fails the test. */
    @SafeVarargs
    private static List<PaymentResponse> runTogether(java.util.concurrent.Callable<PaymentResponse>... tasks)
            throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(tasks.length);
        try {
            CountDownLatch gate = new CountDownLatch(1);
            List<Future<PaymentResponse>> futures = new java.util.ArrayList<>();
            for (var task : tasks) {
                futures.add(executor.submit(() -> {
                    gate.await();
                    return task.call();
                }));
            }
            gate.countDown();
            List<PaymentResponse> answers = new java.util.ArrayList<>();
            for (Future<PaymentResponse> future : futures) {
                answers.add(future.get(10, TimeUnit.SECONDS));
            }
            return answers;
        } finally {
            executor.shutdownNow();
        }
    }

    /** Always succeeds, and counts what it was asked to charge. */
    private final class CountingGateway implements PaymentGateway {
        @Override
        public Set<PaymentMethod> supportedMethods() {
            return Set.of(PaymentMethod.MOMO);
        }

        @Override
        public PaymentResult charge(ChargeRequest request) {
            charges.computeIfAbsent(request.idempotencyKey(), k -> new AtomicInteger()).incrementAndGet();
            return new PaymentResult("tx-" + request.idempotencyKey(), PaymentStatus.SUCCESS, null, null, Instant.now());
        }

        @Override
        public PaymentResult refund(RefundRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public PaymentResult getTransaction(String transactionId) {
            throw new UnsupportedOperationException();
        }
    }
}
