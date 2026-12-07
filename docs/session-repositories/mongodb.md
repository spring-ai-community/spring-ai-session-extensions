# MongoDB Session Repository

`spring-ai-session-mongodb` is a MongoDB-based `SessionRepository` for the Spring AI session: sessions and their events are kept in MongoDB.
It works with `DefaultSessionService` and the session advisors unchanged, and passes the same contract suite as the JDBC store.
It lets a team that already runs MongoDB keep agent memory there, with no extra database.

It has two models, each a repository class of its own:

| Model | Class | Layout | Needs |
|---|---|---|---|
| Embedded | `MongoEmbeddedSessionRepository` | One document per session, its events in an array inside it | Any MongoDB server, standalone included |
| Split | `MongoSplitSessionRepository` | Sessions in one collection, one document per event in another | A replica set or a sharded cluster, for transactions |

Pick the embedded model for bounded sessions, such as one agent run, and the split model for long conversations.

!!! note
    Experimental, tested on a MongoDB 8.0 container: a standalone server for the embedded model, a single-node replica set for the split model.
    Sharded cluster testing, production hardening and the Boot starter are still to come.
    The data layout is not versioned yet, so data written by one 0.x release may not be readable by the next.

## How it works

MongoDB applies an update to one document atomically: it checks the query and writes the change in one step, and nothing else can change the document in between.
Every write rule of the session contract is per session: create-if-absent, the version check, idempotent append, delete.
So each write that checks a rule is one guarded update of the session document, with the rule in the query.
The guarded update plays the part a row lock plays for JDBC.

```
 any instance                       MongoDB primary
+-------------------+  embedded   +----------------------------------+
| MongoEmbedded-    |------------>| 1 guarded update of              |
| SessionRepository |             |   ai_session  {_id, ..., events} |
+-------------------+             +----------------------------------+

+-------------------+  split      +----------------------------------+
| MongoSplit-       |------------>| 2 transaction:                   |
| SessionRepository |             |   claim seqs in ai_session       |
|                   |             |   insert into ai_session_event   |
+-------------------+             +----------------------------------+
```

1. The embedded model pushes events into the session document's `events` array, so an append is one update and needs no transaction.
2. The split model first bumps the session document's `version` and `next` fields, which reserves the positions of the new events, then inserts the events, in one transaction.
   Two appends to one session both change the session document, so MongoDB lets one of them commit and aborts the other, which the repository retries.

Reads run outside any transaction.
The embedded model reads the session document once and filters its events in the caller.
The split model reads only the events a filter needs for the active view: the newest `COMPACTION` event, the events after it, and the older events it names.
It makes those two reads in one transaction, so a compaction that lands between them can't change the view.
A filter on event types reads only the events of those types, such as the newest boundary that compaction looks up after every turn.
Any other filter reads the whole log.

Any application instance talks to MongoDB directly.
No conversation state is kept on the caller, so which instance serves an HTTP request doesn't matter.

### Data layout

Both models keep the session document the same way, in the collection `ai_session` by default:

| Field | Content |
|---|---|
| `_id` | The session id |
| `createdAt`, `expiresAt` | Times in epoch microseconds; no `expiresAt` means the session never expires |
| `metadata` | The session metadata as a sub-document |
| `index` | A string copy of each indexed metadata value, which `findByMetadata` queries |
| `version` | The log version that `appendEvents` checks |
| `events` | Embedded model only: the events, in log order |
| `next` | Split model only: the position the next event gets |

The split model keeps each event as a document of its own in `ai_session_event`, the session collection's name with `_event` added:

| Field | Content |
|---|---|
| `sessionId` | The session the event belongs to |
| `seq` | The event's position in the log, from 0, with no gaps |
| `eventId`, `ts`, `type`, `messageType`, `text`, `payload`, `metadata` | The event, encoded with `SessionEventCodec`; the payload is a sub-document, readable in `mongosh` |

An embedded event has the same fields, without `sessionId` and `seq`.

The indexes are:

| Collection | Index | For |
|---|---|---|
| `ai_session` | `{index.<name>: 1, createdAt: 1, _id: 1}`, one per indexed attribute | `findByMetadata`, oldest first |
| `ai_session` | `{expiresAt: 1}` | The expiry sweep |
| `ai_session_event` | `{sessionId: 1, seq: 1}`, unique | Reading a log in order; no position twice |
| `ai_session_event` | `{sessionId: 1, eventId: 1}`, unique | Spotting a retried event; the older events a boundary names |
| `ai_session_event` | `{sessionId: 1, type: 1, seq: 1}` | The newest boundary; a read by event type |

Event ids are scoped to their session, which the contract tests allow, though the `appendEvent` Javadoc asks for ids unique across sessions.

### The write rules

| Rule | Embedded | Split |
|---|---|---|
| Create a session only once | An upsert that sets every field on insert only | The same |
| Update a session, keeping its creation time and log | An upsert that sets `createdAt` and `version` on insert only | The same, plus `next` |
| Skip an event id already stored | The push matches only if `events.eventId` doesn't hold the id | The unique `(sessionId, eventId)` index rejects the insert and aborts the transaction |
| Append a batch only if the version still matches | The push matches only on `version` | The seq claim matches only on `version` |
| Delete a session only if it is still expired | One `remove` on `expiresAt` | One transaction per session, matching `_id` and `expiresAt` |

When a guarded update matches nothing, the repository reads the session to tell the cases apart: missing (an `IllegalArgumentException`), a stale version (`false`), or an event id already in the log.

## Using it

Add the dependency, with its version from the [BOM](../index.md#installation):

```xml
<dependency>
    <groupId>org.springaicommunity</groupId>
    <artifactId>spring-ai-session-mongodb</artifactId>
</dependency>
```

It brings Spring Data MongoDB and the synchronous MongoDB driver.

```java
MongoSplitSessionRepository repository = MongoSplitSessionRepository.builder()
    .mongoTemplate(mongoTemplate)
    .build();

SessionService sessions = DefaultSessionService.builder()
    .sessionRepository(repository)
    .build();
```

`MongoEmbeddedSessionRepository.builder()` takes the same options.
In a Spring Boot app, the `MongoTemplate` that Boot creates is the usual choice.
It must read from the primary and acknowledge writes: a secondary lags behind, and an unacknowledged write hides a failed guard, so the builder rejects a template or database set otherwise.

| Option | Default | Meaning |
|---|---|---|
| `mongoTemplate` | required | The template whose database holds the sessions |
| `collection` | `ai_session` | The session collection; the split model adds `_event` for the events |
| `indexedAttributes` | the principal name | The metadata keys `findByMetadata` answers for; the principal name is always included, and a lookup on any other key finds nothing. A name can't contain `.` or start with `$` |
| `createIndexes` | `true` | Whether `build()` creates the indexes; turn it off when they are managed elsewhere |

`findByMetadata` compares the value as text, as the stored metadata reads back: a number `2` is found with `"2"`.

Sessions get no TTL index.
Call `deleteExpiredSessions(Instant.now())` on a schedule to delete expired sessions with their logs.

## Guarantees

- **Atomic writes.** A session is created only once, a retried append is skipped, and `appendEvents` appends its whole batch or nothing.
- **Consistent reads, embedded.** A read is one document, so it sees the log as it stood at one moment.
- **Consistent reads, split.** A transaction's events become visible together on a replica set, so a read never sees part of a batch. The active view is read from one snapshot.
- **Index with the session.** The `index` copy is in the session document, so it changes in the same step as the metadata and is never stale.
- **Erasure.** `delete` removes the session and its whole log in one step: one document for the embedded model, one transaction for the split model. A session created again with the same id starts with an empty log.

## Limits

- **16 MB per session, embedded.** A session's document can't grow past MongoDB's document limit, and an append that would cross it fails with the driver's `BsonMaximumSizeExceededException`. The log keeps the events it had. Each append also rewrites the whole document on disk, so writes get slower as the log grows.
- **The log only grows.** Compaction appends a summary and never removes older events, so it doesn't bring an embedded session back under the limit.
- **Whole-log reads.** The embedded model reads the whole log for every filter. The split model reads the whole log for filters other than the active view and event types. `searchEvents` uses the default from `SessionRepository`, which reads the full history and filters it in the caller.
- **Busy sessions, split.** Concurrent appends to one session conflict, and the repository retries a conflict four times, with a short backoff. Past that, the conflict reaches the caller as an exception.
- **Unknown commit result, split.** If the connection drops while a transaction commits, the driver retries the commit once; if that also fails, the caller gets an exception and the batch may or may not be stored. A retried `appendEvent` is safe, because the store skips an event id it already has.
- **Sharded clusters, split.** A transaction there can span shards, and a read outside it can see part of a batch. The tests don't cover sharded clusters.
- **Changing the indexed attributes.** Adding a name to `indexedAttributes` doesn't fill in the copy for existing sessions: `findByMetadata` finds a session on the new name only after its next `save`.
- **Index reads.** `findByMetadata` loads every session that matches, with no paging.
- **Microsecond times.** Times are stored to the microsecond, because a BSON date keeps only milliseconds. Two sessions created within the same microsecond are listed by id.
- **No JDBC transaction**, like any non-JDBC store.

## Operations

- MongoDB 8.0 is what the tests run on. The split model needs a replica set or a sharded cluster; a single-node replica set is enough for development.
- The driver's default write concern, `majority` since MongoDB 5.0, so a failover doesn't lose an acknowledged write.
- The `readWrite` role on the database, which includes creating the indexes. With `createIndexes(false)`, create the indexes in the [data layout](#data-layout) yourself.
- A scheduled call to `deleteExpiredSessions`, from any one instance.

The store's collections are internal; nothing else should write to them.

## Tests

| Suite | What it covers |
|---|---|
| `MongoEmbeddedSessionRepositoryIT` | The shared contract suite, the document layout and the 16 MB limit |
| `MongoSplitSessionRepositoryIT` | The shared contract suite, the two-collection layout and a session created again after a delete |
| `AbstractMongoSessionRepositoryIT` | What both models share, run by both: the metadata index, event ids per session, and the settings the builder rejects |
| `SessionMemoryAdvisorMongoIT` | The session advisor's hooks across simulated tool rounds, with constructed model responses, on both models |

They run on a MongoDB 8.0 container with Testcontainers, so they need Docker and run only with `-Pintegration-tests`.
CI doesn't run them yet.
They don't cover sharded clusters, failover or production latency.

```shell
./mvnw verify -Pintegration-tests -pl session-repositories/spring-ai-session-mongodb -am
```

## Design notes

- Two models rather than one: one document per session needs no transactions and runs anywhere, but is capped at 16 MB; a document per event has no cap, but needs a replica set.
- The split model claims positions on the session document, so every append to a session writes that document, and MongoDB's write-conflict check orders them; no lock or counter collection is needed.
- Conflicts are retried on the driver's `TransientTransactionError` label, with Spring Framework's `RetryTemplate`.
- The active view finds the newest `COMPACTION` event with a query, rather than a field on the session that each append would have to keep up to date.
- No TTL index: the contract counts sessions that had already expired when the sweep runs, MongoDB would have removed them first, and in the split model it would leave their events behind.
- Spring Data MongoDB rather than the driver directly, so the store picks up Boot's settings and its mapping of records to documents.

## Still open

- A sharded cluster integration test, and a recommended shard key for each collection.
- Bounded reads for filters other than the active view and event types, and a native `searchEvents`.
- A policy for trimming old events, since compaction doesn't free space.
- Filling in the index copy for existing sessions when the indexed attributes change.
- A versioning policy for the data layout.
- A Boot starter.
