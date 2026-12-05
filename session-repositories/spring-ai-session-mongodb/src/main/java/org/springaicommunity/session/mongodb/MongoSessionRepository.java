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
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.Sorts;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.jspecify.annotations.Nullable;

import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.support.SessionEventCodec;
import org.springframework.data.mongodb.core.MongoOperations;
import org.springframework.util.Assert;

/**
 * MongoDB backed {@link SessionRepository}.
 *
 * <p>
 * Sessions live in one collection and their events in another. Each session document
 * carries two counters: {@code version}, incremented once per append call and used for
 * the optimistic lock of {@link #appendEvents(String, List, long)}, and {@code nextSeq},
 * a monotonic sequence that keeps the events in append order.
 *
 * <p>
 * Instants are stored twice where Mongo would round them: as a {@link Date} that can be
 * queried, and as an ISO-8601 string that is read back, so that a timestamp survives the
 * store at its full precision.
 *
 * <p>
 * Indexes are created on first use. Call {@link #initializeIndexes()} to create them
 * earlier, for example at startup.
 */
public final class MongoSessionRepository implements SessionRepository {

	/** The default name of the collection that holds the sessions. */
	public static final String DEFAULT_SESSIONS_COLLECTION = "ai_sessions";

	/** The default name of the collection that holds the session events. */
	public static final String DEFAULT_EVENTS_COLLECTION = "ai_session_events";

	private static final int DUPLICATE_KEY_ERROR_CODE = 11000;

	private static final String ID = "_id";

	private static final String CREATED_AT = "createdAt";

	private static final String CREATED_AT_EXACT = "createdAtExact";

	private static final String EXPIRES_AT = "expiresAt";

	private static final String EXPIRES_AT_EXACT = "expiresAtExact";

	private static final String METADATA = "metadata";

	private static final String VERSION = "version";

	private static final String NEXT_SEQ = "nextSeq";

	private static final String SESSION_ID = "sessionId";

	private static final String EVENT_ID = "eventId";

	private static final String SEQ = "seq";

	private static final String TIMESTAMP = "timestamp";

	private static final String TYPE = "type";

	private static final String MESSAGE_TYPE = "messageType";

	private static final String TEXT = "text";

	private static final String PAYLOAD = "payload";

	private static final String EVENT_METADATA = "eventMetadata";

	private final MongoOperations mongoOperations;

	private final String sessionsCollection;

	private final String eventsCollection;

	private final SessionEventCodec codec;

	private final AtomicBoolean indexesInitialized = new AtomicBoolean();

	private MongoSessionRepository(Builder builder) {
		Assert.notNull(builder.mongoOperations, "mongoOperations must be set");
		this.mongoOperations = builder.mongoOperations;
		this.sessionsCollection = builder.sessionsCollection;
		this.eventsCollection = builder.eventsCollection;
		this.codec = builder.codec;
	}

	/**
	 * Returns a builder.
	 * @return a new builder
	 */
	public static Builder builder() {
		return new Builder();
	}

	/**
	 * Creates the indexes of both collections. Safe to call more than once; it is also
	 * called on the first use of the repository.
	 */
	public void initializeIndexes() {
		MongoCollection<Document> sessions = this.mongoOperations.getCollection(this.sessionsCollection);
		sessions.createIndex(Indexes.ascending(EXPIRES_AT));
		MongoCollection<Document> events = this.mongoOperations.getCollection(this.eventsCollection);
		events.createIndex(Indexes.ascending(SESSION_ID, SEQ));
		events.createIndex(Indexes.ascending(SESSION_ID, EVENT_ID), new IndexOptions().unique(true));
		this.indexesInitialized.set(true);
	}

	private MongoCollection<Document> sessions() {
		ensureIndexes();
		return this.mongoOperations.getCollection(this.sessionsCollection);
	}

	private MongoCollection<Document> events() {
		ensureIndexes();
		return this.mongoOperations.getCollection(this.eventsCollection);
	}

	private void ensureIndexes() {
		if (!this.indexesInitialized.get()) {
			initializeIndexes();
		}
	}

	@Override
	public Session save(Session session) {
		Assert.notNull(session, "session must not be null");
		Document stored = sessions().findOneAndUpdate(Filters.eq(ID, session.id()),
				Updates.combine(Updates.setOnInsert(CREATED_AT, Date.from(session.createdAt())),
						Updates.setOnInsert(CREATED_AT_EXACT, session.createdAt().toString()),
						Updates.set(EXPIRES_AT, toDate(session.expiresAt())),
						Updates.set(EXPIRES_AT_EXACT,
								session.expiresAt() != null ? session.expiresAt().toString() : null),
						Updates.set(METADATA, new Document(session.metadata())), Updates.setOnInsert(VERSION, 0L),
						Updates.setOnInsert(NEXT_SEQ, 0L)),
				new FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER));
		Assert.state(stored != null, "upsert returned no document");
		return toSession(stored);
	}

	@Override
	public boolean saveIfAbsent(Session session) {
		Assert.notNull(session, "session must not be null");
		Document doc = new Document(ID, session.id()).append(CREATED_AT, Date.from(session.createdAt()))
			.append(CREATED_AT_EXACT, session.createdAt().toString())
			.append(EXPIRES_AT, toDate(session.expiresAt()))
			.append(EXPIRES_AT_EXACT, session.expiresAt() != null ? session.expiresAt().toString() : null)
			.append(METADATA, new Document(session.metadata()))
			.append(VERSION, 0L)
			.append(NEXT_SEQ, 0L);
		try {
			sessions().insertOne(doc);
			return true;
		}
		catch (MongoWriteException ex) {
			if (isDuplicateKey(ex)) {
				return false;
			}
			throw ex;
		}
	}

	@Override
	public @Nullable Session findById(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be empty");
		Document doc = sessions().find(Filters.eq(ID, sessionId)).first();
		return doc != null ? toSession(doc) : null;
	}

	@Override
	public List<Session> findByMetadata(String key, String value) {
		Assert.hasText(key, "key must not be empty");
		Assert.notNull(value, "value must not be null");
		// Compared as a string, so that a stored 4242L matches "4242".
		Document asString = new Document("$convert",
				new Document("input", "$" + METADATA + "." + key).append("to", "string").append("onError", null));
		List<Session> found = new ArrayList<>();
		sessions().find(Filters.expr(new Document("$eq", List.of(asString, value))))
			.sort(Sorts.ascending(CREATED_AT, ID))
			.forEach(doc -> found.add(toSession(doc)));
		return found;
	}

	@Override
	public void delete(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be empty");
		events().deleteMany(Filters.eq(SESSION_ID, sessionId));
		sessions().deleteOne(Filters.eq(ID, sessionId));
	}

	@Override
	public int deleteExpiredSessions(Instant before) {
		Assert.notNull(before, "before must not be null");
		List<String> expiredIds = new ArrayList<>();
		sessions().find(Filters.lt(EXPIRES_AT, Date.from(before))).forEach(doc -> expiredIds.add(doc.getString(ID)));
		if (expiredIds.isEmpty()) {
			return 0;
		}
		events().deleteMany(Filters.in(SESSION_ID, expiredIds));
		return (int) sessions().deleteMany(Filters.in(ID, expiredIds)).getDeletedCount();
	}

	@Override
	public void appendEvent(SessionEvent event) {
		Assert.notNull(event, "event must not be null");
		String sessionId = event.getSessionId();
		if (events()
			.countDocuments(Filters.and(Filters.eq(SESSION_ID, sessionId), Filters.eq(EVENT_ID, event.getId()))) > 0) {
			return; // an idempotent replay
		}
		Document before = sessions().findOneAndUpdate(Filters.eq(ID, sessionId),
				Updates.combine(Updates.inc(VERSION, 1L), Updates.inc(NEXT_SEQ, 1L)),
				new FindOneAndUpdateOptions().returnDocument(ReturnDocument.BEFORE));
		if (before == null) {
			throw new IllegalArgumentException("Session not found: " + sessionId);
		}
		try {
			events().insertOne(toDocument(event, before.getLong(NEXT_SEQ)));
		}
		catch (MongoWriteException ex) {
			if (!isDuplicateKey(ex)) {
				throw ex;
			}
		}
	}

	@Override
	public boolean appendEvents(String sessionId, List<SessionEvent> events, long expectedVersion) {
		Assert.hasText(sessionId, "sessionId must not be empty");
		Assert.notEmpty(events, "events must not be empty");
		Set<String> ids = new HashSet<>();
		for (SessionEvent event : events) {
			Assert.isTrue(sessionId.equals(event.getSessionId()),
					() -> "Event " + event.getId() + " does not belong to session " + sessionId);
			Assert.isTrue(ids.add(event.getId()),
					() -> "Duplicate event id " + event.getId() + " in session " + sessionId);
		}
		Assert.isTrue(sessions().countDocuments(Filters.eq(ID, sessionId)) > 0,
				() -> "Session not found: " + sessionId);
		Assert.isTrue(
				events().countDocuments(Filters.and(Filters.eq(SESSION_ID, sessionId), Filters.in(EVENT_ID, ids))) == 0,
				() -> "Event id already exists in session " + sessionId);

		Document before = sessions().findOneAndUpdate(
				Filters.and(Filters.eq(ID, sessionId), Filters.eq(VERSION, expectedVersion)),
				Updates.combine(Updates.inc(VERSION, 1L), Updates.inc(NEXT_SEQ, (long) events.size())),
				new FindOneAndUpdateOptions().returnDocument(ReturnDocument.BEFORE));
		if (before == null) {
			return false; // a version conflict
		}
		long firstSeq = before.getLong(NEXT_SEQ);
		List<Document> documents = new ArrayList<>(events.size());
		for (int i = 0; i < events.size(); i++) {
			documents.add(toDocument(events.get(i), firstSeq + i));
		}
		events().insertMany(documents);
		return true;
	}

	@Override
	public long getEventVersion(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be empty");
		Document doc = sessions().find(Filters.eq(ID, sessionId)).first();
		return doc != null ? doc.getLong(VERSION) : 0L;
	}

	@Override
	public List<SessionEvent> findEvents(String sessionId, EventFilter filter) {
		Assert.hasText(sessionId, "sessionId must not be empty");
		Assert.notNull(filter, "filter must not be null");
		List<SessionEvent> all = new ArrayList<>();
		events().find(Filters.eq(SESSION_ID, sessionId))
			.sort(Sorts.ascending(SEQ))
			.forEach(doc -> all.add(toEvent(doc)));
		return filter.apply(all);
	}

	private Session toSession(Document doc) {
		Session.Builder builder = Session.builder()
			.id(doc.getString(ID))
			.createdAt(instant(doc.getString(CREATED_AT_EXACT), doc.getDate(CREATED_AT)))
			.metadata(metadata(doc.get(METADATA)));
		Instant expiresAt = instant(doc.getString(EXPIRES_AT_EXACT), doc.getDate(EXPIRES_AT));
		if (expiresAt != null) {
			builder.expiresAt(expiresAt);
		}
		return builder.build();
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> metadata(@Nullable Object stored) {
		return stored instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
	}

	private static @Nullable Instant instant(@Nullable String exact, @Nullable Date date) {
		if (exact != null) {
			return Instant.parse(exact);
		}
		return date != null ? date.toInstant() : null;
	}

	private static @Nullable Date toDate(@Nullable Instant instant) {
		return instant != null ? Date.from(instant) : null;
	}

	private Document toDocument(SessionEvent event, long seq) {
		SessionEventCodec.EncodedEvent encoded = this.codec.encode(event);
		return new Document().append(SESSION_ID, event.getSessionId())
			.append(EVENT_ID, event.getId())
			.append(SEQ, seq)
			.append(TIMESTAMP, event.getTimestamp().toString())
			.append(TYPE, encoded.type().name())
			.append(MESSAGE_TYPE, encoded.messageType() != null ? encoded.messageType().name() : null)
			.append(TEXT, encoded.text())
			.append(PAYLOAD, encoded.payload())
			.append(EVENT_METADATA, this.codec.toJson(event.getMetadata()));
	}

	private SessionEvent toEvent(Document doc) {
		String messageType = doc.getString(MESSAGE_TYPE);
		SessionEventCodec.EncodedEvent encoded = new SessionEventCodec.EncodedEvent(EventType.of(doc.getString(TYPE)),
				messageType != null ? MessageType.valueOf(messageType) : null, doc.getString(TEXT),
				doc.getString(PAYLOAD));
		String eventMetadata = doc.getString(EVENT_METADATA);
		return this.codec.decode(encoded)
			.id(doc.getString(EVENT_ID))
			.sessionId(doc.getString(SESSION_ID))
			.timestamp(Instant.parse(doc.getString(TIMESTAMP)))
			.metadata(eventMetadata != null ? this.codec.fromJsonMap(eventMetadata) : Map.of())
			.build();
	}

	private static boolean isDuplicateKey(MongoWriteException ex) {
		return ex.getError().getCode() == DUPLICATE_KEY_ERROR_CODE;
	}

	/**
	 * Builder of a {@link MongoSessionRepository}.
	 */
	public static final class Builder {

		private @Nullable MongoOperations mongoOperations;

		private String sessionsCollection = DEFAULT_SESSIONS_COLLECTION;

		private String eventsCollection = DEFAULT_EVENTS_COLLECTION;

		private SessionEventCodec codec = new SessionEventCodec();

		private Builder() {
		}

		/**
		 * Sets the MongoDB access, required.
		 * @param mongoOperations the {@code MongoTemplate} or other operations
		 * @return this builder
		 */
		public Builder mongoOperations(MongoOperations mongoOperations) {
			this.mongoOperations = mongoOperations;
			return this;
		}

		/**
		 * Sets the name of the sessions collection.
		 * @param sessionsCollection the collection name
		 * @return this builder
		 */
		public Builder sessionsCollection(String sessionsCollection) {
			Assert.hasText(sessionsCollection, "sessionsCollection must not be empty");
			this.sessionsCollection = sessionsCollection;
			return this;
		}

		/**
		 * Sets the name of the events collection.
		 * @param eventsCollection the collection name
		 * @return this builder
		 */
		public Builder eventsCollection(String eventsCollection) {
			Assert.hasText(eventsCollection, "eventsCollection must not be empty");
			this.eventsCollection = eventsCollection;
			return this;
		}

		/**
		 * Sets the codec that turns an event into its stored form.
		 * @param codec the codec
		 * @return this builder
		 */
		public Builder codec(SessionEventCodec codec) {
			Assert.notNull(codec, "codec must not be null");
			this.codec = codec;
			return this;
		}

		/**
		 * Builds the repository.
		 * @return the repository
		 */
		public MongoSessionRepository build() {
			return new MongoSessionRepository(this);
		}

	}

}
