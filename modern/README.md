# Notification dispatch service

A Java 25 / Spring Boot 4.2 service implementing the safeguards in
`legacy\README.md`. Delivery is **simulated**, not integrated with email, SMS,
or push providers. The notification controller exposes only send, history,
and latest.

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

If a corporate certificate is trusted by Windows but not by Java, configure the
JDK trust store appropriately. This makes Gradle and its Java processes use the
Windows certificate store for the current shell, keeping verification enabled:

```powershell
$env:JAVA_TOOL_OPTIONS = '-Djavax.net.ssl.trustStoreType=Windows-ROOT -Djavax.net.ssl.trustStore=NONE'
```

## Database upgrade warning

**V2 intentionally deletes all existing notification history**, replacing the
combined V1 table with notification content and notification transaction tables.
This also resets the history-based rate limits and circuit state. Back up
anything needed before starting this version against an existing database.
There is no history backfill or migration from legacy `ntf_tx` data.

The original executable V1 migration is retained; V2 performs the schema change.
Databases must have the original V1 checksum. If an earlier experimental version
of V1 was applied, reconcile that migration history separately before upgrading;
do not blindly repair checksums. Hibernate validates the Flyway-managed schema
rather than creating it.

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
before processing or persistence. There is no UNKNOWN type. `target` is mandatory,
trimmed during processing, and limited to 255 characters. Payload is required and must be non-null;
an empty string is allowed. Payload content is preserved without modification.

Send and latest return this transaction-centric shape (IDs and hash shown as
illustrative values):

```json
{
  "id": "019b21f2-0000-7000-8000-000000000001",
  "status": "SENT",
  "blocked": false,
  "message": "SENT",
  "createdAt": "2026-12-01T12:00:00Z",
  "updatedAt": "2026-12-01T12:00:00Z",
  "notification": {
    "id": "019b21f2-0000-7000-8000-000000000002",
    "type": "EMAIL",
    "target": "buyer@example.com",
    "payload": "hello",
    "hash": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
  }
}
```

Responses deliberately replace the earlier flat legacy shape: IDs are UUIDs,
statuses are enum names, `blocked` is boolean, notification details are nested,
and failure/dispatch counter snapshots are no longer returned. Timestamps are
UTC instants. Stored attempts have `blocked=false` because blocked requests are
rejected before inserting a row.

History accepts zero-based `page` (default 0) and `size` (default 20, range 1..100).
Negative pages, out-of-range sizes, and non-integer values return 400. Ordering is
by `created_at` descending; order among equal timestamps is unspecified. Clients cannot
override this ordering. The response is a stable DTO, not Spring's internal page
serialization:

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
Offset pagination is not a snapshot across
requests: new deliveries can shift later pages.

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
  Otherwise all three simulate successful delivery.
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
- Send-body validation happens in the controller. Processing then normalizes inputs,
  checks blocking and rate limiting, records an attempt, and either rejects it
  for an open circuit or invokes delivery.

Repeated POSTs, including delivery retries, create separate transactions for
the same notification content (subject to the safeguards). They are not skipped
just because an earlier attempt succeeded. There is no automatic retry scheduler.

## Persistence and design decisions

The former V1 implementation notes are implemented by the following model:

| Table | Contents |
|---|---|
| `notification` | UUID ID, enum type, target, CLOB payload, unique SHA-256 hash |
| `notification_transaction` | UUID ID, notification FK, enum status, blocked, message, created/updated timestamps |

H2 named domains provide `notification_type` (EMAIL, SMS, PUSH) and
`notification_transaction_status` (NEW, SENT, FAILED, UNSUPPORTED, REJECTED) enum
types. Java entities use enums. UNSUPPORTED remains in the requested database
status vocabulary, but unsupported request types are rejected before persistence,
so normal processing does not produce that status.

Both tables default their IDs to H2's `random_uuid(7)` (its UUIDv7 syntax).
Hibernate also generates UUIDv7 IDs for entity inserts. Latest, history, and
circuit queries order only by `created_at` descending. Recipient, notification/time,
creation-time, and status/time indexes support reads.

Notification identity is SHA-256 over type, target, and payload after the
normalization described above. Each field is UTF-8 encoded and prefixed by its
four-byte big-endian byte length; this avoids ambiguous concatenations or
delimiter collisions. The digest bytes become a lowercase 64-character hex
string using `HexFormat`. A unique hash constraint enforces content identity.
Existing content is reused; each accepted delivery attempt references it.

Spring Data JPA separates persistence from processing. Request/response records
keep the API independent of entities. Read queries fetch associated notification
details together, and DTO mapping happens inside read transactions. Centralized
exception handling maps explicit domain reasons to HTTP errors. An injected
clock makes time-window tests deterministic.

A synchronized service method serializes check/send/record processing in the
single application to prevent concurrent HTTP requests from bypassing recipient
and channel rate limits, reading stale circuit state, or racing to insert the same notification
hash. `TransactionTemplate` commits before releasing that monitor,
including FAILED/REJECTED records before expected domain errors are rethrown.
Unexpected errors roll back. There are no controller-managed transactions or
in-memory global counters. Circuit and rate-limit state survives restarts through
transaction history; deleting history changes those safeguards. Logs do not
print recipient addresses or payloads.

**The preferred future solution is database-backed leases**, but it is not
implemented because of the assignment's time constraints. A lease would be
claimed atomically in a short database transaction, recording an ownership token
and expiration time. Processing would run outside that transaction, with renewal
for long-running sends and ownership checks when recording completion. Expiration
would allow another worker to recover work after a crash without holding a
database lock or connection throughout delivery.

Replacing the monitor requires coordinating recipient/channel rate limits and per-notification
circuits as well as individual delivery attempts; a per-attempt lease alone is not
enough. An expired lease can also leave the original worker still sending.
Ownership tokens prevent stale database updates, but preventing duplicate external
delivery requires provider-side idempotency with a stable logical-delivery key.
These coordination and recovery concerns remain future work; the current
implementation relies on `synchronized` and supports only one application instance.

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
recovery. The legacy project is unchanged. This README records the rationale
instead of creating unsolicited Git commits.

## Verification

```powershell
.\gradlew.bat test --tests '*Notification*Tests'
.\gradlew.bat build
```

Coverage includes fresh schema validation, V1-to-V2 migration, UUIDv7 defaults,
constraints, hash known-answer/framing tests, notification reuse and retries,
all three endpoints, validation and error mapping, creation-time pagination, committed
failures/rejections, unexpected-error rollback, the exact rolling-window boundary,
and commit-before-monitor-release behavior. Service tests have no test-managed
transactions, so rollback cannot hide missing audit writes.
