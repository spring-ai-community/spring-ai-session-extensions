# DynamoDB Session Repository

`spring-ai-session-dynamodb` is an Amazon DynamoDB-based `SessionRepository` for the Spring AI session: sessions and their events are kept in one DynamoDB table.
It works with `DefaultSessionService` and the session advisors unchanged, and passes the same contract suite as the JDBC store.
It lets a team that runs on AWS keep agent memory in a serverless store, with no database server to operate.

!!! note
    Experimental, tested on DynamoDB Local.
    The Boot starter and a run against DynamoDB in AWS are still to come.
    The item format is not versioned yet, so data written by one 0.x release may not be readable by the next.

## How it works

All the items of a session share its id as their partition key, so a session, its index entries and its event log form one item collection.
Every write that changes the log is one `TransactWriteItems` call that moves the session's sequence number under a condition on its current value.
A transaction that loses a race is retried against the new state, so concurrent writers never lose an event and never write one twice.

### Items

| Sort key | Item | Attributes |
|---|---|---|
| `SESSION` | the session | creation and expiry time in epoch nanoseconds, metadata as JSON, event version, next sequence number, revision |
| `IDX#<attribute>` | one per indexed metadata attribute | `index_key`: SHA-256 of the attribute name and value; the value itself |
| `EVT#<event id>` | one per event | sequence number, id, timestamp, type, message type, text and payload from `SessionEventCodec`, metadata as JSON |

### Indexes

| Index | Kind | Key | Used by |
|---|---|---|---|
| `event_order` | local secondary | session id + sequence number | `findEvents`: the log in append order, with a strongly consistent read |
| `metadata_index` | global secondary, keys only | `index_key` | `findByMetadata` |

Event ids are scoped to their session, which the contract allows: the event item's key is the session id and the event id, so the conditional put that writes it is also the replay check.

### Writes

- **`save`** updates the session under a condition on its revision, keeps its creation time, and puts or deletes the index entries whose value changed, in one transaction.
- **`saveIfAbsent`** puts the session under `attribute_not_exists` together with its index entries; a failed condition returns `false`.
- **`appendEvent`** moves the sequence number by one and puts the event under `attribute_not_exists`; when the event is already there the call is a replay and changes nothing.
- **`appendEvents`** checks the event version, then moves the version by one and the sequence number by the batch size and puts every event, in one transaction.
- **`delete`** deletes the session first, so no append can land, then the rest of its items in batches.
- **`deleteExpiredSessions`** scans for sessions that expired before the cut-off and deletes each one under a condition that it is still expired.

## Using it

Add the dependency, with its version from the [BOM](../index.md#installation):

```xml
<dependency>
    <groupId>org.springaicommunity</groupId>
    <artifactId>spring-ai-session-dynamodb</artifactId>
</dependency>
```

```java
DynamoDbClient client = DynamoDbClient.create();

DynamoDbSessionRepository repository = DynamoDbSessionRepository.builder()
    .dynamoDbClient(client)
    .tableName("my-app-sessions")
    .createTable(true)              // or create the table with your infrastructure code
    .build();

SessionService sessions = DefaultSessionService.builder()
    .sessionRepository(repository)
    .build();
```

| Option | Default | Meaning |
|---|---|---|
| `dynamoDbClient` | required | The AWS SDK v2 client; its region, credentials and endpoint are used as they are |
| `tableName` | `spring_ai_session` | The table |
| `indexedAttributes` | the principal | Metadata keys `findByMetadata` answers for; the principal is always indexed |
| `createTable` | `false` | Create the table and its indexes, on demand billing, when it does not exist |
| `codec` | a default `SessionEventCodec` | How events are turned into stored fields |

To create the table yourself, give it these keys and indexes:

| | Attribute | Type |
|---|---|---|
| Partition key | `session_id` | String |
| Sort key | `sk` | String |
| Local secondary index `event_order` (projection all) | `session_id`, `seq` | String, Number |
| Global secondary index `metadata_index` (keys only) | `index_key` | String |

## Guarantees

- **Atomic appends.** A batch is written whole or not at all, and the version moves once per batch.
- **One winner.** Of concurrent `saveIfAbsent` or `appendEvents` calls on the same session and version, exactly one succeeds.
- **Idempotent replays.** An event id that is already in the session's log is never written twice, also under concurrent replays.
- **Strongly consistent reads** of a session and its log.

## Limits

- **`findByMetadata` is eventually consistent.** The global secondary index is updated asynchronously, so a session saved a moment before may be missing. Each session it returns is read back with a consistent read and checked against the value.
- **Item size.** DynamoDB limits an item to 400 KB, so an event, its message and payload included, must be smaller.
- **Batch size.** A transaction holds at most 100 items, so `appendEvents` takes at most 99 events at once.
- **Item collection size.** A table with a local secondary index limits the items of one partition key to 10 GB, which bounds the log of one session.
- **The expiry sweep scans the table.** `deleteExpiredSessions` reads every session item. DynamoDB's own TTL is not used yet.
- **Reads take the whole log.** `findEvents` reads a session's full history and applies the filter in the caller, as does the default `searchEvents`.
- **No JDBC transaction**, like any non-JDBC store.

## Tests

| Suite | What it covers |
|---|---|
| `DynamoDbSessionRepositoryTests` | The shared contract suite |
| `DynamoDbSessionRepositoryStoreTests` | Table creation, index entries, deletes, the batch limit, concurrent appends and replays, nanosecond precision, the builder |

Both run on DynamoDB Local in a Testcontainers container and are skipped without Docker.

```shell
./mvnw verify -pl session-repositories/spring-ai-session-dynamodb -am
```

## Still open

- A Spring Boot auto-configuration and starter.
- DynamoDB's TTL as the expiry sweep, and a sparse index for it.
- Bounded reads: a `lastN` window read from the end of the log.
- A run against DynamoDB in AWS.
