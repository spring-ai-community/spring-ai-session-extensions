# Spring AI Session MongoDB

A MongoDB-based `SessionRepository` for the Spring AI session: sessions and their events are kept in MongoDB.
It lets a team that already runs MongoDB keep agent memory there, with no extra database.
It works with `DefaultSessionService` and the session advisors unchanged, and passes the same contract suite as the JDBC store.

It has two models: `MongoEmbeddedSessionRepository` keeps a session in one document and runs on any server, and `MongoSplitSessionRepository` keeps one document per event and needs a replica set.

Experimental: tested on a MongoDB 8.0 container, and the data layout is not versioned yet.

[MongoDB Session Repository](../../docs/session-repositories/mongodb.md) explains how it works, how to use it, and its guarantees and limits.

```shell
./mvnw verify -Pintegration-tests -pl session-repositories/spring-ai-session-mongodb -am
```
