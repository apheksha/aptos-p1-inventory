# Aptos P1: Stock reservation and order allocation

## What this is

This is my solution for Problem 1. It's a backend that holds stock for a customer's cart, takes payment, and picks which warehouse or store ships the order. It must never sell more than what's in stock, even with two copies of the app running.

It's built with Java 21, Spring Boot and PostgreSQL. The design is in [DESIGN.md](DESIGN.md).

## What's done

- Design document, project setup, database tables
- Holding stock. When a cart is held, the app locks only the stock rows for the items in that cart, so other carts aren't blocked. Holds last 5 minutes, and each app copy runs a background job that gives expired holds back to stock, with no API call needed.
- Every POST request needs an `Idempotency-Key`, so sending the same request twice does nothing extra.

## What's next

- Checkout with payment, and recovering after a crash
- Better warehouse/store choice. For now each item just comes from the nearest place that has it.
- Test scripts

## How to run it

```bash
docker compose up --build -d
curl localhost:8081/actuator/health
```

To see holds expire faster: `RESERVATION_TTL_SECONDS=20 docker compose up --build -d`

## Using the API

Hold items:

```bash
curl -X POST localhost:8081/reservations \
  -H 'Idempotency-Key: r-1' -H 'Content-Type: application/json' \
  -d '{"lines":[{"sku":"A","qty":3}],"shipTo":{"x":0,"y":0}}'
```

- `POST /reservations`: 201 if held, 409 if out of stock
- `GET /reservations/{id}`: details of a hold
- `GET /stock/{sku}`: stock at every location

## Tests

```bash
docker compose --profile test run --rm tests
```

The tests use a real Postgres database. They check that two people can't both buy the last item, that heavy traffic never oversells, that holds expire properly, and that safety stock is never sold online.
