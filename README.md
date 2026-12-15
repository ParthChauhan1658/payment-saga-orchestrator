# payment-saga-orchestrator

A saga orchestrator that pays one order across a chain of payment methods, built with Java 17,
Spring Boot 3, PostgreSQL and Redis. An order such as "₹200 from the wallet, then ₹300 from the card" is
authorized one step at a time, and **nothing is captured until every step has authorized**. If any step
is declined, or its service cannot be reached, the steps already authorized are voided in reverse order.
Retrying the same `POST /v1/orders` with the same `Idempotency-Key` does not run the saga twice, even when
50 copies arrive at once (while Redis is up; see [the lock](#the-lock-is-for-coordination-not-for-money-and-it-fails-open)).

It is three Spring Boot services in one Maven build: `orchestrator-service` (orders, the saga, the
Redis lock), and two interchangeable payment-method simulators, `wallet-service` and `card-service`
(a balance each, with `authorize` / `capture` / `void`). It is a portfolio project, not production
software and not a payment processor: no real gateway, no refunds, no authentication. See
[Scope and known gaps](#scope-and-known-gaps). The scenario, chaining several payment methods to pay one
order, is the one described in Razorpay's public post
[LinkedPayments: Building Payment Chains in a Microservices Architecture](https://dev.to/razorpaytech/linkedpayments-building-payment-chains-in-a-microservices-architecture-43ca);
this is my own implementation of the idea and does not claim to reproduce their system.

```mermaid
flowchart LR
    C["Client"] -->|"POST /v1/orders<br/>Idempotency-Key"| OC["OrderController<br/>validate, hash body"]
    OC --> OS["OrderService<br/>one order per key"]
    OS <-->|"orders, steps, saga_events<br/>(schema: orchestrator)"| PG[("PostgreSQL")]
    OS -->|"unfinished order"| L["OrderLock"]
    L <-->|"SET NX, 60 s TTL<br/>Lua compare-and-delete"| R[("Redis")]
    L --> SO["SagaOrchestrator"]
    SO -->|"authorize, capture, void,<br/>lookup by key"| W["wallet-service<br/>schema: wallet"]
    SO -->|"same contract"| CS["card-service<br/>schema: card"]
    W --> PG
    CS --> PG
```

The services share one PostgreSQL instance only for convenience, each in its own schema with its own
Flyway migrations and connection pool. They are reachable only over HTTP, which is the point: see
[Why a saga](#why-a-saga-and-not-one-transaction).

The order's life, as the code implements it:

```mermaid
stateDiagram-v2
    [*] --> INITIATED: order and steps created
    INITIATED --> AUTHORIZING: lock taken, saga starts
    AUTHORIZING --> AUTHORIZED: every step authorized
    AUTHORIZED --> CAPTURING
    CAPTURING --> CAPTURED: every step captured
    AUTHORIZING --> FAILED: a step declined, was refused,<br/>or got no answer
    FAILED --> COMPENSATING
    COMPENSATING --> COMPENSATED: every held step voided
    CAPTURED --> [*]
    COMPENSATED --> [*]
```

A step goes `PENDING → AUTHORIZED → CAPTURED`, or `AUTHORIZED → VOIDED` when compensated, or
`PENDING → FAILED` when it is the step that stopped the saga. `CAPTURING` and `COMPENSATING` are also where
an order is left if a capture or a void cannot be completed (see [stuck orders](#stuck-orders)).

## Concurrency testing

The most important test is [`ConcurrentOrderTest`](orchestrator-service/src/test/java/com/paymentsaga/orchestrator/ConcurrentOrderTest.java):
**50 threads, released together, send the same `POST /v1/orders` with the same idempotency key** to a real
server backed by real PostgreSQL and Redis, with the real wallet and card services running behind it. It
checks what actually happened in the services' own tables and in the orchestrator's calls to them, not
only what came back over HTTP.

It runs in two modes, because a test that only runs with the lock on cannot tell you what the lock is for.

- **Lock on.** Every response must be `201` or `409 request_in_progress`; every `201` is identical; the
  saga ran once (each service was asked once per step; the order has exactly one `ORDER_CREATED`,
  two `STEP_AUTHORIZED`, one `ORDER_AUTHORIZED`, two `STEP_CAPTURED` and one `ORDER_CAPTURED` event, in
  that order). One variant holds the winner inside the saga until all 49 others have been refused, so the overlap is
  certain and the result is exactly 1 × `201` and 49 × `409`; afterwards a client that got a `409` retries and
  is handed the finished result, unchanged, with no new service calls. The other fires the requests with no gating
  and accepts any mix of `201` and `409`.
- **Lock off.** The lock is replaced by a pass-through. To make sure the runs genuinely overlap, no run
  starts authorizing until all 50 have started, and none captures until all 50 have finished authorizing.
  Only the services' per-call idempotency is left.

### Results

`ConcurrentOrderTest` was run 12 times before the last two code changes and 5 times after them (3
targeted runs, which were also the lock-removed measurement below, and 2 full builds on JDK 17 and 25); every
run passed. The counts below are per run.

| Mode | Responses | Saga executions | Money moved | `STEP_AUTHORIZED` / `ORDER_CAPTURED` events |
|---|---|---|---|---|
| Lock on, winner held in the saga (3 tests) | 1 × `201`, 49 × `409` (asserted exactly) | 1 | once | 2 / 1 |
| Lock on, no gating (5 tests) | `201` or `409` (asserted); in the 70 repetitions where I recorded the split (all before the last two code changes, which do not touch the lock-on path), always 1 × `201` and 49 × `409` | 1 | once | 2 / 1 |
| Lock off, 50 overlapping runs, gated (1 test) | 50 × `201` | **50** | once | **100 / 50** |

"Money moved once" is read from the wallet and card services' own tables: one authorization per service for
the order, `CAPTURED`, with the account balance down by exactly the step amount. With the lock off the
saga ran fifty times and the money still moved once: that is what per-call idempotency buys. What only the
lock buys is that the saga ran once, with one set of events and one set of downstream calls.

**An earlier version of the lock-off test showed a further fault, and the final one does not.** The first
version held the runs together only at the start. In 8 runs of it, 7 had at least one response saying an
order that had already settled was still `capturing` (or even `authorized`), from 1 to 9 of the 50: a slow
run's "now capturing" had landed after a fast run's "captured", so the duplicates trampled each other's
status writes. With the second gate (no run captures until all have finished authorizing) it did not occur in
12 of 12 runs. I did not establish why; the gate probably keeps the runs in step, so the trampling is
timing-dependent rather than gone. I did not record statuses in the ungated measurement below. The test
accepts any of `captured`, `capturing` or `authorized`.

### What breaks when each layer is removed

A test that cannot fail proves nothing, so the layers were removed one at a time with temporary local
edits, reverted afterwards (these edits are not in the repository, so these rows are not reproducible from
it alone).

| Step | Removed | Result |
|---|---|---|
| 0 | nothing | as in the table above |
| 1 | the Redis lock, in `OrderService` | all 9 tests in `ConcurrentOrderTest` fail, re-measured on the final code (3 runs, 9 of 9 each time). 8 fail on the behaviour: 50 × `201` came back where exactly one was expected. The ninth, the lock-off ablation, fails only on its check that the lock was consulted; its behavioural assertions pass, as they do with the lock off by design. |
| 2 | and the services' per-call idempotency on `authorize`, with the lock off | 3 runs of the lock-off test. For one order, the wallet service held **50** authorization rows (should be 1). The wallet account held 100,000 and each step takes 20,000, so only 5 holds succeeded; of those, 4 were left outstanding (80,000) and 1 was voided or captured. The card service ended with 2 or 3 outstanding holds. In all three runs the order's status in the database was `COMPENSATED`. |

**Step 1, ungated, before and after a fix.** With the lock removed and nothing holding the runs together,
the first version of the code did the following in 5 runs: 2 got 50 × `201` and 3 got **`500`s (9, 17 and 27
of 50; one run also had a `503`)**. A duplicate that reached a step after another run had captured it
replayed the authorization as `CAPTURED`, and the saga took that for a decline and started compensating a
settling order. The voids were refused (a captured authorization cannot be voided), several runs wrote
`ORDER_FAILED`, and rebuilding the result then failed on the duplicate rows (`resultOf` used `.single()`).
The orders left behind were corrupted: of the six I inspected, three were `COMPENSATED` with both steps
`CAPTURED` (10, 27 and 36 `ORDER_FAILED` events) and one was `CAPTURED` with 18. The money was still right.

Two fixes followed. (1) `resultOf` takes the earliest `ORDER_FAILED` (deterministic, and stable as more
duplicates arrive) instead of throwing. (2) An authorize answer of `CAPTURED` is no longer taken for a decline: it means another run
of this order is further along, so this run adopts the step (recorded as `STEP_AUTHORIZED` with
`observed_status: CAPTURED`) and carries on, and its own captures replay. An answer of `VOIDED` means another
run is compensating, so this run stands down (`CONCURRENT_RUN_DETECTED`, then `409`) and does not
compensate a second time. The same reading applies when the answer comes from the lost-reply lookup.
The fixes did not change how many tests fail without the lock (9 of 9 before and after), but they changed how they
fail. Before, the lock-on tests failed with a mix of `201`s, `500`s and `503`s; now every request succeeds, and the
tests fail because the saga ran 50 times (50 × `201`, not 1). So the lock's job today is no longer to prevent
crashes and corrupted records, which the system now survives by itself, but to make the saga run once. I expected
the count to fall and it did not, because the tests assert exactly that. After the fixes the same measurement (lock removed, ungated, 3 runs of the class = 15 runs of 50) gave **50 ×
`201` every time: no `500`s**. All 18 orders left by those runs and the 3 gated ablations were `CAPTURED`
with both steps `CAPTURED`, none with an `ORDER_FAILED` event, and each service held one `CAPTURED`
authorization per order. In 13 of those 18 orders at least one run adopted an already-captured step (348
adoptions in all), so the new path is what was exercised. Not fully clean: with the lock off the saga still
runs many times, so the counts of events and downstream calls are still inflated; and a duplicate that
stands down leaves its own order row in whatever state the other run reached. This is a one-off measurement
on one machine, not a test, because it depends on timing; the two fixes themselves are covered
deterministically in `OrderIdempotencyTest`.

Step 2 is why the per-call idempotency is the money guarantee and the lock is not: remove the lock and the
money is still right; remove the idempotency and a duplicate saga takes money several times.

### Stuck orders

Compensation and capture can fail too, and the saga does not pretend otherwise.

- If a void cannot be completed, the order stays `COMPENSATING` and the client gets `503
  compensation_incomplete`. The other steps are still voided (the saga carries on past a failed void), and a
  `STEP_VOID_FAILED` and a `COMPENSATION_FAILED` event are written before the error is returned.
- If a capture cannot be completed after every step authorized, the order stays `CAPTURING`, the client
  gets `503 capture_incomplete`, and a `CAPTURE_FAILED` event is written. Steps already captured cannot be
  undone (there are no refunds), so the saga does not void the rest.
- A retry of a stuck order with the same key gets the same `503` and **runs nothing**. If a live run holds
  the order's lock, it gets `409 request_in_progress` instead. Nothing recovers a stuck order automatically
  (see [known gaps](#scope-and-known-gaps)).

The first two are tested end to end with injected faults
([`CompensationSagaTest`](orchestrator-service/src/test/java/com/paymentsaga/orchestrator/CompensationSagaTest.java)).
The retry behaviour for stuck orders is tested by setting an order's status directly in SQL
([`OrderIdempotencyTest`](orchestrator-service/src/test/java/com/paymentsaga/orchestrator/OrderIdempotencyTest.java)).

### The rest of the suite

150 tests, about a minute for the whole build locally on JDK 17.

- **Happy path and deferred capture**: every balance is checked in the services' own tables; the services
  are inspected at each authorize and at the first capture to show nothing is captured until every step
  has authorized.
- **Compensation**: a decline at step 1, 2 and last of 3; voids in reverse order; the hold released in the
  balance and not only marked `VOIDED`.
- **Failure injection**: the card service sits behind a small fault-injecting proxy
  ([`FaultyProxy`](orchestrator-service/src/test/java/com/paymentsaga/orchestrator/FaultyProxy.java)) that
  forwards to the real service except where a test says otherwise: a dropped connection, a reply lost *after*
  the service applied the request, a 503, a timeout. Each is tested for the retry, for compensation, and
  for a single fault being absorbed by the retry with the money moving once. That full matrix runs on
  `authorize`; `capture` and `void` are tested with the 503 and the lost-reply fault.
- **Order-level idempotency**: retry after capture, retry after compensation (byte-identical bodies, no
  service calls, no lock), re-serialized body, same key with a different body, duplicate while the lock is
  held, lock released afterwards.
- **Services**: each has its own contract and concurrency tests (50 parallel authorizes on one key, 50
  different keys against a balance with room for 10, capture racing void on one authorization).

## Design decisions

### Why a saga and not one transaction

The steps run in separate services. Each owns its balance and is reached only over HTTP; in a real system
each would be a different company's API, with no transaction the orchestrator could join. (Here they
happen to share one PostgreSQL instance, in separate schemas, to keep local setup simple. That does not
change the design: the orchestrator never sees their tables, and with separate databases there would be
nothing to wrap.) So no single ACID transaction can cover "debit the wallet, then debit the card", and a
failure halfway leaves a real hold at the first service that nothing will release unless something
compensates. A saga is the answer: a sequence of local steps, each with a compensating action, driven by an
orchestrator that records its progress.

### Deferred capture

Authorization places a hold; capture settles it. Running all authorizations first and capturing only once
every one has succeeded means the common failure, a step that cannot be afforded, is undone by a *void*,
which releases a hold, rather than by a refund, which this project does not implement and which would move
money back after it had moved. Steps captured earlier cannot be undone; this is why a capture that fails part-way
is reported as stuck instead of voided (see [stuck orders](#stuck-orders)).

### Per-call idempotency is the money guarantee

Every call to a payment-method service carries an idempotency key enforced by a database unique
constraint: `{order_id}:{sequence}` for authorize (the key the spec fixes), `…:capture` and `…:void` for
the others. A repeated call returns the first call's result, even after the balance has changed, and a
key reused with different parameters is refused. That is what makes it safe to retry a call whose reply
was lost, and it is why money stays right whatever happens to the orchestrator's own coordination. The
capture and void keys need a place to live, so each service has a small `authorization_operations` table
beside the spec's `authorizations`.

### The lock is for coordination, not for money, and it fails open

The Redis lock on the order id stops two runs of the saga working the same order at once. It uses a
`SET NX` with a TTL and releases with the same Lua compare-and-delete as payment-ledger-api (delete only if
the key still holds this holder's token, so a holder whose TTL has expired cannot delete the next holder's
lock). If Redis is unreachable the saga runs without it, as in Project 1: correctness never depended on it.
The TTL is 60 seconds, not Project 1's 10, because one saga can legitimately take longer (every call has a
1 s connect and 5 s read timeout and is tried twice). Nothing renews it.

### Why there is no database compare-and-set for starting the saga (a deliberate trade-off)

Project 1 had a database guarantee for free. Its unique constraint on `transactions.idempotency_key` both
made a double charge impossible and served as the response cache, so adding the Redis lock in front of it
cost nothing in what the tests could show: the ablation there ran the lock off and showed the database
holding the line.

The equivalent here would be a compare-and-set on the order's status, `UPDATE orders SET status =
'AUTHORIZING' WHERE id = ? AND status = 'INITIATED'`, so that only one request can start the saga whether
or not Redis is up. It would be a reasonable hardening, and it is **deliberately not there**. With it, the
lock-off ablation would report "1 saga execution" regardless of the lock, and the lock would become an
invisible optimization the tests could no longer tell from nothing. As it is, the ablation shows what each
layer buys: per-step idempotency keeps the money safe either way, and the lock is what keeps the saga from
running fifty times, with fifty copies of its events, fifty sets of downstream calls, and the status
trampling described above. What the compare-and-set would add is exactly the avoidance of duplicate saga
executions. Leaving it out is a trade of orchestration hygiene for a design where the lock does something
demonstrable, not an oversight, and a production system would probably want both.

### Three kinds of failure, one response

A step can fail three ways, and the saga tells them apart:

- **Declined**: the service answers `200` with `status: FAILED`. An expected business outcome.
- **Rejected**: the service answers a 4xx (for example, no such account). Definitive, so not retried.
- **Unavailable**: no connection, a timeout, a 5xx or an unreadable reply. Tried once more with the same
  key (and no more: no backoff, no further attempts), then treated as a failure.

All three start compensation of every step already holding funds, and all three end in the same client
response when compensation succeeds: `200`, `status: "compensated"`, `failed_step`, and a `failure_reason`
of `declined`, `rejected` or `unavailable`. A `5xx` is reserved for compensation or capture itself failing.

### Finding a hold whose reply was lost

If both attempts at an authorize get no answer, the service may still have applied the first or second
one, and the saga has no authorization id to void. So before giving up it asks the service
(`GET /v1/authorizations/by-key/{key}`, which returns the authorization created under that key, if any):
a found hold is recorded on the step and voided like any other; "not found" means nothing was placed; a
found decline is reported as a decline. The `STEP_FAILED` event says which, with `resolution:
hold_found`, `not_applied` or `declined`. Only if that lookup also cannot be completed (or reports a status that
cannot be explained, such as `CAPTURED`) is the event stamped `outcome_unknown: true`. This is tested for the case that motivated it: the first attempt never
arrives, the second is applied and its reply is lost, and the saga finds and voids the hold.

### No database transaction is held across an HTTP call

Every change to an order (a step authorized, a status moved, an event written) is its own short
transaction, committed before the next call goes out. A crash therefore leaves an order showing how
far the saga got, to within the one call that was in flight, and no connection waits on a remote service.

### Order-level idempotency

The same pattern as Project 1's charge endpoint: `INSERT … ON CONFLICT (idempotency_key) DO NOTHING`
decides who creates the order; a SHA-256 of the canonical request body (keys sorted, whitespace
removed) tells a retry from a different request using the same key (`422`); and a finished order's
response is rebuilt from what was recorded, so a retry after the fact returns the identical body without
taking the lock or calling any service. A compensated order's failed step and reason come from its
`ORDER_FAILED` event. For an unfinished order the lock decides: held by another run, the request gets
`409`; free, the order is re-read first, since it may have finished a moment ago.

## How this compares to the other two projects

Three projects, three different concurrency problems, and a different correct solution to each. The
common thread is that the right tool depends on what is being shared and where the truth lives.

| | orderbook-engine | payment-ledger-api | payment-saga-orchestrator |
|---|---|---|---|
| **What must stay consistent** | One price-time-ordered view of the book, so every order sees the same sequence of events | One charge per idempotency key, and balanced books | One outcome for an order that spans several independent systems |
| **Where the shared state lives** | In memory, in one process | In one PostgreSQL database | In several services, each with its own data, reachable only over HTTP |
| **Concurrency model** | Single writer: many threads publish to an LMAX Disruptor ring buffer and one matching thread owns the book, with no locks on the matching path (the repo also keeps a CAS-based lock-free book as a measured comparison) | A database transaction per charge, with a unique constraint as the guarantee and a Redis lock in front | A saga: local steps with compensating actions, per-call idempotency at every service, and a Redis lock for coordination |
| **What makes it correct** | Only one thread ever mutates the book, so there is nothing to race on | The unique constraint on the idempotency key and a deferred balance trigger, inside one ACID transaction | Idempotent calls plus compensation; there is no transaction to lean on |
| **Role of Redis** | none | An optimization; the constraint is the truth | An optimization; per-call idempotency is the truth |
| **Failure model** | A crash loses the in-memory book; open limit orders are reloaded from the database on startup | A request can fail or repeat; each charge's transaction either commits whole or not at all | A step can fail or vanish halfway; progress and partial results must be recorded and undone |
| **Cost of the guarantee** | Everything serializes through one matching thread (in its benchmarks no concurrent design beat the single-threaded book on that workload) | A transaction per charge, and a unique index on the idempotency key | Latency, orchestration state, a recovery story that is partly left to operators |
| **What the concurrency test shows** | The matching engine under many producers | 50 duplicates, one transaction, with each layer removed in turn | 50 duplicates, one saga run; and what happens to the money when the lock, then the idempotency, is removed |

The progression is the point. When the shared thing is one process's memory, take away the sharing: one
writer. When it is one database, let the database arbitrate: a constraint inside a transaction. When it is
several systems that share no transaction, you can no longer prevent a half-done state, so you make every
step safely repeatable and every step undoable, and you design for the cases where even that cannot be
completed.

## Scope and known gaps

This is a portfolio project, deliberately scoped to the saga, locking and compensation problems. The gaps
below are scoping choices or inherent limits rather than oversights; each is something you would add or
accept before real money flowed through it.

### Inherent limits and stuck states

- **Stuck orders need an operator.** An order left in `COMPENSATING` or `CAPTURING` (a void or capture
  that could not be completed) is never recovered automatically: there is no recovery job, and a retry
  with the same key returns the same `503` without trying again. The holds that remain are real. The
  `STEP_VOID_FAILED` and `CAPTURE_FAILED` events say which; finishing the work today means calling the
  service's `void` or `capture` directly. A scheduled recovery job is the missing piece.
- **If the lookup also fails, an outcome is unknown.** When both authorize attempts get no answer *and* the
  lookup by key cannot be completed either, a hold may exist that the saga never learned about and cannot
  void. The `STEP_FAILED` event is stamped `outcome_unknown: true` so it can be found and reconciled by
  hand. This is the genuine last resort; the ordinary lost-reply case is resolved by the lookup.
- **A slow request is not the same as a lost one.** The lookup can say "no such authorization" while the
  original request is still being processed by a slow service, which may then apply it. The caller cannot
  close that window, only the service or a later reconciliation can.
- **No lock renewal.** If a saga outlasts the 60 s TTL, the lock lapses and a duplicate could start. A
  normal saga is far shorter, but with ten steps each timing out and retried the worst case
  is over a minute. Per-call idempotency is what limits the damage.
- **The lock fails open.** If Redis is down, a duplicate of an order that is mid-run in `AUTHORIZED`,
  `CAPTURING`, `FAILED` or `COMPENSATING` gets a `503 …_incomplete` rather than `409`, because nothing says it
  is live. It clears once the first run finishes. Duplicates arriving while an order is `INITIATED` or
  `AUTHORIZING` would run the saga again.
- **Without the lock, duplicates run the saga several times.** The money is safe (per-call idempotency), and
  since the fixes described under [what breaks](#what-breaks-when-each-layer-is-removed) a duplicate no longer
  fails or compensates an order another run has settled; what remains is wasted work and inflated event
  counts. The same would follow if the lock lapsed mid-saga (no renewal) or Redis were down.
- **Retrying a never-started order re-runs it.** An order found `INITIATED` or `AUTHORIZING` with nobody
  holding the lock is run (or resumed) by the next request with that key. That is safe because every call
  is idempotent, but it is the saga's only form of recovery.

### Deliberately out of scope

- **No refunds, only voids.** A captured step cannot be undone.
- **No authentication or authorization.** Every endpoint is open.
- **No account-creation endpoint.** Accounts exist only because SQL creates them; the demo uses
  `scripts/seed-demo.sql`. Account ids must be of the form `acc_<uuid>`; the services refuse anything else (the
  spec's `acc_wallet_1` example would be refused, and the order would end `compensated` with reason `rejected`).
- **Currency is recorded but never checked.** The order's currency is stored; the services do not compare it
  with their accounts' currency.
- **No `GET /v1/orders/{id}`.** An order can be read only by repeating the `POST`.
- **Hardcoded service URLs**, no discovery or gateway, and no retry beyond one.
- **Committed dev-only credentials.** `saga` / `saga` appears in `docker-compose.yml` and the service
  configs.
- **No rate limiting, metrics or tracing.**

## Running locally

You need JDK 17 or newer and Docker. The project targets Java 17 and CI is configured to build it on Temurin 17;
the full suite has been run on JDK 17 and JDK 25 locally. PostgreSQL and Redis run on ports 5434 and 6381, chosen not to
collide with payment-ledger-api (5433 and 6380); set `SAGA_DB_PORT` and `SAGA_REDIS_PORT` to change them.
The services listen on 8090 (orchestrator), 8091 (wallet) and 8092 (card).

```bash
docker compose up -d --wait     # PostgreSQL 17 (saga and saga_test databases) and Redis 7
./mvnw verify                   # build every module and run all tests
```

The orchestrator's tests start the real wallet and card services in-process, so no other service needs
to be running. To run the three services yourself, start each in its own terminal after `verify`:

```bash
java -jar wallet-service/target/wallet-service-0.1.0-SNAPSHOT-exec.jar
java -jar card-service/target/card-service-0.1.0-SNAPSHOT-exec.jar
java -jar orchestrator-service/target/orchestrator-service-0.1.0-SNAPSHOT.jar
```

Then create the demo accounts and place an order:

```bash
docker compose exec -T postgres psql -U saga -d saga < scripts/seed-demo.sql

curl -i -X POST localhost:8090/v1/orders \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-order-1' \
  -d '{"total_amount": 50000, "currency": "inr", "steps": [
        {"payment_method": "wallet", "amount": 20000, "account_id": "acc_11111111-1111-1111-1111-111111111111"},
        {"payment_method": "card",   "amount": 30000, "account_id": "acc_22222222-2222-2222-2222-222222222222"}]}'
```

Send it twice and the second returns the identical response without moving money again. Reuse the key
with a different body and it returns `422`. Put `300000` on the card step (and `320000` as the total) with a
new key to see a declined step and a `compensated` response. On PowerShell, put the JSON in a file and use
`curl.exe ... -d '@order.json'`, because PowerShell's quoting breaks inline JSON.

CI (`.github/workflows/ci.yml`) runs `./mvnw verify` on every push against PostgreSQL and Redis service
containers configured like `docker-compose.yml`.

## API

`POST /v1/orders`, header `Idempotency-Key`:

```json
{ "total_amount": 50000, "currency": "inr",
  "steps": [ { "payment_method": "wallet", "amount": 20000, "account_id": "acc_…" },
             { "payment_method": "card",   "amount": 30000, "account_id": "acc_…" } ] }
```

| Response | When |
|---|---|
| `201` `{order_id, status: "captured", steps, …}` | every step authorized and captured |
| `200` `{order_id, status: "compensated", failed_step, failure_reason, steps, …}` | a step failed and every held step was voided |
| `400 invalid_request` | malformed body, step amounts not adding to the total, missing key |
| `409 request_in_progress` | another run holds the order's lock |
| `422 idempotency_key_reused_with_different_params` | the key belongs to an order made from a different body |
| `503 compensation_incomplete` / `capture_incomplete` | the order is stuck; see [stuck orders](#stuck-orders) |

wallet-service and card-service share one contract: `POST /v1/authorize`, `/v1/capture`, `/v1/void`, and
`GET /v1/authorizations/by-key/{idempotency_key}`. A declined authorize is `200` with `status: FAILED`.
