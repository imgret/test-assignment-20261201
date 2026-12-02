# Notification dispatch service

A Java 25 / Spring Boot 4.2 service implementing the functionality from the legacy notification service with
safeguards mentioned in [legacy\README.md](../legacy/README.md). Delivery is **simulated**, not integrated with
email, SMS, or push providers. The notification controller exposes only `send`, `history`, and `latest` endpoints.

## Run

From the `modern` directory, with JDK 25 installed:

```powershell
.\gradlew.bat test
.\gradlew.bat bootRun
```

The API listens on `http://localhost:8080`. To build and run the executable JAR:

```powershell
.\gradlew.bat build
java -jar .\build\libs\demo-0.0.1-SNAPSHOT.jar
```

## API

| Method | Path | Successful response |
|---|---|---|
| POST | `/api/notifications/send` | 200, completed transaction with notification details |
| GET | `/api/notifications/history` | 200, page of transactions with notification details |
| GET | `/api/notifications/latest` | 200, latest transaction with notification details; empty body if none |

```powershell
$body = @{ type = 'EMAIL'; target = 'buyer@example.com'; payload = 'hello' } | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/notifications/send -ContentType 'application/json' -Body $body
Invoke-RestMethod 'http://localhost:8080/api/notifications/history?page=0&size=20'
Invoke-RestMethod http://localhost:8080/api/notifications/latest
```

`type` is required and must be EMAIL, SMS, or PUSH after locale-independent
trimming and uppercasing. Missing, null, blank, and unsupported types return 400
before processing or persistence. `target` is mandatory, trimmed during processing, and limited to 255 characters.
Payload is required and must be non-null; an empty string is allowed. Payload content is preserved without modification.

Send and latest return this transaction-centric shape (IDs and hash shown as illustrative values):

```json
{
  "id": "01a235fb-2f37-7460-b62f-4b8426726204",
  "status": "SENT",
  "blocked": false,
  "message": "SENT",
  "createdAt": "2026-12-01T12:00:00Z",
  "updatedAt": "2026-12-01T12:00:01Z",
  "notification": {
    "id": "01a235fb-50f7-74ed-83b0-c6b96742d1b1",
    "type": "EMAIL",
    "target": "buyer@example.com",
    "payload": "hello",
    "hash": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
  }
}
```

History accepts zero-based `page` (default 0) and `size` (default 20).
Negative pages, out-of-range sizes, and non-integer values return 400. 
Ordering is by `created_at` descending; order among equal timestamps is unspecified. Clients cannot override this ordering.

```json
{
  "content": [],
  "page": 0,
  "size": 20,
  "totalElements": 0,
  "totalPages": 0
}
```

Nonempty `content` contains transactions in the same shape as send/latest.
Out-of-range pages have empty content and retain the actual totals.
Offset pagination is not a snapshot across requests: new deliveries can shift later pages.

### Errors

Errors use `application/problem+json`. Domain errors include a stable `code`:

```json
{
  "type": "about:blank",
  "title": "Bad Gateway",
  "status": 502,
  "detail": "SMTP Timeout",
  "instance": "/api/notifications/send",
  "code": "DELIVERY_FAILED"
}
```

| HTTP status | Cause / domain code | Persistence |
|---|---|---|
| 400 | Request validation, unsupported type, malformed JSON | No new notification or attempt |
| 400 | `INVALID_INPUT` (pagination) | No new attempt |
| 403 | `BLOCKED` | No new attempt |
| 429 | `RATE_LIMITED` | No new attempt |
| 502 | `DELIVERY_FAILED` | Transaction stored as FAILED |
| 503 | `CIRCUIT_OPEN` | Transaction stored as REJECTED |

Framework validation errors do not have a domain `code`. Unexpected
infrastructure/programming errors remain server errors and roll back both new
content and the attempt; they are not reported as successful sends.

## Safeguards and delivery attempts

- EMAIL, SMS, and PUSH have injected sender implementations. EMAIL simulates
  `SMTP Timeout` when the target contains the case-sensitive substring `error`.
  Otherwise, all three simulate successful delivery.
- A target containing `blocked`, ignoring case, is rejected before recording an
  attempt. This preserves the existing rule, not a managed blacklist.
- At most three recorded attempts per recipient and channel are allowed in a
  rolling minute, regardless of payload. Different channels have independent
  limits for the same recipient. The lower boundary is inclusive: an attempt
  exactly 60 seconds old still counts. Recipient comparison is case-sensitive
  after trimming leading/trailing whitespace.
- SENT, FAILED, and circuit-REJECTED attempts count toward that limit. Invalid
  requests (including unsupported types), blocked requests, and rate-limited
  requests do not create attempts or count toward the limit. Rejecting invalid
  types before persistence intentionally replaces the old unsupported audit rows.
- Three consecutive delivery failures for the same notification permanently
  open its circuit. A notification is identified by its type, trimmed target,
  and payload. The latest three SENT/FAILED transactions for that notification
  determine its state; a successful send before the threshold resets its failure
  streak, and REJECTED attempts do not change it. Other notifications have
  independent circuits. There is no cooldown, half-open state, automatic
  recovery, or reset endpoint.
- Send endpoint's request body validation happens in the controller. Processing then normalizes inputs,
  checks blocking and rate limiting, records an attempt, and either rejects it
  for an open circuit or invokes delivery.

Repeated POSTs, including delivery retries, create separate transactions for
the same notification content (subject to the safeguards). They are not skipped
just because an earlier attempt succeeded. There is no automatic retry scheduler.

## Persistence and design decisions

### Schema evolution

V1 starts from the legacy project's database design: a single `notification`
table stores notification content together with its status, counters, blocked
flag, message, and timestamps. Its numeric identity IDs and target/creation-time
index follow the legacy model.

V2 replaces that table with two tables:

- `notification` stores reusable content: type, target, payload, and a unique
  content hash.
- `notification_transaction` stores each processing attempt and its outcome,
  referencing the corresponding notification.

This split avoids duplicating potentially large payloads for repeated attempts,
while retaining each attempt in transaction history. Notifications are
identified by the SHA-256 hash of their normalized type, target, and payload,
stored as a lowercase hexadecimal string. The unique hash constraint prevents
duplicate content records; later attempts reuse the existing notification.
Hash fields are UTF-8 encoded and prefixed with their four-byte big-endian
byte lengths to prevent ambiguous concatenation.

V2 uses UUIDv7 IDs for records (generated by Hibernate, with H2
`random_uuid(7)` defaults). Unlike sequential numeric IDs, UUIDs make it harder
to guess another record's ID by incrementing or decrementing a visible ID.
H2 enum domains define notification type and transaction status. Additional
indexes support recipient lookups, transaction history by notification, latest
transactions, and status/time queries. History, latest, and circuit queries
order by `created_at` descending.

The V2 migration intentionally drops the V1 table, so it discards existing
delivery history and safeguard state.

### Persistence and concurrency

Spring Data JPA is used to simplify database interactions and separate
persistence from processing. Request/response records keep the API independent
of entities. Read queries fetch associated notification details together, and
DTO mapping happens inside read transactions. An injected clock makes
time-window tests deterministic.

A synchronized service method serializes check/send/record processing in one
application instance so concurrent requests cannot bypass recipient/channel
rate limits, read stale circuit state, or race to insert the same notification
hash. `TransactionTemplate` commits before releasing the monitor, including
FAILED/REJECTED records before expected domain errors are rethrown. Unexpected
errors roll back. There are no controller-managed transactions or in-memory
global counters. Circuit and rate-limit state survives restarts through
transaction history. Logs do not print recipient addresses or payloads.

This monitor is a throughput bottleneck and coordinates only threads within
one process; it does not protect the service when multiple instances run on
different machines. The legacy application's synchronized approach was
preserved for this implementation. A better distributed approach using
database-backed claims and leases needs more design and implementation time.

Leases would also need to coordinate rate limits and per-notification circuits,
handle expired work and stale owners, and use provider idempotency to reduce
duplicate external delivery. Those concerns remain future work.

Synchronous delivery limits throughput while a send is in progress. This is
intentional for the current single-instance scope, without queues or distributed
coordination. A real provider integration should reconsider transaction boundaries
and use provider idempotency as appropriate: a provider send and database commit
cannot guarantee exactly-once delivery together.

### Configuration and boundaries

The local default is persistent H2 at `modern\data\notifications` when run from
`modern`. Database files are ignored by Git. Tests use isolated in-memory H2
databases and do not touch local application history.

| Environment variable | Default |
|---|---|
| `NOTIFICATION_DB_URL` | `jdbc:h2:file:./data/notifications` |
| `NOTIFICATION_DB_USERNAME` | `sa` |
| `NOTIFICATION_DB_PASSWORD` | empty |

Spring Boot configuration also supports standard overrides such as
`--server.port=8081`. The H2 web console is not included.

Only one application instance may process notifications at a time; the Java
monitor does not coordinate multiple instances. Embedded H2 is a local
single-process default. Replacing it requires an appropriate driver and adapting
the H2-specific enum and UUID syntax. For deployment, configure credentials and
protect the API and stored content with appropriate access control.
Authentication and provider integrations are outside this rework's scope.

There is no notification update endpoint, managed blacklist, or automatic circuit
recovery. The legacy project is unchanged.

## Verification

```powershell
.\gradlew.bat test --tests '*Notification*Tests'
.\gradlew.bat build
```
