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

package org.springaicommunity.session.mongodb;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/**
 * The repository behind a {@link DefaultSessionService}, and its custom collections.
 */
class MongoSessionRepositoryTests {

	private final MongoSessionRepository repository = MongoSessionRepository.builder()
		.mongoOperations(MongoTestSupport.template("session-test"))
		.sessionsCollection("custom_sessions")
		.eventsCollection("custom_events")
		.build();

	private final SessionService service = DefaultSessionService.builder().sessionRepository(this.repository).build();

	@Test
	void serviceStoresAndReadsMessagesInAppendOrder() {
		String id = newId();
		this.service.create(CreateSessionRequest.builder().id(id).metadata("tenantId", "t1").build());
		this.service.appendMessage(id, new UserMessage("question"));
		this.service.appendMessage(id, new AssistantMessage("answer"));

		assertThat(this.service.getMessages(id)).extracting(m -> m.getText()).containsExactly("question", "answer");
		assertThat(this.service.findById(id).metadata()).containsEntry("tenantId", "t1");
		assertThat(this.service.findByMetadata("tenantId", "t1")).extracting(Session::id).containsExactly(id);
	}

	@Test
	void unknownSessionHasNoMessages() {
		assertThat(this.service.getMessages(newId())).isEmpty();
		assertThat(this.repository.findById(newId())).isNull();
	}

	@Test
	void appendToAnUnknownSessionIsRejected() {
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.service.appendMessage(newId(), new UserMessage("x")));
	}

	@Test
	void appendEventsUsesOptimisticLocking() {
		String id = newId();
		this.service.create(CreateSessionRequest.builder().id(id).build());
		long version = this.repository.getEventVersion(id);

		assertThat(this.repository.appendEvents(id, List.of(event(id, "a"), event(id, "b")), version)).isTrue();
		assertThat(this.repository.appendEvents(id, List.of(event(id, "stale")), version)).isFalse();
		assertThat(this.repository.getEventVersion(id)).isEqualTo(version + 1);
		assertThat(this.service.getMessages(id)).extracting(m -> m.getText()).containsExactly("a", "b");
	}

	@Test
	void deleteRemovesTheSessionAndItsEvents() {
		String id = newId();
		this.repository.save(Session.builder().id(id).build());
		this.repository.appendEvent(event(id, "bye"));

		this.repository.delete(id);

		assertThat(this.repository.findById(id)).isNull();
		assertThat(this.repository.findEvents(id, EventFilter.all())).isEmpty();
	}

	@Test
	void deleteExpiredSessionsRemovesOnlyExpiredOnes() {
		String expired = newId();
		String alive = newId();
		this.repository.save(Session.builder().id(expired).expiresAt(Instant.now().minusSeconds(10)).build());
		this.repository.save(Session.builder().id(alive).expiresAt(Instant.now().plusSeconds(600)).build());

		assertThat(this.repository.deleteExpiredSessions(Instant.now())).isGreaterThanOrEqualTo(1);

		assertThat(this.repository.findById(expired)).isNull();
		assertThat(this.repository.findById(alive)).isNotNull();
	}

	private static SessionEvent event(String sessionId, String text) {
		return SessionEvent.builder()
			.id(newId())
			.sessionId(sessionId)
			.timestamp(Instant.now())
			.type(EventType.MESSAGE)
			.message(new UserMessage(text))
			.build();
	}

	private static String newId() {
		return UUID.randomUUID().toString();
	}

}
