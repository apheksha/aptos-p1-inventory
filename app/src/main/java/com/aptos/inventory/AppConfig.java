package com.aptos.inventory;

import com.aptos.inventory.allocation.Allocator;
import com.aptos.inventory.checkout.CheckoutService;
import com.aptos.inventory.checkout.HttpPaymentGateway;
import com.aptos.inventory.checkout.PaymentGateway;
import com.aptos.inventory.checkout.SagaHooks;
import com.aptos.inventory.checkout.SagaRecoveryWorker;
import com.aptos.inventory.db.Db;
import com.aptos.inventory.idempotency.IdempotencyStore;
import com.aptos.inventory.reservation.ExpirySweeper;
import com.aptos.inventory.reservation.HotSkuQueue;
import com.aptos.inventory.reservation.ReservationService;
import com.aptos.inventory.web.QueryService;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** All wiring in one place; the classes themselves are plain Java and are built the same way in tests. */
@Configuration(proxyBeanMethods = false)
public class AppConfig {

    @Bean
    AppSettings appSettings(@Value("${app.replica-name}") String replicaName,
                            @Value("${app.reservation-ttl-seconds}") int reservationTtlSeconds,
                            @Value("${app.saga-lease-seconds}") int sagaLeaseSeconds,
                            @Value("${app.payment-base-url}") String paymentBaseUrl,
                            @Value("${app.payment-timeout-ms}") int paymentTimeoutMillis,
                            @Value("${app.allocation-search-budget}") long allocationSearchBudget,
                            @Value("${app.idempotency-wait-ms}") long idempotencyWaitMillis) {
        // A restarted replica gets a new id, so it never mistakes its old leases for live ones.
        String replicaId = replicaName + "-" + UUID.randomUUID().toString().substring(0, 6);
        return new AppSettings(replicaId, reservationTtlSeconds, sagaLeaseSeconds, paymentBaseUrl,
                paymentTimeoutMillis, allocationSearchBudget, idempotencyWaitMillis);
    }

    @Bean
    Db db(DataSource dataSource) {
        return new Db(dataSource);
    }

    @Bean
    IdempotencyStore idempotencyStore(Db db, AppSettings s) {
        return new IdempotencyStore(db, s.idempotencyWaitMillis());
    }

    @Bean
    Allocator allocator(AppSettings s) {
        return new Allocator(s.allocationSearchBudget());
    }

    @Bean
    PaymentGateway paymentGateway(AppSettings s) {
        return new HttpPaymentGateway(s.paymentBaseUrl(), s.paymentTimeoutMillis());
    }

    @Bean
    HotSkuQueue hotSkuQueue(Db db, @Value("${app.hot-sku-max-batch}") int maxBatch) {
        return new HotSkuQueue(db, maxBatch);
    }

    @Bean
    ReservationService reservationService(IdempotencyStore idempotency, Allocator allocator, HotSkuQueue queue,
                                          AppSettings s) {
        return new ReservationService(idempotency, allocator, queue, s.reservationTtlSeconds());
    }

    @Bean
    CheckoutService checkoutService(Db db, IdempotencyStore idempotency, ReservationService reservations,
                                    HotSkuQueue queue, PaymentGateway payments, AppSettings s) {
        return new CheckoutService(db, idempotency, reservations, queue, payments, s.replicaId(), s.sagaLeaseSeconds(),
                SagaHooks.NONE);
    }

    @Bean
    QueryService queryService(Db db, Allocator allocator) {
        return new QueryService(db, allocator);
    }

    @Bean
    ExpirySweeper expirySweeper(Db db) {
        return new ExpirySweeper(db);
    }

    @Bean
    SagaRecoveryWorker sagaRecoveryWorker(CheckoutService checkout) {
        return new SagaRecoveryWorker(checkout);
    }
}
