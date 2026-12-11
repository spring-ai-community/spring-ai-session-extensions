/*
 * Copyright 2023-present the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.springaicommunity.session.dynamodb;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/**
 * Behaviour of {@link DynamoDbSessionRepository} beyond the shared contract: the table it
 * creates, the items it writes, and the limits DynamoDB sets.
 *
 * @author Durga Dasepalli
 */
@Testcontainers(disabledWithoutDocker = true)
class DynamoDbSessionRepositoryStoreTests {

	@Container
	static final GenericContainer<?> dynamoDb = DynamoDbTestSupport.container();

	private static DynamoDbClient client;

	private static DynamoDbSessionRepository repository;

	@BeforeAll
	static void createRepository() {
		client = DynamoDbTestSupport.client(dynamoDb);
		repository = DynamoDbSessionRepository.builder()
			.dynamoDbClient(client)
			.tableName("store_tests")
			.indexedAttributes(Set.of(SessionAttributes.AGENT_NAME))
			.createTable(true)
			.build();
	}

	@AfterAll
	static void closeClient() {
		client.close();
	}

	@Test
	void creatingTableThatExistsIsHarmless() {
		DynamoDbSessionRepository again = DynamoDbSessionRepository.builder()
			.dynamoDbClient(client)
			.tableName("store_tests")
			.createTable(true)
			.build();
		Session session = again.save(Session.builder().id(UUID.randomUUID().toString()).build());

		assertThat(repository.findById(session.id())).isNotNull();
	}

	@Test
	void principalIsAlwaysIndexedAndOtherAttributesOnlyWhenAsked() {
		assertThat(repository.getIndexedAttributes()).containsExactlyInAnyOrder(SessionAttributes.PRINCIPAL_NAME,
				SessionAttributes.AGENT_NAME);
		String agent = "agent-" + UUID.randomUUID();
		Session session = repository.save(Session.builder()
			.id(UUID.randomUUID().toString())
			.metadata(SessionAttributes.AGENT_NAME, agent)
			.metadata("team", agent)
			.build());

		assertThat(repository.findByMetadata(SessionAttributes.AGENT_NAME, agent)).extracting(Session::id)
			.containsExactly(session.id());
		assertThat(repository.findByMetadata("team", agent)).isEmpty();
	}

	@Test
	void removedAttributeLeavesTheIndex() {
		String principal = "user-" + UUID.randomUUID();
		String id = UUID.randomUUID().toString();
		repository.save(Session.builder().id(id).metadata(SessionAttributes.PRINCIPAL_NAME, principal).build());
		repository.save(Session.builder().id(id).metadata("other", "value").build());

		assertThat(repository.findByMetadata(SessionAttributes.PRINCIPAL_NAME, principal)).isEmpty();
		assertThat(itemsOf(id)).containsExactly(DynamoDbSessionRepository.SESSION_SK);
	}

	@Test
	void staleIndexEntryIsNotAnswered() {
		String principal = "user-" + UUID.randomUUID();
		String id = UUID.randomUUID().toString();
		repository.save(Session.builder().id(id).metadata(SessionAttributes.PRINCIPAL_NAME, "someone-else").build());
		// An index entry left behind, as an interrupted write could leave it
		client.putItem(request -> request.tableName("store_tests")
			.item(Map.of(DynamoDbSessionRepository.PK, AttributeValue.fromS(id), DynamoDbSessionRepository.SK,
					AttributeValue.fromS(DynamoDbSessionRepository.INDEX_SK_PREFIX + "stale"), "index_key",
					AttributeValue
						.fromS(DynamoDbSessionRepository.indexKey(SessionAttributes.PRINCIPAL_NAME, principal)))));

		assertThat(repository.findByMetadata(SessionAttributes.PRINCIPAL_NAME, principal)).isEmpty();
	}

	@Test
	void deleteRemovesEveryItemOfTheSession() {
		String id = UUID.randomUUID().toString();
		repository.save(Session.builder()
			.id(id)
			.metadata(SessionAttributes.PRINCIPAL_NAME, "user-delete")
			.metadata(SessionAttributes.AGENT_NAME, "agent-delete")
			.build());
		for (int i = 0; i < 30; i++) {
			repository.appendEvent(event(id, "m-" + i));
		}
		assertThat(itemsOf(id)).hasSize(33);

		repository.delete(id);

		assertThat(itemsOf(id)).isEmpty();
		assertThat(repository.getEventVersion(id)).isZero();
	}

	@Test
	void batchLargerThanOneTransactionIsRejected() {
		Session session = repository.save(Session.builder().id(UUID.randomUUID().toString()).build());
		List<SessionEvent> batch = new ArrayList<>();
		for (int i = 0; i <= DynamoDbSessionRepository.MAX_BATCH_SIZE; i++) {
			batch.add(event(session.id(), "m-" + i));
		}

		assertThatIllegalArgumentException().isThrownBy(() -> repository.appendEvents(session.id(), batch, 0));
		assertThat(repository.appendEvents(session.id(), batch.subList(0, DynamoDbSessionRepository.MAX_BATCH_SIZE), 0))
			.isTrue();
		assertThat(repository.findEvents(session.id(), EventFilter.all()))
			.hasSize(DynamoDbSessionRepository.MAX_BATCH_SIZE);
	}

	@Test
	void concurrentAppendsKeepEveryEventInOneOrder() throws Exception {
		Session session = repository.save(Session.builder().id(UUID.randomUUID().toString()).build());
		int threads = 8;
		int perThread = 5;
		ExecutorService executor = Executors.newFixedThreadPool(threads);
		try {
			CountDownLatch start = new CountDownLatch(1);
			List<Future<?>> results = new ArrayList<>();
			for (int t = 0; t < threads; t++) {
				int writer = t;
				results.add(executor.submit(() -> {
					start.await();
					for (int i = 0; i < perThread; i++) {
						repository.appendEvent(event(session.id(), writer + "-" + i));
					}
					return null;
				}));
			}
			start.countDown();
			for (Future<?> result : results) {
				result.get(60, TimeUnit.SECONDS);
			}
		}
		finally {
			executor.shutdownNow();
		}

		List<SessionEvent> events = repository.findEvents(session.id(), EventFilter.all());
		assertThat(events).hasSize(threads * perThread);
		assertThat(repository.getEventVersion(session.id())).isEqualTo(threads * perThread);
		for (int t = 0; t < threads; t++) {
			String prefix = t + "-";
			// Each writer's events keep the order it appended them in
			assertThat(events.stream().map(e -> e.getMessage().getText()).filter(text -> text.startsWith(prefix)))
				.containsExactly(prefix + 0, prefix + 1, prefix + 2, prefix + 3, prefix + 4);
		}
	}

	@Test
	void concurrentReplaysOfOneEventStoreItOnce() throws Exception {
		Session session = repository.save(Session.builder().id(UUID.randomUUID().toString()).build());
		SessionEvent event = event(session.id(), "once");
		int threads = 8;
		ExecutorService executor = Executors.newFixedThreadPool(threads);
		try {
			CountDownLatch start = new CountDownLatch(1);
			List<Future<?>> results = new ArrayList<>();
			for (int t = 0; t < threads; t++) {
				results.add(executor.submit(() -> {
					start.await();
					repository.appendEvent(event);
					return null;
				}));
			}
			start.countDown();
			for (Future<?> result : results) {
				result.get(60, TimeUnit.SECONDS);
			}
		}
		finally {
			executor.shutdownNow();
		}

		assertThat(repository.findEvents(session.id(), EventFilter.all())).extracting(SessionEvent::getId)
			.containsExactly(event.getId());
		assertThat(repository.getEventVersion(session.id())).isEqualTo(1);
	}

	@Test
	void instantsKeepNanosecondPrecision() {
		Instant created = Instant.parse("2026-12-11T08:15:30.123456789Z");
		Instant expires = Instant.parse("2099-01-01T00:00:00.000000001Z");
		Session session = repository
			.save(Session.builder().id(UUID.randomUUID().toString()).createdAt(created).expiresAt(expires).build());

		Session found = repository.findById(session.id());

		assertThat(found).isNotNull();
		assertThat(found.createdAt()).isEqualTo(created);
		assertThat(found.expiresAt()).isEqualTo(expires);
		assertThat(DynamoDbSessionRepository.fromNanos(DynamoDbSessionRepository.toNanos(Instant.EPOCH.minusNanos(1))))
			.isEqualTo(Instant.EPOCH.minusNanos(1));
	}

	@Test
	void builderValidatesItsArguments() {
		assertThatIllegalStateException().isThrownBy(() -> DynamoDbSessionRepository.builder().build());
		assertThatIllegalArgumentException().isThrownBy(() -> DynamoDbSessionRepository.builder().tableName(" "));
		assertThatIllegalArgumentException()
			.isThrownBy(() -> DynamoDbSessionRepository.builder().indexedAttributes(null));
		assertThat(DynamoDbSessionRepository.builder().dynamoDbClient(client).build().getTableName())
			.isEqualTo(DynamoDbSessionRepository.DEFAULT_TABLE_NAME);
	}

	private static SessionEvent event(String sessionId, String text) {
		return SessionEvent.builder().sessionId(sessionId).message(new UserMessage(text)).build();
	}

	private static List<String> itemsOf(String sessionId) {
		return client
			.query(request -> request.tableName("store_tests")
				.consistentRead(true)
				.keyConditionExpression("#pk = :pk")
				.expressionAttributeNames(Map.of("#pk", DynamoDbSessionRepository.PK))
				.expressionAttributeValues(Map.of(":pk", AttributeValue.fromS(sessionId))))
			.items()
			.stream()
			.map(item -> item.get(DynamoDbSessionRepository.SK).s())
			.toList();
	}

}
