# P1: Inventory reservation and allocation — design

## 1. The hard core (decided before any code)
1. **Zero oversell across replicas without a global lock.** Lock only the stock rows of the SKUs in the cart, always in `(sku, node)` order. A CHECK constraint backs this up.
2. **Payment "unknown" is a third outcome.** Keep the units held, answer `202`, and reconcile with the provider. Void the payment ref before giving up, so a charge that lands late is rejected.
3. **Allocation is a set-cover search.** Do exact branch-and-bound over node sets: fewest shipments first, then shortest distance. Start from the greedy answer and cap the search, so it is never worse than greedy and never slow.
4. **Saga recovery.** The order's status *is* the persisted saga state, and a lease says which replica drives it. Any replica claims an expired lease and continues from the state.

**Assumptions:** One Postgres is the source of truth and its clock is the only clock (`now()`), so replicas never compare their own clocks. Nodes sit on a flat km grid and distance is straight-line. A shipment is one node, and its cost is that node's distance to the customer. A line may be split across nodes. The payment provider deduplicates charges by reference, which is the order id here.

## 2. Components
```
 client/harness ──► nginx :8080 ──┬─► app1 (Spring Boot) ─┐   each replica runs:
   (retries with the              └─► app2 (Spring Boot) ─┤    • HTTP API
    same Idempotency-Key)                                 │    • ExpirySweeper (1 s)
                                                          │    • SagaRecoveryWorker (0.5 s)
                       payment-mock (harness/) ◄──────────┤
                       charges / lookup / void             ▼
                                                    Postgres 16 (single source of truth)
```
`InventoryController` (HTTP only) → `ReservationService` / `CheckoutService` → `HotSkuQueue` (batches requests for hot SKUs) → `StockLedger` (every stock write) + `Allocator` (pure function) + `IdempotencyStore`. The code is plain JDBC with hand-written SQL, because the concurrency guarantees *are* the SQL.

## 3. Data model
| table | purpose |
|---|---|
| `skus(sku, price_minor, hot)` | `hot` sends a SKU through the per-SKU batching queue (migration V2) |
| `stock(sku, node_id, on_hand, safety_stock, reserved, sold)` | `available = on_hand − reserved − sold`. `CHECK (reserved + sold ≤ max(on_hand − safety, 0))` means no commit can oversell or touch safety stock |
| `reservations` + `reservation_lines(sku, node_id, qty)` | units held per node. Status `HELD → CHECKOUT → CONSUMED` or `RELEASED/EXPIRED`. These lines are the ledger behind `stock.reserved` |
| `orders` | saga state (`status`), `lease_owner`, `lease_until`, `next_attempt_at`, `amount_minor`, unique `idempotency_key` |
| `shipment_lines` | written only by allocation. The ledger behind `stock.sold` |
| `idempotency_keys(key, request_hash, status, response_code, response_body)` | stored response, byte-identical on replay |
| `order_events` | audit: which replica moved which order to which state |

## 4. Consistency model
- **Strong consistency on one database, READ COMMITTED plus explicit locks.** A reservation runs `SELECT … WHERE sku IN (cart) FOR UPDATE ORDER BY sku, node_id`, plans on the locked numbers, then increments `reserved`. Carts with disjoint SKUs never wait for each other. A fixed lock order means no deadlocks (and deadlock/serialization errors are retried anyway). I chose this over SERIALIZABLE because we lock exactly what we touch, which causes fewer aborts under a flash sale. The cost: all buyers of one hot SKU take turns on its rows; the hot-SKU queue in §6 cuts that cost.
- **Units are held on specific nodes at reserve time**, chosen by the allocator. Allocation after payment therefore converts `reserved → sold` and *cannot fail for lack of stock*, so a successful charge never needs a refund.
- **Expiry without an API call:** every replica's sweeper runs `SELECT … WHERE status='HELD' AND expires_at ≤ now() FOR UPDATE SKIP LOCKED`, releases the lines and marks them EXPIRED in one transaction. Checkout moves `HELD → CHECKOUT` with a compare-and-set, so the sweeper and checkout cannot both win.
- **Idempotency:** the key is inserted (`ON CONFLICT DO NOTHING`) *inside* the business transaction. A concurrent duplicate blocks on the unique index until the first transaction commits, then waits for the stored response. The response is written in the same transaction as the state it describes. Same key with a different body → `422`.

## 5. Checkout saga and recovery
`CREATED → PAYMENT_PENDING → PAID → CONFIRMED`, with `PAYMENT_DECLINED` / `PAYMENT_UNKNOWN → PAYMENT_FAILED` as the failure branches. Each arrow is one transaction doing `UPDATE orders … WHERE id=? AND status=<expected> AND lease_owner=<me>`. A replica that lost its lease cannot move the order. `PAYMENT_PENDING` is committed **before** calling the provider, and the provider is never called inside a transaction.
- **Who resumes?** Every replica's recovery worker claims orders with `lease_until ≤ now()` (`SKIP LOCKED`), so a dead replica's sagas are picked up within the 15 s lease.
- **What is persisted?** Only the status and the held lines. That is enough, because each status says what to do next: CREATED → charge. PENDING/UNKNOWN → look up the ref; if not found, void it; then CHARGED → PAID, DECLINED → release, VOIDED → release and fail. PAID → allocate.
- **Undo exactly what was done:** decline and void release the held lines (`reserved −= qty`). Nothing else was done before payment, and allocation + confirmation are a single transaction.

## 6. Allocation: better than greedy, with a bounded cost
For a fixed set of nodes, feasibility only needs "the set together has enough of every SKU". So the allocator searches **sets**:
iterative deepening on set size *k* (from a lower bound: per SKU, the fewest nodes that could cover it). For each *k*, it runs depth-first branch-and-bound over nodes sorted by distance. It prunes when (a) the cheapest completion is already longer than the best plan of size *k* (prefix sums), or (b) the remaining nodes cannot cover some SKU (suffix sums). **Dominance:** if node *b* has ≥ *k* nodes that each have at least as much of every line and are no farther, *b* is skipped at size *k*, because one of them can always replace it. The incumbent is the greedy plan, and the search stops after **200,000 search nodes** (deterministic, unlike a time limit). If the budget runs out, the result is still ≤ greedy and is flagged `optimal:false`. The cost is exponential in the worst case but bounded by the budget; a 205-node, 6-line order takes ~20 ms. **Evidence:** a property test matches brute force on 3,000 random instances. On the harness set of 300 orders, greedy splits **95.3%** of orders and the engine **13.3%**. `GET /orders/{id}/allocation` explains why each node was or wasn't used.

**Hot SKUs (Level 3).** Row locks make all buyers of one SKU take turns: each locks the rows, works, commits, and only then can the next start. For SKUs flagged `hot`, each replica keeps a queue per SKU. One worker takes everything that piled up while its last batch ran, and does it in one transaction. It claims all the Idempotency-Keys first, then locks the SKU rows once in the usual order, then runs each request. The SQL, locks and CHECK constraint are unchanged; only the number of lock hand-offs and commits drops. Batches form only under load, so a lone request isn't delayed. If a batch fails, each request is retried in its own transaction. **Measured:** 1,500 single-unit reservations on one SKU went from about 230–250 to 560–590 requests/s (2.2–2.6x), and p95 fell from about 1 s to under 300 ms.

## 7. Failure modes
| failure | handling |
|---|---|
| two buyers, last unit, different replicas | row lock serialises them: one 201, one 409; CHECK constraint as backstop |
| kill -9 mid-request | uncommitted transaction rolls back; committed state is resumed by the other replica after the lease (≈15 s); client retries with same key and waits for that result |
| payment timeout | `PAYMENT_UNKNOWN`, `202`, units stay held; reconcile by lookup → void → decide |
| provider down during reconcile | back off 1, 2, 4 … 30 s; units stay held (cannot release money we may have taken) |
| charge lands after we gave up | impossible to apply: we void the ref first, provider rejects later charges |
| abandoned cart | sweeper releases at expiry on any replica, exactly once |
| duplicate/concurrent retries | unique key + stored response; identical body on replay |
| hot SKU (all buyers on one row) | flagged SKUs go through the per-SKU queue: one transaction per batch, same locks |
| one request in a batch fails | batch rolls back, each request is retried alone, so only the bad one fails |
| Postgres down | API returns 5xx, nothing half-written; sagas resume when it is back |

## 8. Deliberately left out (and the risk)
- **Cross-replica hot-SKU routing.** The queue batches within one replica, so two replicas still alternate on the same rows. Routing each hot SKU to one replica would remove that; sharded counters would go further but change the ledger.
- **Re-optimising allocation after payment.** The plan is fixed at reserve time. Stock released later is not used to improve an existing hold.
- **Refund path.** It isn't needed, because units are held before charging. A real system still needs one for customer cancellations.
- **Idempotency-key retention.** Keys are kept forever (a real system would expire them after 24 h). There is no auth or rate limiting. Postgres is a single instance, with no HA.
- **Real geography.** Distances are straight-line on a grid, not road distance or carrier cost.
