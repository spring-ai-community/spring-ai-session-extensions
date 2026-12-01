# MongoDB Session Repository

`MongoSessionRepository` is a `SessionRepository` for the Spring AI session that keeps sessions and their events in MongoDB.
It is built on Spring Data MongoDB's `MongoOperations` (for example `MongoTemplate`), works with `DefaultSessionService` and the session advisors unchanged, and passes the `AbstractSessionRepositoryContractTests` that Spring AI runs against its own stores.

## Usage

```xml
<dependency>
    <groupId>org.springaicommunity</groupId>
    <artifactId>spring-ai-session-mongodb</artifactId>
</dependency>
```

```java
@Bean
SessionRepository sessionRepository(MongoTemplate mongoTemplate) {
    return MongoSessionRepository.builder().mongoOperations(mongoTemplate).build();
}
```

With `spring-ai-autoconfigure-model-session` on the class path, the `SessionService` is created from this bean.
By hand:

```java
SessionService sessionService = DefaultSessionService.builder().sessionRepository(repository).build();
List<Advisor> advisors = SessionAdvisors.builder(sessionService).build();
```

The builder can also set the collection names (`sessionsCollection`, `eventsCollection`) and the `SessionEventCodec`.

## Storage

| Collection | Default | Holds |
|---|---|---|
| Sessions | `ai_sessions` | One document per session: id, `createdAt`, `expiresAt`, `metadata`, and the counters `version` and `nextSeq`. |
| Events | `ai_session_events` | One document per event, in append order by `seq`. |

Indexes are created on first use, or earlier with `initializeIndexes()`: `expiresAt` on the sessions, and on the events `(sessionId, seq)` and a unique `(sessionId, eventId)`.

## Guarantees

- **Append order.** Events come back in the order they were appended. Each append reserves its `seq` range on the session document with one atomic update.
- **Optimistic lock.** `appendEvents` increments the session `version` only if it still equals the expected version, in one `findOneAndUpdate`, and returns `false` otherwise. A batch that is empty, holds a duplicate id, or holds an event of another session is rejected before the version changes.
- **Idempotent `appendEvent`.** Appending an event id that is already in the session changes nothing. The unique index closes the race between two such appends.
- **Full precision.** Instants are stored as a `Date` for queries and as an ISO-8601 string that is read back, because MongoDB dates keep milliseconds only.
- **Metadata match.** `findByMetadata` compares the stored value as a string, so a stored `4242L` matches `"4242"`.

## Limits

- `findEvents` reads the events of a session in order and applies the `EventFilter` in memory, as the in-memory store does. The window, the turn handling and the active view come from `EventFilter`.
- `findByMetadata` uses `$expr` and does not use an index.
- `deleteExpiredSessions` is not scheduled. Call it yourself, or from a scheduled job.
- The batch insert of `appendEvents` is not in a transaction. The pre-checks cover the failure cases the contract tests describe; a crash between the version bump and the insert leaves a version gap, not a corrupt log.
