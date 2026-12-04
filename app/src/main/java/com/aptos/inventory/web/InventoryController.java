package com.aptos.inventory.web;

import com.aptos.inventory.AppSettings;
import com.aptos.inventory.checkout.CheckoutService;
import com.aptos.inventory.reservation.ReservationService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * HTTP adapter only. Bodies are taken as raw strings because the idempotency hash covers the
 * exact bytes sent, and responses are the exact stored bytes.
 */
@RestController
public class InventoryController {

    private static final String KEY = "Idempotency-Key";

    private final ReservationService reservations;
    private final CheckoutService checkout;
    private final QueryService queries;
    private final String replicaId;

    public InventoryController(ReservationService reservations, CheckoutService checkout, QueryService queries,
                               AppSettings settings) {
        this.reservations = reservations;
        this.checkout = checkout;
        this.queries = queries;
        this.replicaId = settings.replicaId();
    }

    @PostMapping("/reservations")
    public ResponseEntity<String> reserve(@RequestHeader(name = KEY, required = false) String key,
                                          @RequestBody(required = false) String body) {
        return http(reservations.reserve(key, body));
    }

    @PostMapping("/checkout")
    public ResponseEntity<String> checkout(@RequestHeader(name = KEY, required = false) String key,
                                           @RequestBody(required = false) String body) {
        return http(checkout.checkout(key, body));
    }

    @GetMapping("/orders/{id}")
    public ResponseEntity<String> order(@PathVariable("id") String id) {
        return http(queries.order(id));
    }

    @GetMapping("/orders/{id}/allocation")
    public ResponseEntity<String> orderAllocation(@PathVariable("id") String id) {
        return http(queries.orderAllocation(id));
    }

    @GetMapping("/reservations/{id}")
    public ResponseEntity<String> reservation(@PathVariable("id") String id) {
        return http(queries.reservation(id));
    }

    @GetMapping("/stock/{sku}")
    public ResponseEntity<String> stock(@PathVariable("sku") String sku) {
        return http(queries.stock(sku));
    }

    @PostMapping("/allocations/plan")
    public ResponseEntity<String> plan(@RequestBody(required = false) String body) {
        return http(queries.preview(body));
    }

    private ResponseEntity<String> http(ApiResponse r) {
        return ResponseEntity.status(r.status())
                .header("X-Replica", replicaId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(r.body());
    }
}
