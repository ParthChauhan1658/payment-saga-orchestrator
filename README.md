# payment-saga-orchestrator

This pays one order across a chain of payment methods. Say an order is ₹200 from a wallet and then ₹300
from a card. The orchestrator authorizes the steps one at a time, and nothing gets captured until every
step has authorized. If a step is declined, or its service can't be reached, the steps that already hold
money are voided in reverse order. It's Java 17, Spring Boot 3, PostgreSQL and Redis.

Sending the same `POST /v1/orders` with the same `Idempotency-Key` doesn't run the saga twice, even when
50 copies arrive at once (as long as Redis is up; see [the lock](#the-lock-is-for-coordination-not-for-money-and-it-fails-open)).

There are three Spring Boot services in one Maven build. `orchestrator-service` owns orders, the saga and
the Redis lock. `wallet-service` and `card-service` are two interchangeable payment-method simulators, each
with a balance and `authorize` / `capture` / `void`. This is a portfolio project and not a payment
processor: no real gateway, no refunds, no authentication. [Scope and known gaps](#scope-and-known-gaps)
has the rest. The scenario comes from Razorpay's public post
[LinkedPayments: Building Payment Chains in a Microservices Architecture](https://dev.to/razorpaytech/linkedpayments-building-payment-chains-in-a-microservices-architecture-43ca).
The implementation is mine, and I'm not claiming it matches their system.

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

All three services share one PostgreSQL instance, but only to keep local setup simple. Each has its own
schema, its own Flyway migrations and its own connection pool, and the orchestrator can only reach the
other two over HTTP. That's the whole point; see [Why a saga](#why-a-saga-and-not-one-transaction).

This is the order's life as the code implements it:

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

A step goes `PENDING → AUTHORIZED → CAPTURED`. If it's compensated it goes `AUTHORIZED → VOIDED`, and the
step that stopped the saga goes `PENDING → FAILED`. An order can also get stuck in `CAPTURING` or
`COMPENSATING` when a capture or a void can't be completed (see [stuck orders](#stuck-orders)).

## Concurrency testing

The test I care about most is [`ConcurrentOrderTest`](orchestrator-service/src/test/java/com/paymentsaga/orchestrator/ConcurrentOrderTest.java).
It releases 50 threads at once, all sending the same `POST /v1/orders` with the same idempotency key, to a
real server backed by real PostgreSQL and Redis. The real wallet and card services run behind it. The test
looks at what actually happened in the services' own tables and in the orchestrator's calls to them, not
just at what came back over HTTP.

It runs in two modes. A test that only ever runs with the lock on can't tell you what the lock is for.

With the lock on, every response has to be `201` or `409 request_in_progress`, and every `201` has to be
identical. The saga must have run once: each service is asked once per step, and the order has exactly one
`ORDER_CREATED`, two `STEP_AUTHORIZED`, one `ORDER_AUTHORIZED`, two `STEP_CAPTURED` and one `ORDER_CAPTURED`
event, in that order. One variant keeps the winner inside the saga until all 49 others have been turned
away, so the overlap is guaranteed and the result is exactly 1 × `201` and 49 × `409`. Afterwards a client
that got a `409` retries and gets the finished result back unchanged, with no new service calls. The other
variant just fires the requests with no gating and accepts any mix of `201` and `409`.

With the lock off, the lock is replaced by a pass-through, so only the services' per-call idempotency is
left. To make sure the runs really overlap, no run starts authorizing until all 50 have started, and none
captures until all 50 have finished authorizing.

### Results

I ran `ConcurrentOrderTest` 12 times before the last two code changes and 5 times after them (3 targeted
runs, which were also the lock-removed measurement below, plus 2 full builds on JDK 17 and 25). Every run
passed. The counts below are per run.

| Mode | Responses | Saga executions | Money moved | `STEP_AUTHORIZED` / `ORDER_CAPTURED` events |
|---|---|---|---|---|
| Lock on, winner held in the saga (3 tests) | 1 × `201`, 49 × `409` (asserted exactly) | 1 | once | 2 / 1 |
| Lock on, no gating (5 tests) | `201` or `409` (asserted); in the 70 repetitions where I recorded the split (all before the last two code changes, which do not touch the lock-on path), always 1 × `201` and 49 × `409` | 1 | once | 2 / 1 |
| Lock off, 50 overlapping runs, gated (1 test) | 50 × `201` | **50** | once | **100 / 50** |

"Money moved once" is read from the wallet and card services' own tables: one authorization per service
for the order, `CAPTURED`, with the account balance down by exactly the step amount. With the lock off the
saga ran fifty times and the money still moved once. That's what per-call idempotency buys. What only the
lock buys is that the saga runs once, with one set of events and one set of downstream calls.

There's one more thing I saw with an earlier version of the lock-off test that the final version doesn't
show. The first version only held the runs together at the start. In 8 runs of it, 7 had at least one
response saying an order that had already settled was still `capturing` (or even `authorized`), from 1 to
9 of the 50. A slow run's "now capturing" had landed after a fast run's "captured", so the duplicates were
trampling each other's status writes. With the second gate (no run captures until all have finished
authorizing) it didn't happen in 12 of 12 runs. I never worked out why. My guess is the gate keeps the
runs in step, which would mean the trampling still exists and is just timing-dependent. I didn't record
statuses in the ungated measurement below. The test accepts `captured`, `capturing` or `authorized`.

### What breaks when each layer is removed

A test that can't fail proves nothing, so I removed the layers one at a time with temporary local edits and
reverted them afterwards. Those edits aren't in the repository, so you can't reproduce these rows from it
alone.

| Step | Removed | Result |
|---|---|---|
| 0 | nothing | as in the table above |
| 1 | the Redis lock, in `OrderService` | all 9 tests in `ConcurrentOrderTest` fail, re-measured on the final code (3 runs, 9 of 9 each time). 8 fail on the behaviour: 50 × `201` came back where exactly one was expected. The ninth, the lock-off ablation, fails only on its check that the lock was consulted; its behavioural assertions pass, as they do with the lock off by design. |
| 2 | and the services' per-call idempotency on `authorize`, with the lock off | 3 runs of the lock-off test. For one order, the wallet service held **50** authorization rows (should be 1). The wallet account held 100,000 and each step takes 20,000, so only 5 holds succeeded; of those, 4 were left outstanding (80,000) and 1 was voided or captured. The card service ended with 2 or 3 outstanding holds. In all three runs the order's status in the database was `COMPENSATED`. |

Step 1 is the interesting one, so here is the longer story. With the lock removed and nothing holding
the runs together, the first version of the code did this in 5 runs: 2 got 50 × `201` and 3 got `500`s
(9, 17 and 27 of 50, and one of those runs also had a `503`). A duplicate that reached a step after
another run had already captured it got the authorization replayed as `CAPTURED`. The saga read that as a
decline and started compensating an order that was in the middle of settling. The voids were refused,
because you can't void a captured authorization. Several runs wrote `ORDER_FAILED`, and then rebuilding the
result blew up on the duplicate rows, because `resultOf` used `.single()`. The orders it left behind were
corrupted. Of the six I looked at, three were `COMPENSATED` with both steps `CAPTURED` (with 10, 27 and 36
`ORDER_FAILED` events), and one was `CAPTURED` with 18. The money was still right.

I made two fixes. First, `resultOf` now takes the earliest `ORDER_FAILED` instead of throwing, which is
deterministic and doesn't change as more duplicates arrive. Second, an authorize answer of `CAPTURED` is no
longer treated as a decline. It means another run of this order is further along, so this run adopts the
step (recorded as `STEP_AUTHORIZED` with `observed_status: CAPTURED`), carries on, and its own captures
replay. An answer of `VOIDED` means another run is compensating, so this run stands down
(`CONCURRENT_RUN_DETECTED`, then `409`) and doesn't compensate a second time. The same reading applies when
the answer comes from the lost-reply lookup.

The fixes didn't change how many tests fail without the lock (9 of 9 before and after), but they changed
how they fail. Before, the lock-on tests failed with a mix of `201`s, `500`s and `503`s. Now every request
succeeds, and the tests fail because the saga ran 50 times (50 × `201`, not 1). So today the lock's job
isn't to prevent crashes and corrupted records, because the system now survives those on its own. Its job
is to make the saga run once. I expected the failure count to drop and it didn't, but that's because the
tests assert exactly that.

After the fixes I repeated the same measurement: lock removed, ungated, 3 runs of the class, so 15 runs of
50. Every one gave 50 × `201`, with no `500`s. All 18 orders left by those runs and the 3 gated ablations
were `CAPTURED` with both steps `CAPTURED`, none had an `ORDER_FAILED` event, and each service held one
`CAPTURED` authorization per order. In 13 of those 18 orders at least one run adopted an already-captured
step (348 adoptions in all), so the new path really was exercised.

It's still not fully clean. With the lock off the saga still runs many times, so the event counts and
downstream calls are inflated. A duplicate that stands down also leaves its own order row in whatever
state the other run reached. And this is a one-off measurement on one machine, not a test, because it
depends on timing. The two fixes themselves are covered deterministically in `OrderIdempotencyTest`.

Step 2 is why per-call idempotency is the money guarantee and the lock isn't. Remove the lock and the
money is still right. Remove the idempotency and a duplicate saga takes money several times.

### Stuck orders

Compensation and capture can fail too, and the saga doesn't hide that.

If a void can't be completed, the order stays `COMPENSATING` and the client gets `503
compensation_incomplete`. The other steps still get voided, because the saga carries on past a failed void,
and a `STEP_VOID_FAILED` and a `COMPENSATION_FAILED` event are written before the error goes back.

If a capture can't be completed after every step has authorized, the order stays `CAPTURING`, the client
gets `503 capture_incomplete`, and a `CAPTURE_FAILED` event is written. Steps that were already captured
can't be undone (there are no refunds), so the saga doesn't void the rest.

Retrying a stuck order with the same key gets the same `503` and runs nothing. If a live run holds the
order's lock, you get `409 request_in_progress` instead. Nothing recovers a stuck order automatically (see
[known gaps](#scope-and-known-gaps)).

The first two cases are tested end to end with injected faults in
[`CompensationSagaTest`](orchestrator-service/src/test/java/com/paymentsaga/orchestrator/CompensationSagaTest.java).
The retry behaviour for stuck orders is tested by setting an order's status directly in SQL, in
[`OrderIdempotencyTest`](orchestrator-service/src/test/java/com/paymentsaga/orchestrator/OrderIdempotencyTest.java).
That's a shortcut, not a real crash.

### The rest of the suite

There are 150 tests, and the whole build takes about a minute locally on JDK 17.

- **Happy path and deferred capture.** Every balance is checked in the services' own tables. The services
  are inspected at each authorize and at the first capture, to show nothing is captured until every step
  has authorized.
- **Compensation.** A decline at step 1, 2 and the last of 3; voids in reverse order; the hold actually
  released in the balance, not just marked `VOIDED`.
- **Failure injection.** The card service sits behind a small fault-injecting proxy
  ([`FaultyProxy`](orchestrator-service/src/test/java/com/paymentsaga/orchestrator/FaultyProxy.java)) that
  forwards to the real service unless a test says otherwise: a dropped connection, a reply lost *after*
  the service applied the request, a 503, a timeout. Each is tested for the retry, for compensation, and
  for a single fault being absorbed by the retry with the money moving once. That full matrix runs on
  `authorize`; `capture` and `void` get the 503 and the lost-reply fault.
- **Order-level idempotency.** Retry after capture, retry after compensation (byte-identical bodies, no
  service calls, no lock), a re-serialized body, the same key with a different body, a duplicate while the
  lock is held, and the lock released afterwards.
- **Services.** Each has its own contract and concurrency tests: 50 parallel authorizes on one key, 50
  different keys against a balance with room for 10, and capture racing void on one authorization.

## Design decisions

### Why a saga and not one transaction

The steps run in separate services. Each owns its balance and you can only reach it over HTTP. In a real
system each would be a different company's API, and there'd be no transaction the orchestrator could join.
(Here they happen to share one PostgreSQL instance, in separate schemas, because it keeps local setup
simple. It doesn't change the design. The orchestrator never sees their tables, and with separate
databases there would be nothing to wrap.) So no single ACID transaction can cover "debit the wallet, then
debit the card". If it fails halfway, there's a real hold sitting at the first service, and nothing
releases it unless something compensates. A saga is the answer to that: local steps, each with a
compensating action, driven by an orchestrator that records its progress.

### Deferred capture

Authorization places a hold and capture settles it. I run every authorization first and capture only once
they've all succeeded. That way the common failure, a step that can't be afforded, gets undone by a void,
which just releases a hold. The alternative is a refund, which moves money back after it has moved, and
this project doesn't implement refunds. The flip side is that steps captured earlier can't be undone,
which is why a capture that fails part-way is reported as stuck instead of voided (see
[stuck orders](#stuck-orders)).

### Per-call idempotency is the money guarantee

Every call to a payment-method service carries an idempotency key that a database unique constraint
enforces. Authorize uses `{order_id}:{sequence}` (the key the spec fixes), and capture and void use `…:capture`
and `…:void`. A repeated call returns the first call's result, even after the balance has changed, and a
key reused with different parameters is refused. That's what makes it safe to retry a call whose reply
was lost, and it's why the money stays right whatever happens to the orchestrator's own coordination. The
capture and void keys need somewhere to live, so each service has a small `authorization_operations` table
next to the spec's `authorizations`.

### The lock is for coordination, not for money, and it fails open

The Redis lock on the order id stops two runs of the saga from working the same order at once. It's a
`SET NX` with a TTL, and it's released with the same Lua compare-and-delete as payment-ledger-api: delete
only if the key still holds this holder's token, so a holder whose TTL has expired can't delete the next
holder's lock. If Redis is unreachable the saga just runs without it, same as in Project 1, because
correctness never depended on it. The TTL is 60 seconds here, not Project 1's 10, because one saga can
legitimately take longer (every call has a 1 s connect and 5 s read timeout and is tried twice). Nothing
renews it.

### Why there is no database compare-and-set for starting the saga

This is a deliberate trade-off, so I want to explain it properly.

Project 1 got a database guarantee for free. Its unique constraint on `transactions.idempotency_key` made a
double charge impossible and also served as the response cache. Putting the Redis lock in front of it cost
nothing in what the tests could show, and the ablation there ran with the lock off and showed the database
holding the line.

The equivalent here would be a compare-and-set on the order's status, `UPDATE orders SET status =
'AUTHORIZING' WHERE id = ? AND status = 'INITIATED'`, so only one request can ever start the saga, with or
without Redis. That would be a reasonable hardening, and I left it out on purpose. I haven't built it, so
this part is reasoning and not a measurement: with it in, the lock-off ablation would report one saga
execution whether or not the lock existed, and the lock would turn into an invisible optimization that the
tests couldn't tell apart from nothing. As it stands, the ablation shows what each layer buys. Per-step
idempotency keeps the money safe either way. The lock is what keeps the saga from running fifty times, with
fifty copies of its events, fifty sets of downstream calls, and the status trampling described above. A
compare-and-set would buy exactly the avoidance of those duplicate runs. So I traded some orchestration
hygiene for a design where the lock does something you can demonstrate. It isn't an oversight, and a
production system would probably want both.

### Three kinds of failure, one response

A step can fail in three ways, and the saga tells them apart. A decline is the service answering `200` with
`status: FAILED`, an expected business outcome. A rejection is a 4xx (no such account, say), which is
definitive, so it isn't retried. Unavailable covers no connection, a timeout, a 5xx or an unreadable reply.
That one is tried once more with the same key, with no backoff and no further attempts, and then treated as
a failure.

All three start compensation of every step already holding funds, and all three end in the same client
response when compensation succeeds: `200`, `status: "compensated"`, `failed_step`, and a `failure_reason`
of `declined`, `rejected` or `unavailable`. A `5xx` is reserved for compensation or capture itself failing.

### Finding a hold whose reply was lost

If both attempts at an authorize get no answer, the service may still have applied the first or the
second, and then the saga has no authorization id to void. So before giving up it asks the service
(`GET /v1/authorizations/by-key/{key}`, which returns the authorization created under that key, if there is
one). A hold that's found gets recorded on the step and voided like any other. "Not found" means nothing was
placed. A found decline is reported as a decline. The `STEP_FAILED` event says which happened, with
`resolution: hold_found`, `not_applied` or `declined`. Only if that lookup can't be completed either (or
reports a status that can't be explained, such as `CAPTURED`) does the event get stamped
`outcome_unknown: true`. There's a test for the case that motivated all this: the first attempt never
arrives, the second is applied and its reply is lost, and the saga finds and voids the hold.

### No database transaction is held across an HTTP call

Every change to an order (a step authorized, a status moved, an event written) is its own short
transaction, committed before the next call goes out. If the process crashes, the order shows how far the
saga got, to within the one call that was in flight. And no database connection sits waiting on a remote
service.

### Order-level idempotency

It's the same pattern as Project 1's charge endpoint. `INSERT … ON CONFLICT (idempotency_key) DO NOTHING`
decides who creates the order. A SHA-256 of the canonical request body (keys sorted, whitespace removed)
tells a retry from a different request using the same key, which gets `422`. A finished order's response
is rebuilt from what was recorded, so a retry after the fact returns the identical body without taking the
lock or calling any service. For a compensated order, the failed step and reason come from its
`ORDER_FAILED` event. For an unfinished order the lock decides: if another run holds it, the request gets
`409`, and if it's free the order is re-read first, since it may have finished a moment ago.

## How this compares to the other two projects

I've now built three things with three different concurrency problems, and each one needed a different
solution. What changes is what's being shared and where the truth lives.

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

If the shared thing is one process's memory, take away the sharing and use one writer. If it's one
database, let the database arbitrate with a constraint inside a transaction. If it's several systems with
no shared transaction, you can't prevent a half-done state any more. So you make every step safe to repeat
and every step possible to undo, and you plan for the cases where even that can't be completed.

## Scope and known gaps

This is a portfolio project, scoped to the saga, locking and compensation problems. The gaps below are
scoping choices or limits that come with the design, not things I forgot. Each one is something you'd add,
or accept, before real money flowed through it.

### Inherent limits and stuck states

- **Stuck orders need an operator.** An order left in `COMPENSATING` or `CAPTURING` (a void or capture
  that couldn't be completed) is never recovered automatically. There's no recovery job, and a retry with
  the same key returns the same `503` without trying again. The holds that remain are real. The
  `STEP_VOID_FAILED` and `CAPTURE_FAILED` events say which, and finishing the work today means calling the
  service's `void` or `capture` directly. A scheduled recovery job is the missing piece.
- **If the lookup also fails, the outcome is unknown.** When both authorize attempts get no answer and the
  lookup by key can't be completed either, a hold may exist that the saga never learned about and can't
  void. The `STEP_FAILED` event is stamped `outcome_unknown: true` so it can be found and reconciled by
  hand. This is the real last resort. The ordinary lost-reply case is resolved by the lookup.
- **A slow request is not the same as a lost one.** The lookup can say "no such authorization" while the
  original request is still being processed by a slow service, which may then apply it. The caller can't
  close that window. Only the service, or a later reconciliation, can.
- **No lock renewal.** If a saga outlasts the 60 s TTL, the lock lapses and a duplicate could start. A
  normal saga is far shorter, but with ten steps each timing out and retried the worst case is over a
  minute. Per-call idempotency is what limits the damage.
- **The lock fails open.** If Redis is down, a duplicate of an order that's mid-run in `AUTHORIZED`,
  `CAPTURING`, `FAILED` or `COMPENSATING` gets a `503 …_incomplete` instead of a `409`, because nothing
  says it's live. That clears once the first run finishes. Duplicates arriving while an order is
  `INITIATED` or `AUTHORIZING` would run the saga again.
- **Without the lock, duplicates run the saga several times.** The money is safe (per-call idempotency).
  Since the fixes described under [what breaks](#what-breaks-when-each-layer-is-removed), a duplicate no
  longer fails or compensates an order another run has settled. What's left is wasted work and inflated
  event counts. The same would happen if the lock lapsed mid-saga (no renewal) or Redis were down.
- **Retrying a never-started order re-runs it.** An order found `INITIATED` or `AUTHORIZING` with nobody
  holding the lock gets run (or resumed) by the next request with that key. That's safe because every
  call is idempotent, but it's the saga's only form of recovery.

### Deliberately out of scope

- **No refunds, only voids.** A captured step can't be undone.
- **No authentication or authorization.** Every endpoint is open.
- **No account-creation endpoint.** Accounts exist only because SQL creates them; the demo uses
  `scripts/seed-demo.sql`. Account ids must look like `acc_<uuid>`, and the services refuse anything else.
  The spec's `acc_wallet_1` example would be refused, and the order would end `compensated` with reason
  `rejected`.
- **Currency is recorded but never checked.** The order's currency is stored, but the services don't
  compare it with their accounts' currency.
- **No `GET /v1/orders/{id}`.** You can only read an order by repeating the `POST`.
- **Hardcoded service URLs**, no discovery or gateway, and no retry beyond one.
- **Committed dev-only credentials.** `saga` / `saga` appears in `docker-compose.yml` and the service
  configs.
- **No rate limiting, metrics or tracing.**

## Running locally

You need JDK 17 or newer and Docker. The project targets Java 17 and CI is configured to build it on
Temurin 17. I've run the full suite on JDK 17 and JDK 25 locally. PostgreSQL and Redis run on ports 5434
and 6381, picked so they don't collide with payment-ledger-api (5433 and 6380); set `SAGA_DB_PORT` and
`SAGA_REDIS_PORT` to change them. The services listen on 8090 (orchestrator), 8091 (wallet) and 8092 (card).

```bash
docker compose up -d --wait     # PostgreSQL 17 (saga and saga_test databases) and Redis 7
./mvnw verify                   # build every module and run all tests
```

The orchestrator's tests start the real wallet and card services in-process, so nothing else needs to be
running. To run the three services yourself, start each in its own terminal after `verify`:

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

Send it twice and the second call returns the identical response without moving money again. Reuse the key
with a different body and you get `422`. To see a declined step and a `compensated` response, use a new key
and put `300000` on the card step (with `320000` as the total). On PowerShell, put the JSON in a file and use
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
