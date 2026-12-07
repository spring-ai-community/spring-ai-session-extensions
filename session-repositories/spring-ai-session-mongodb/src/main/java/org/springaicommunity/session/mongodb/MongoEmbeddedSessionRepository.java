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
import java.util.Set;

import org.jspecify.annotations.Nullable;

import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.util.Assert;

import static org.springframework.data.mongodb.core.query.Criteria.where;

/**
 * A {@link SessionRepository} on MongoDB that keeps each session in one document, with
 * its events in an array inside it.
 *
 * <p>
 * Every write is an update of one document, which MongoDB applies atomically, so the
 * repository needs no transactions and runs on a standalone server. The cost is MongoDB's
 * 16 MB document limit: a session's log can't grow past it, and an append that would
 * cross it fails. It suits bounded sessions, such as one agent run.
 *
 * <p>
 * Event ids are scoped per session.
 *
 * @author Mandeep Gill
 * @since 0.13.0
 * @see MongoSplitSessionRepository
 */
public final class MongoEmbeddedSessionRepository extends MongoSessionRepositorySupport {

	/** The collection used unless {@link Builder#collection(String)} sets another. */
	public static final String DEFAULT_COLLECTION = "ai_session";

	private static final String EVENTS = "events";

	private static final String EVENT_ID = EVENTS + ".eventId";

	private MongoEmbeddedSessionRepository(MongoTemplate mongoTemplate, String collection,
			Set<String> indexedAttributes) {
		super(mongoTemplate, collection, indexedAttributes);
	}

	/** Returns a new {@link Builder}. */
	public static Builder builder() {
		return new Builder();
	}

	/** The session document's log, as {@link #findEvents} reads it. */
	record LogDoc(@Id String id, List<EventDoc> events) {
	}

	@Override
	void addInsertFields(Update update) {
		update.setOnInsert(EVENTS, List.of());
	}

	@Override
	public void delete(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		this.mongoTemplate.remove(byId(sessionId), this.collection);
	}

	/**
	 * One delete over every expired session. MongoDB checks each document as it deletes
	 * it, so a session whose expiry was just extended no longer matches and is kept.
	 */
	@Override
	public int deleteExpiredSessions(Instant before) {
		Assert.notNull(before, "before must not be null");
		Query query = Query.query(where(EXPIRES_AT).lt(toMicros(before)));
		return (int) this.mongoTemplate.remove(query, this.collection).getDeletedCount();
	}

	/**
	 * One push, guarded by the id not being in the log yet. When nothing matches, the
	 * session is either missing or already holds the event: a retried append.
	 */
	@Override
	public void appendEvent(SessionEvent event) {
		Assert.notNull(event, "event must not be null");
		String sessionId = event.getSessionId();
		Query query = Query.query(where(ID).is(sessionId).and(EVENT_ID).ne(event.getId()));
		Update update = new Update().push(EVENTS, mkEventDoc(event)).inc(VERSION, 1);
		long matched = this.mongoTemplate.updateFirst(query, update, LogDoc.class, this.collection).getMatchedCount();
		if (matched == 0 && !exists(sessionId)) {
			throw new IllegalArgumentException("Session not found: " + sessionId);
		}
	}

	/**
	 * One push of the whole batch, guarded by the version and by none of the ids being in
	 * the log yet. When nothing matches, reads find out which guard failed.
	 */
	@Override
	public boolean appendEvents(String sessionId, List<SessionEvent> events, long expectedVersion) {
		checkBatch(sessionId, events);
		List<String> ids = events.stream().map(SessionEvent::getId).toList();
		Query query = Query.query(where(ID).is(sessionId).and(VERSION).is(expectedVersion).and(EVENT_ID).nin(ids));
		Update update = new Update().push(EVENTS).each(events.stream().map(this::mkEventDoc).toArray()).inc(VERSION, 1);
		if (this.mongoTemplate.updateFirst(query, update, LogDoc.class, this.collection).getMatchedCount() == 1) {
			return true;
		}
		if (!exists(sessionId)) {
			throw new IllegalArgumentException("Session not found: " + sessionId);
		}
		if (getEventVersion(sessionId) != expectedVersion) {
			return false;
		}
		throw new IllegalArgumentException("An event id of the batch is already in the log of " + sessionId);
	}

	/** Reads the session's log in one query and hands it to {@link EventFilter#apply}. */
	@Override
	public List<SessionEvent> findEvents(String sessionId, EventFilter filter) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		Assert.notNull(filter, "filter must not be null");
		Query query = byId(sessionId);
		query.fields().include(EVENTS);
		LogDoc doc = this.mongoTemplate.findOne(query, LogDoc.class, this.collection);
		if (doc == null) {
			return List.of();
		}
		return filter.apply(doc.events().stream().map(event -> mkEvent(sessionId, event)).toList());
	}

	/**
	 * Builds a {@link MongoEmbeddedSessionRepository} on a
	 * {@link #mongoTemplate(MongoTemplate) template}; everything else has a default.
	 */
	public static final class Builder {

		private @Nullable MongoTemplate mongoTemplate;

		private String collection = DEFAULT_COLLECTION;

		private Set<String> indexedAttributes = DEFAULT_INDEXED_ATTRIBUTES;

		private boolean createIndexes = true;

		private Builder() {
		}

		/** The template whose database holds the sessions. */
		public Builder mongoTemplate(MongoTemplate mongoTemplate) {
			Assert.notNull(mongoTemplate, "mongoTemplate must not be null");
			this.mongoTemplate = mongoTemplate;
			return this;
		}

		/**
		 * The collection of the sessions;
		 * {@value MongoEmbeddedSessionRepository#DEFAULT_COLLECTION} by default.
		 */
		public Builder collection(String collection) {
			Assert.hasText(collection, "collection must not be empty");
			this.collection = collection;
			return this;
		}

		/**
		 * The metadata keys {@link MongoEmbeddedSessionRepository#findByMetadata} answers
		 * for. The principal name is always included, and a lookup on any other key finds
		 * nothing.
		 */
		public Builder indexedAttributes(Set<String> indexedAttributes) {
			this.indexedAttributes = withDefaultAttributes(indexedAttributes);
			return this;
		}

		/**
		 * Whether {@link #build()} creates the collection's indexes; {@code true} by
		 * default. Turn it off when the indexes are managed elsewhere.
		 */
		public Builder createIndexes(boolean createIndexes) {
			this.createIndexes = createIndexes;
			return this;
		}

		/** Builds the repository, creating its indexes unless told not to. */
		public MongoEmbeddedSessionRepository build() {
			MongoTemplate template = checkSettings(this.mongoTemplate, this.indexedAttributes);
			MongoEmbeddedSessionRepository repository = new MongoEmbeddedSessionRepository(template, this.collection,
					this.indexedAttributes);
			if (this.createIndexes) {
				repository.createSessionIndexes();
			}
			return repository;
		}

	}

}
