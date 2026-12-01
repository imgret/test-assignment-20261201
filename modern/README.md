# Notification dispatch service

A Java 25 / Spring Boot 4.2 service recreating the behavior in
`legacy\README.md`, with the original three HTTP endpoints. Delivery is
**simulated**, not integrated with email, SMS, or push providers.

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
JDK trust store appropriately. On Windows this command makes the Gradle wrapper
and its Java processes use the Windows certificate store for the current shell:

```powershell
$env:JAVA_TOOL_OPTIONS = '-Djavax.net.ssl.trustStoreType=Windows-ROOT -Djavax.net.ssl.trustStore=NONE'
```

Certificate verification remains enabled.

## API

| Method | Path | Successful response |
|---|---|---|
| POST | `/api/legacy/notifications/send` | 200, recorded notification |
| GET | `/api/legacy/notifications/history` | 200, newest 20 records, newest first |
| GET | `/api/legacy/notifications/latest` | 200, latest record; empty body if none |

```powershell
$body = @{ type = 'EMAIL'; target = 'buyer@example.com'; payload = 'hello' } | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/legacy/notifications/send -ContentType 'application/json' -Body $body
Invoke-RestMethod http://localhost:8080/api/legacy/notifications/history
Invoke-RestMethod http://localhost:8080/api/legacy/notifications/latest
```

Example successful response:

```json
{
  "id": 1,
  "type": "EMAIL",
  "target": "buyer@example.com",
  "payload": "hello",
  "status": "S",
  "failureCount": 0,
  "dispatchCount": 1,
  "blocked": "N",
  "message": "SENT",
  "createdAt": "2026-12-01T12:00:00Z",
  "updatedAt": "2026-12-01T12:00:00Z"
}
```

`type` is trimmed and uppercased independently of the server locale; `target` is
trimmed. A null/omitted payload becomes an empty string. Targets are mandatory
and limited to 255 characters; types are limited to 32. Null, empty, and unknown
types are recorded as unsupported rather than being silently defaulted.

Responses retain the legacy status codes: `N` new, `S` sent, `E` failed,
`U` unsupported, and `R` rejected. Timestamps are UTC instants. `blocked` retains
the legacy `Y`/`N` shape; it is `N` for stored attempts because blocked recipients
are rejected before a row is inserted.

### Errors

Errors use `application/problem+json`. Domain errors include a stable `code`:

```json
{
  "type": "about:blank",
  "title": "Bad Gateway",
  "status": 502,
  "detail": "SMTP Timeout",
  "instance": "/api/legacy/notifications/send",
  "code": "DELIVERY_FAILED"
}
```

| HTTP status | Domain code | Persistence |
|---|---|---|
| 400 | `INVALID_INPUT` | No new attempt |
| 400 | `UNSUPPORTED_TYPE` | Stored as `U` |
| 403 | `BLOCKED` | No new attempt |
| 429 | `RATE_LIMITED` | No new attempt |
| 502 | `DELIVERY_FAILED` | Stored as `E`; failure count incremented |
| 503 | `CIRCUIT_OPEN` | Stored as `R`; failure count unchanged |

Framework validation and malformed JSON also return 400 Problem Details, without
a domain `code`. Unexpected infrastructure/programming errors remain server
errors and roll back the transaction; they are not reported as successful sends.

## Preserved safeguards

- EMAIL, SMS, and PUSH have injected sender implementations. EMAIL simulates
  `SMTP Timeout` when the target contains the case-sensitive substring `error`.
  Otherwise all three simulate successful delivery.
- A target containing `blocked`, ignoring case, is rejected before recording an
  attempt. This preserves the existing rule, not a managed blacklist.
- At most three recorded attempts per recipient are allowed in a rolling minute.
  The lower boundary is inclusive: an attempt exactly 60 seconds old still
  counts. Recipient comparison remains case-sensitive after trimming.
- Failed, unsupported, and circuit-rejected attempts count toward that limit.
  Requests rejected by validation, blocking, or rate limiting do not.
- Three consecutive delivery failures **globally**, across channels and
  recipients, permanently open the circuit. A successful send before the
  threshold resets the count; unsupported types neither increase nor reset it.
  There is no cooldown, half-open state, automatic recovery, or reset endpoint.
- Checks retain their order: validation, blocked recipient, rate limit,
  creation of an attempt, circuit state, type support, delivery.
- Dispatch counts include every recorded attempt, including unsupported and
  circuit-rejected attempts. Each record keeps its historical counter snapshots.

## Persistence and design decisions

Spring Data JPA separates database access from the service. Request/response
records keep the API independent of persistence; the controller only delegates.
Centralized exception handling maps explicit domain reasons to HTTP errors.
An injected clock makes time-window tests deterministic.

Flyway manages the `notification` table. Hibernate validates rather than
recreating the schema. Database-generated notification IDs replace `max(id) + 1`;
a composite target/time index supports rate-limit queries. Global failure and
dispatch counters are derived from the latest committed notification, defaulting
to zero when history is empty. Notification history must therefore be retained
to preserve these counters. V1 creates only the notification table. Databases
initialized with the earlier V1 must be recreated before using this revised
migration; Flyway will otherwise report a checksum mismatch. Recreating a
database deletes its existing history.

A synchronized service method serializes check/count/send/record processing
within the single running application, as in the legacy implementation. There
is no explicit database lock. A `TransactionTemplate` commits before the synchronized method
releases its monitor, so the next request sees the completed state. Expected
domain exceptions are rethrown after committing audit records and counters;
unexpected errors roll back. No controller-managed transactions or in-memory
global counters are used. Logs do not print recipient addresses or payloads.

The monitor deliberately preserves the legacy global ordering and prevents
concurrent requests from bypassing limits or losing failure increments. It also
limits throughput while synchronous delivery is in progress. For this small
service that is preferable to queues or distributed coordination. A future real
provider integration should reconsider transaction boundaries and use an outbox
and provider idempotency as appropriate: a provider send and a database commit
cannot guarantee exactly-once delivery together.

### Configuration and boundaries

The local default is persistent H2 at `modern\data\notifications`, relative to
the working directory. Database files are ignored by Git. Tests use an isolated
in-memory H2 database and do not touch local application history.

| Environment variable | Default |
|---|---|
| `NOTIFICATION_DB_URL` | `jdbc:h2:file:./data/notifications` |
| `NOTIFICATION_DB_USERNAME` | `sa` |
| `NOTIFICATION_DB_PASSWORD` | empty |

Spring Boot configuration also supports standard overrides such as
`--server.port=8081`. The H2 web console is not included.

Only one application instance may process notifications at a time; the Java
monitor does not coordinate multiple instances. Embedded H2 is a local
single-process default. If replacing it, supply an appropriate driver and review
the H2-oriented migration for the chosen database. For deployment, configure
credentials and protect the API and stored notification content with
deployment-appropriate access control. Authentication and provider integrations
are outside this migration's scope.

There is deliberately no migration of old `ntf_tx` data, update endpoint,
managed blacklist, or automatic circuit recovery. The legacy project is
unchanged. This README records the rationale instead of creating unsolicited
Git commits.

## Verification

```powershell
.\gradlew.bat test --tests '*NotificationIntegrationTests'
.\gradlew.bat build
```

Integration coverage exercises all channels and endpoints, validation and error
mapping, historical responses, committed failures/rejections, unexpected-error
rollback, the exact rolling-window boundary, and concurrent recipient/global
counter enforcement. Tests call the service without test-managed transactions,
so rollback cannot hide missing audit writes.
