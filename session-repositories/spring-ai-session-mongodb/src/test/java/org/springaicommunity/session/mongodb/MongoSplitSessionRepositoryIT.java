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

import java.util.List;
import java.util.Set;

import org.bson.Document;
import org.junit.jupiter.api.Test;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.compaction.CompactionBoundary;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.data.mongodb.core.query.Criteria.where;

/**
 * Runs the {@link SessionRepository} contract against {@link MongoSplitSessionRepository}
 * on a single-node MongoDB replica set, plus its layout.
 *
 * @author Mandeep Gill
 */
class MongoSplitSessionRepositoryIT extends AbstractMongoSessionRepositoryIT {

	private static final String EVENTS = SESSIONS + "_event";

	@Override
	MongoTemplate template() {
		return MongoSessionTestSupport.replicaSetTemplate();
	}

	@Override
	SessionRepository createRepository(MongoTemplate template, Set<String> indexedAttributes) {
		return MongoSplitSessionRepository.builder()
			.mongoTemplate(template)
			.indexedAttributes(indexedAttributes)
			.build();
	}

	@Test
	void sessionAndEachEventAreDocumentsOfTheirOwn() {
		Session session = newSession("user-layout");
		append(session.id(), new UserMessage("hi"));
		Query events = Query.query(where("sessionId").is(session.id()));

		Document doc = template().findById(session.id(), Document.class, SESSIONS);

		assertThat(doc).isNotNull().containsEntry("version", 1L).containsEntry("next", 1L).doesNotContainKey("events");
		assertThat(template().find(events, Document.class, EVENTS)).singleElement()
			.satisfies(event -> assertThat(event).containsEntry("seq", 0L)
				.containsEntry("type", "MESSAGE")
				.containsEntry("text", "hi"));

		this.repository.delete(session.id());
		assertThat(template().findById(session.id(), Document.class, SESSIONS)).isNull();
		assertThat(template().find(events, Document.class, EVENTS)).isEmpty();
	}

	@Test
	void sessionRecreatedAfterDeleteStartsWithAnEmptyLog() {
		Session session = newSession("user-recreate");
		append(session.id(), new UserMessage("old"));
		this.repository.delete(session.id());

		this.repository.save(
				Session.builder().id(session.id()).metadata(SessionAttributes.PRINCIPAL_NAME, "user-recreate").build());
		append(session.id(), new UserMessage("new"));

		assertThat(texts(session.id(), EventFilter.all())).containsExactly("new");
		assertThat(this.repository.getEventVersion(session.id())).isEqualTo(1L);
		assertThat(template().find(Query.query(where("sessionId").is(session.id())), Document.class, EVENTS))
			.extracting(event -> event.get("seq"))
			.isEqualTo(List.of(0L));
	}

	@Test
	void activeViewReadsTheEventsANewerBoundaryNamesFromBeforeAnOlderOne() {
		String id = newSession("user-two-boundaries").id();
		List.of("e1", "e2", "e3", "e4").forEach(eventId -> appendUser(id, eventId));
		appendCompaction(id, "b1", List.of(), "s1", List.of("e4"));
		appendUser(id, "e5");
		// e1 and e2 come before b1, which names neither
		appendCompaction(id, "b2", List.of("e1"), "s2", List.of("e2"));
		appendUser(id, "e6");

		List<SessionEvent> active = this.repository.findEvents(id, EventFilter.active());

		List<SessionEvent> expected = EventFilter.active().apply(this.repository.findEvents(id, EventFilter.all()));
		assertThat(active).extracting(SessionEvent::getId)
			.isEqualTo(expected.stream().map(SessionEvent::getId).toList())
			.contains("e1", "e2", "s2", "e6");
	}

	private void appendUser(String sessionId, String eventId) {
		this.repository.appendEvent(
				SessionEvent.builder().id(eventId).sessionId(sessionId).message(new UserMessage(eventId)).build());
	}

	private void appendCompaction(String sessionId, String boundaryId, List<String> pinned, String summaryId,
			List<String> preserved) {
		CompactionBoundary boundary = new CompactionBoundary(boundaryId, pinned, List.of(summaryId), preserved, 1, 0,
				"test");
		SessionEvent boundaryEvent = SessionEvent.builder()
			.id(boundaryId)
			.sessionId(sessionId)
			.type(EventType.COMPACTION)
			.payload(boundary.toPayload())
			.build();
		SessionEvent summary = SessionEvent.builder()
			.id(summaryId)
			.sessionId(sessionId)
			.message(new AssistantMessage("summary"))
			.metadata(SessionEvent.METADATA_SYNTHETIC, true)
			.build();
		long version = this.repository.getEventVersion(sessionId);
		assertThat(this.repository.appendEvents(sessionId, List.of(boundaryEvent, summary), version)).isTrue();
	}

	@Test
	void builderNeedsTemplate() {
		assertThatThrownBy(() -> MongoSplitSessionRepository.builder().build())
			.isInstanceOf(IllegalArgumentException.class);
	}

}
