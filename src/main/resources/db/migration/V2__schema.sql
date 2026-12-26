CREATE TABLE users (
  id uuid PRIMARY KEY,
  name text NOT NULL,
  role text NOT NULL,
  email text UNIQUE,
  password_hash text,
  created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE restaurants (
  user_id uuid PRIMARY KEY REFERENCES users(id),
  name text NOT NULL,
  lat double precision NOT NULL,
  lng double precision NOT NULL
);

CREATE TABLE riders (
  user_id uuid PRIMARY KEY REFERENCES users(id),
  capacity int NOT NULL DEFAULT 2,
  lat double precision,
  lng double precision,
  last_seen_at timestamptz
);

CREATE TABLE orders (
  id uuid PRIMARY KEY,
  customer_id uuid NOT NULL REFERENCES users(id),
  restaurant_id uuid NOT NULL REFERENCES restaurants(user_id),
  status text NOT NULL,
  payment_status text NOT NULL DEFAULT 'PENDING',
  total numeric(12,2) NOT NULL,
  items jsonb NOT NULL,
  delivery_lat double precision NOT NULL,
  delivery_lng double precision NOT NULL,
  rider_id uuid REFERENCES users(id),
  idempotency_key text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  updated_at timestamptz NOT NULL DEFAULT now(),
  UNIQUE (customer_id, idempotency_key)
);
CREATE INDEX orders_ready_idx ON orders(status) WHERE status = 'READY' AND rider_id IS NULL;
CREATE INDEX orders_rider_idx ON orders(rider_id);

CREATE TABLE order_events (
  id bigserial PRIMARY KEY,
  order_id uuid NOT NULL REFERENCES orders(id),
  status text NOT NULL,
  at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE processed_events (
  event_id text PRIMARY KEY,
  processed_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE offers (
  id uuid PRIMARY KEY,
  order_id uuid NOT NULL REFERENCES orders(id),
  rider_id uuid NOT NULL REFERENCES users(id),
  status text NOT NULL,
  created_at timestamptz NOT NULL DEFAULT now(),
  expires_at timestamptz NOT NULL
);
-- DB-level guarantee: an order can have only ONE open offer at a time
CREATE UNIQUE INDEX one_open_offer_per_order ON offers(order_id) WHERE status = 'OFFERED';
CREATE INDEX offers_rider_idx ON offers(rider_id, status);