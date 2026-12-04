package com.aptos.inventory;

import com.aptos.inventory.allocation.Allocator;
import com.aptos.inventory.db.Db;
import com.aptos.inventory.idempotency.IdempotencyStore;
import com.aptos.inventory.reservation.ExpirySweeper;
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
    Allocator allocator() {
        return new Allocator();
    }

    @Bean
    ReservationService reservationService(Db db, IdempotencyStore idempotency, Allocator allocator, AppSettings s) {
        return new ReservationService(db, idempotency, allocator, s.reservationTtlSeconds());
    }

    @Bean
    QueryService queryService(Db db) {
        return new QueryService(db);
    }

    @Bean
    ExpirySweeper expirySweeper(Db db) {
        return new ExpirySweeper(db);
    }
}
