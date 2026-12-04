# Aptos P1: Stock reservation and order allocation

## What this is

This is my solution for Problem 1. It's a backend that:

- holds stock for a customer's cart for 5 minutes
- takes payment and confirms the order
- picks which warehouse or store ships the order
- never sells more than what's in stock, even with two copies of the app running and one of them crashing

It's built with Java 21, Spring Boot and PostgreSQL. The test scripts are in the `harness` folder and are written in Python.

How I designed it is in [DESIGN.md](DESIGN.md).

## How to run it

You need Docker. For the test scripts you also need Python 3.9 or newer. Run these from this folder:

```bash
docker compose up --build -d
```

Wait about 20 seconds, then check it's running:

```bash
curl localhost:8080/actuator/health
```

It should say `UP`.

This starts:

- **app1** and **app2**: two copies of the app (ports 8081 and 8082)
- **nginx**: shares requests between the two copies (port 8080)
- **a fake payment service** (port 9000)
- **Postgres** (port 55432; username, password and database name are all `inventory`)

Holds last 5 minutes. To test faster, start with a shorter hold:

```bash
RESERVATION_TTL_SECONDS=20 docker compose up --build -d
```

## Run all the checks

```bash
python3 harness/run_all.py --chaos
```

This takes about 8 minutes. It loads test data, runs every example from the problem statement, sends 5,000 orders at once while killing one app copy, and then checks that stock and money add up. At the end it prints PASS or FAIL for each step.

## Kill one app copy (like the panel will)

```bash
docker compose kill -s SIGKILL app1
docker compose start app1
```

If app1 dies in the middle of an order, app2 finishes that order in about 15 seconds.

## Unit tests

```bash
docker compose --profile test run --rm tests
```

There are 38 tests, and they run against a real Postgres database. They check things like:

- two people buying the last item at the same moment: only one gets it
- holds expire and the stock comes back
- payment declined, payment timed out, payment service down
- sending the same request twice doesn't create two orders
- the app crashing at every step of checkout
- the shipping logic, compared with a brute-force answer on 3,000 random cases
- the hot-item queue

## Using the API

Every POST request needs an `Idempotency-Key` header. It's just a unique id for that request. If the same request is sent again with the same key, you get the same answer back and nothing happens twice.

Hold items for 5 minutes:

```bash
curl -X POST localhost:8080/reservations \
  -H 'Idempotency-Key: r-1' -H 'Content-Type: application/json' \
  -d '{"lines":[{"sku":"EX-A","qty":1}],"shipTo":{"x":500,"y":500}}'
```

Pay and confirm:

```bash
curl -X POST localhost:8080/checkout \
  -H 'Idempotency-Key: c-1' -H 'Content-Type: application/json' \
  -d '{"reservationId":"<id you got back>","paymentToken":"tok_success"}'
```

You can also skip the first step and send `lines` and `shipTo` straight to `/checkout`.

What checkout can answer:

- **201**: order confirmed
- **402**: payment declined or failed (the stock is given back)
- **202**: payment result unknown because it timed out. Check the order again in a few seconds.
- **409**: out of stock, or the hold expired

Other endpoints:

- `GET /orders/{id}`: order status, and what happened at each step
- `GET /orders/{id}/allocation`: why each warehouse or store was picked
- `GET /reservations/{id}`: details of a hold
- `GET /stock/{sku}`: stock at every location
- `POST /allocations/plan`: try the shipping logic without holding anything
- `GET /stats/hot-sku-queue`: numbers for the hot-item queue

Payment test tokens: `tok_success`, `tok_decline`, `tok_timeout_charged`, `tok_timeout_not_charged`, `tok_timeout_late_charge`, `tok_slow_success`. Any other token gives a random result: 80% success, 15% decline, 5% timeout.

## Hot items

Items marked as "hot" (like flash-sale items) go through a queue. Without it, the app handles buyers of the same item one at a time. With it, the app groups the waiting buyers and handles them together in one database transaction. The safety rules stay exactly the same; it's just faster.

## Test scripts (harness folder)

- `generate_data.py`: creates 5 warehouses, 200 stores and the test products
- `payment_mock.py`: the fake payment service
- `scenarios.py`: every example from the problem statement
- `load_checkout.py`: sends 5,000 orders at once, and can kill an app copy halfway
- `replay_idempotency.py`: sends 500 old requests again and checks the answers are the same
- `allocation_bench.py`: compares my shipping logic with the simple "nearest place for each item" approach
- `hot_sku_bench.py`: measures how much faster the hot-item queue is
- `check_invariants.py`: checks stock and money directly in the database
- `run_all.py`: runs everything above in order

## My results

From my last full run, with app1 killed in the middle:

- All 14 example checks passed. When app1 was killed right after payment, app2 finished the order in about 15 seconds.
- 5,000 orders were sent in 23 seconds, and every one got a final answer.
- Sending 500 old requests again gave the same answers and created no new orders.
- My shipping logic split 13.3% of orders into more than one shipment. The simple approach split 95.3%.
- The hot-item queue handled 2.2 to 2.6 times more orders per second for one item (about 250 up to 565), and slow requests got much faster (951 ms down to 285 ms).
- After the holds expired: no stock was left on hold, and for every item at every location, sold + on hold + available = what we started with. The payment service's charges matched the 570 confirmed orders exactly.

## Known limits

- If an app copy crashes during an order, the other copy waits about 15 seconds before taking that order over.
- If the payment service is down for a long time, stock for "payment unknown" orders stays on hold. This is on purpose, because the customer may already have been charged.
- The warehouse or store is picked when the cart is held. It isn't changed later, even if a better option frees up.
- The hot-item queue works inside each app copy, so the two copies still take turns on the same stock.
- There's no login, old idempotency keys are never cleaned up, and there's only one database.

## If I had another week

1. Re-check the shipping choice just before payment, in case a better option opened up.
2. Add monitoring and alerts, for example for orders stuck on "payment unknown".
3. Send all requests for a hot item to the same app copy.
4. Use real road distances and shipping costs.
5. Add database backup and failover, and a test that kills the database.

## Folders

```
app/        the Spring Boot app and its tests
harness/    test scripts, fake payment service, test data
nginx/      load balancer config
postgres/   creates the test database
DESIGN.md   how it's designed
```
