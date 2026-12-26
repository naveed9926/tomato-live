# Architecture

## Big picture

```
Customer / Restaurant / Rider / Tester
              |  HTTPS + JWT
     +--------v----------------------------------+
     |  Spring Boot app (one deployable)         |
     |  auth | orders | payments | riders        |
     |  support | tracking | eval                |
     +----+---------------------+----------------+
          |                     |
          | SQL                 | SSE push
     +----v-------------+   +---v----------------+
     |  PostgreSQL      |   |  TrackingService   |
     |  (only database) |   |  open connections  |
     +----^-------------+   +--------------------+
          |
     +----+---------------------+
     |  Dispatch worker         |
     |  runs every 500 ms       |
     |  (not inside any request)|
     +--------------------------+
```

## Modules
- `auth`: our own small HS256 JWT code. A filter reads the token. Controllers check the role.
- `orders`: `OrderStateMachine` holds the legal status changes and who may do them. `OrderService` applies them.
- `payments`: checks the webhook signature and marks the order PAID once.
- `dispatch`: the background worker, the offers, and the accept step.
- `tracking`: live updates over SSE and the ETA.
- `support`: answers questions using real data only.
- `eval`: test hook, only works when `EVAL_ENABLED=true`.

## Data model
- `users`: id, name, role, email, password hash.
- `restaurants`: location of each restaurant.
- `riders`: capacity, latest lat/lng, `last_seen_at`. One row per rider.
- `orders`: status, payment status, total, items, delivery point, rider, idempotency key. Unique on (customer, idempotency key).
- `order_events`: history of each status change.
- `offers`: which rider was offered which order, with status OFFERED, ACCEPTED or EXPIRED and an expiry time.
- `processed_events`: webhook event ids we have already handled.

## How we stop two riders getting one order
1. The dispatch worker only picks READY orders that have no rider and no open offer. It uses `FOR UPDATE SKIP LOCKED`, so a row someone else is using is skipped.
2. The database has a unique index that allows only one OFFERED row per order. Even a bug in our code cannot create two open offers.
3. When a rider accepts, we lock the order row first. Only one accept can be inside this step for that order at a time.
4. The loser sees that the order already has a rider and gets 409.

## How we stop a rider carrying too many orders
Capacity counts the rider's active orders plus their open offers. When a rider accepts, we lock the rider row and count again. Two accepts at the same time cannot both pass.

## Accepting after the timeout
Each offer expires 30 seconds after it is created. The worker marks it EXPIRED and offers the order to the next nearest rider. The previous rider is skipped for 2 minutes. If the first rider accepts late, the update `WHERE status='OFFERED' AND expires_at > now()` changes nothing, and they get 409 OFFER_EXPIRED.

## Rider locations
Each ping is one UPDATE on the rider's row, found by primary key. We keep only the latest point, no history. A rider is offline when `last_seen_at` is older than 60 seconds, checked when we search. The nearest rider is found with a haversine distance in SQL, inside a radius. For many more riders I would move this to Redis GEO or PostGIS.

## Idempotency
- Orders: `INSERT ... ON CONFLICT (customer_id, idempotency_key) DO NOTHING`, then return the existing order. The same key always gives the same order.
- Webhook: the event id is a primary key. We save the event id and mark the order PAID in one transaction. A replay is safely ignored.

## Webhook security
We compute HMAC-SHA256 over `"<t>.<raw body>"` using the raw bytes. We compare in constant time. We reject timestamps older than 5 minutes. The amount must match the order total. An order can only become ACCEPTED after it is PAID.

## Trade-offs
- The queue is PostgreSQL (`SKIP LOCKED`), not Redis or Kafka. It is one less service to run, and row locks give us correct results. 50,000 orders a day is less than 1 order per second on average.
- The worker polls every 500 ms, so dispatch takes under a second. A message queue would be faster at much bigger scale.
- SSE instead of WebSocket. We only send updates one way, and SSE is simpler.
- Support answers are rule-based, so they cannot invent a status. An LLM could be added later, but it would only see tool output.
- SSE connections live in app memory. With several app instances we would need a shared pub/sub.