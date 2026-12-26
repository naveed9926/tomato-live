# Tomato Live

A backend for food orders. When the food is READY, the order is offered to the nearest free rider. The customer can watch live where the rider is and how long it will take.

Tech: Java 21, Spring Boot, PostgreSQL. One app with separate packages.

Live link: https://tomato-live-ps6c.onrender.com (API docs at `/docs`). It runs on a free plan, so the first request after a long idle time can take up to 50 seconds.

## How to run
1. Start the database: `docker run -d --name pg -e POSTGRES_PASSWORD=dev -e POSTGRES_DB=tomato -p 5440:5432 postgres:17`
2. Start the app: `$env:EVAL_ENABLED="true"; .\mvnw spring-boot:run`
3. Check `/health`. API docs are at `/docs`.
4. Test the full flow: `.\scripts\smoke-test.ps1` (add `-Base <url>` to test a live app)

Settings are listed in `.env.example`. `DB_URL` must be in JDBC format.

## Test logins
There are no fixed users. `POST /api/eval/actors` (when `EVAL_ENABLED=true`) creates customers, restaurants and riders and returns their tokens.
Or call `POST /api/auth/register` (role CUSTOMER, RESTAURANT or RIDER) and then `POST /api/auth/login`.

## Endpoints
| Method | Path | Who can use it |
|---|---|---|
| POST | /api/auth/register, /api/auth/login | everyone |
| POST | /api/orders (needs Idempotency-Key header) | customer |
| GET | /api/orders/{id} | the order's customer, restaurant, rider, or admin |
| POST | /api/orders/{id}/status | restaurant (ACCEPTED, READY), rider (PICKED_UP, DELIVERED), customer or admin (CANCELLED) |
| GET | /api/orders/{id}/track | live updates (SSE) |
| POST | /api/riders/{id}/location | rider |
| GET | /api/riders/{id}/offers | rider |
| POST | /api/riders/{id}/offers/{offerId}/accept | rider |
| POST | /api/payments/webhook | payment provider (signed) |
| POST | /api/support/ask | customer, admin |
| POST | /api/eval/actors | testing only |

## Live tracking (SSE)
Call `GET /api/orders/{id}/track` with the header `Authorization: Bearer <token>`, or use `?token=<jwt>` in a browser.
The event name is `update`. Example:
`{"order_id":"...","status":"READY","rider":{"id":"...","lat":18.6,"lng":73.8,"last_seen_seconds_ago":3},"eta_seconds":420}`
You get one immediately when you subscribe, then on every status change, on every rider location ping, and every 15 seconds.

## Support assistant
`POST /api/support/ask` with body `{"order_id": "optional", "question": "where is my order?"}`
The answer is built only from real database data through tools: `find_latest_order`, `get_order`, `get_order_timeline`, `get_rider_location_and_eta`. There is no LLM, so it cannot invent a status.
The response also has a `delay_reason` for ops: PAYMENT_PENDING, WAITING_FOR_RESTAURANT, RESTAURANT_PREPARING, NO_RIDER_ASSIGNED, RIDER_OFFLINE, RIDER_TO_RESTAURANT, IN_TRANSIT, NONE.

## What is built
| Item | Status |
|---|---|
| M1 Auth, roles, validation, one error format | Done |
| M2 Order state machine, idempotent order creation | Done |
| M3 Rider location, silent for 60 seconds = offline | Done (Postgres, one row per rider) |
| M4 Dispatch, 30 second offer, no double assignment, capacity limit | Done |
| M5 Live tracking and ETA | Done |
| M6 Signed webhook, replay safe, accept only after payment | Done |
| M7 AI support, delay reasons | Done (rule-based) |
| G1 Race tests | Not done |
| G2 Simulator | Smoke test script only |
| Bonus | Not done |

## Limits
- ETA uses straight-line distance and a fixed speed of 20 km/h.
- Nearest rider is found with a haversine SQL query. For thousands of riders I would use PostGIS or Redis GEO.

## AI usage log
- Claude: architecture, most of the code, and the docs.
- GitHub Copilot: project setup and file cleanup.
- I read the order, dispatch and webhook code and ran the smoke test locally and on the live link.