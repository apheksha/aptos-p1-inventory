# Aptos P1: Stock reservation and order allocation

## What this is

This is my solution for Problem 1. It's a backend that holds stock for a customer's cart, takes payment, and picks which warehouse or store ships the order. It must never sell more than what's in stock, even with two copies of the app running.

It's built with Java 21, Spring Boot and PostgreSQL.

I planned the design first. [DESIGN.md](DESIGN.md) lists the hard parts and how I'll handle each one.

## What's done

- The design document
- The project setup and the database tables. The stock table has a rule (a CHECK constraint) that blocks any change that would sell more than we have.

## What's next

- Holding stock for 5 minutes without overselling
- Checkout with payment, including when payment times out, and recovering after a crash
- Better warehouse/store choice, so orders ship in fewer boxes
- Test scripts: test data, fake payment service, load test, and checks

## How to run it

You need Docker. From this folder:

```bash
docker compose up --build -d
curl localhost:8081/actuator/health
curl localhost:8082/actuator/health
```

Both should say `UP`. Postgres runs on port 55432 (username, password and database name are all `inventory`). The tables are created automatically when the app starts.
