# Spring AI Session DynamoDB

An Amazon DynamoDB-based `SessionRepository` for the Spring AI session: sessions and their events are kept in one DynamoDB table.
It lets a team that runs on AWS keep agent memory in a serverless store, with no database server to operate.
It works with `DefaultSessionService` and the session advisors unchanged, and passes the same contract suite as the JDBC store.

Experimental: tested on DynamoDB Local, and the item format is not versioned yet.

[DynamoDB Session Repository](../../docs/session-repositories/dynamodb.md) explains how it works, how to use it, and its guarantees and limits.

The tests run DynamoDB Local with Testcontainers, so they need Docker.

```shell
./mvnw verify -pl session-repositories/spring-ai-session-dynamodb -am
```
