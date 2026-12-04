# Aptos P1: Stock reservation and order allocation

## What this is

This is my solution for Problem 1. It's a backend that holds stock for a customer's cart, takes payment, and picks which warehouse or store ships the order. It must never sell more than what's in stock, even with two copies of the app running.

It's built with Java 21, Spring Boot and PostgreSQL. The design is in [DESIGN.md](DESIGN.md).

## What's done

- Design document, project setup, database tables
- Holding stock for 5 minutes without overselling, with an `Idempotency-Key` on every POST request
- Checkout:
  - If the payment is declined, the stock is given back.
  - If the payment times out, we don't know whether the customer was charged, so the stock stays on hold and the app checks with the payment service later.
  - If an app copy crashes in the middle of an order, the other copy finishes it.
- A fake payment service (`harness/payment_mock.py`)

- Better warehouse/store choice. The app now looks for the fewest shipments first, then the shortest distance. It starts from the simple answer, so it's never worse, and the search has a limit, so it's never slow. It can also explain why it picked each place.

## What's next

- The rest of the test scripts

## How to run it

```bash
docker compose up --build -d             # database, fake payment service, app1 (8081), app2 (8082)
docker compose kill -s SIGKILL app1      # kill one app copy
docker compose start app1                # bring it back
```

While app1 is down, app2 finishes any order app1 was in the middle of, in about 15 seconds.

## Using the API

Every POST request needs an `Idempotency-Key` header.

```bash
curl -X POST localhost:8081/checkout \
  -H 'Idempotency-Key: c-1' -H 'Content-Type: application/json' \
  -d '{"lines":[{"sku":"A","qty":1}],"shipTo":{"x":0,"y":0},"paymentToken":"tok_success"}'
```

You can also hold first (`POST /reservations`) and then check out with `{"reservationId": "...", "paymentToken": "..."}`.

What checkout can answer:

- **201**: order confirmed
- **402**: payment declined or failed (stock given back)
- **202**: payment result unknown. Check the order again in a few seconds.
- **409**: out of stock, or the hold expired

Other endpoints:

- `GET /orders/{id}`: order status and history
- `GET /orders/{id}/allocation`: why each warehouse or store was picked
- `POST /allocations/plan`: try the shipping logic without holding anything
- `GET /reservations/{id}` and `GET /stock/{sku}`

Payment test tokens: `tok_success`, `tok_decline`, `tok_timeout_charged`, `tok_timeout_not_charged`, `tok_timeout_late_charge`, `tok_slow_success`. Any other token gives a random result: 80% success, 15% decline, 5% timeout.

## Tests

```bash
docker compose --profile test run --rm tests
```

New tests cover every payment result, the payment service being down, the same request sent twice on both app copies, the app crashing at every step of checkout, 400 orders at once with stock and money checked afterwards, and the shipping logic compared with a brute-force answer on 3,000 random cases.
