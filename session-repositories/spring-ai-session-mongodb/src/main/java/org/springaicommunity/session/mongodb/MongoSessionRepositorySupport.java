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
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.support.SessionEventCodec;
import org.springframework.ai.session.support.SessionEventCodec.EncodedEvent;
import org.springframework.data.annotation.Id;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.IndexOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.util.Assert;

import static org.springframework.data.mongodb.core.query.Criteria.where;

/**
 * The parts the two MongoDB repositories share: the session document, which both keep the
 * same way, and the stored form of an event.
 *
 * <p>
 * Times are stored as epoch microseconds in a {@code long}, because a BSON date keeps
 * only milliseconds. Metadata goes through the codec's JSON and is stored as a
 * sub-document, so it reads back as the same map the JDBC store returns.
 *
 * @author Mandeep Gill
 * @since 0.13.0
 */
abstract sealed class MongoSessionRepositorySupport implements SessionRepository
		permits MongoEmbeddedSessionRepository, MongoSplitSessionRepository {

	// The metadata keys that are always indexed for findByMetadata
	static final Set<String> DEFAULT_INDEXED_ATTRIBUTES = Set.of(SessionAttributes.PRINCIPAL_NAME);

	// Field names of the session document
	static final String ID = "_id";

	static final String CREATED_AT = "createdAt";

	static final String EXPIRES_AT = "expiresAt";

	static final String METADATA = "metadata";

	// The string copy of each indexed attribute that findByMetadata queries
	static final String INDEX = "index";

	static final String VERSION = "version";

	final MongoTemplate mongoTemplate;

	final String collection;

	final Set<String> indexedAttributes;

	final SessionEventCodec codec = new SessionEventCodec(JsonMapper.builder().build());

	MongoSessionRepositorySupport(MongoTemplate mongoTemplate, String collection, Set<String> indexedAttributes) {
		this.mongoTemplate = mongoTemplate;
		this.collection = collection;
		this.indexedAttributes = Set.copyOf(indexedAttributes);
	}

	/**
	 * The session fields as {@link #findById} reads them; the rest of the document is
	 * left out of the read.
	 */
	record SessionDoc(@Id String id, long createdAt, @Nullable Long expiresAt, Document metadata) {
	}

	/**
	 * One {@link SessionEvent} as {@link SessionEventCodec} encodes it.
	 *
	 * @param eventId the event's id, unique within its session
	 * @param ts the event's time in epoch microseconds
	 * @param payload the codec's JSON payload as a sub-document, readable in mongosh
	 */
	record EventDoc(String eventId, long ts, String type, @Nullable MessageType messageType, @Nullable String text,
			Document payload, Document metadata) {
	}

	// --- sessions

	/**
	 * Upserts the session fields. The creation time and the version are set on insert
	 * only, and the events are never touched.
	 */
	@Override
	public Session save(Session session) {
		Assert.notNull(session, "session must not be null");
		Document metadata = toDocument(session.metadata());
		Update update = new Update().setOnInsert(CREATED_AT, toMicros(session.createdAt()))
			.set(EXPIRES_AT, toMicrosOrNull(session.expiresAt()))
			.set(METADATA, metadata)
			.set(INDEX, mkIndex(metadata))
			.setOnInsert(VERSION, 0L);
		addInsertFields(update);
		this.mongoTemplate.upsert(byId(session.id()), update, this.collection);
		// Re-read: an update keeps the stored creation time, so the input is not what
		// was saved
		return Objects.requireNonNull(findById(session.id()), () -> "Session vanished after save: " + session.id());
	}

	/**
	 * Inserts the session unless its id exists. Every field is set on insert only, so the
	 * upsert is one atomic insert-or-nothing; of two concurrent upserts of one id, the
	 * server retries the loser as an update, which changes nothing.
	 */
	@Override
	public boolean saveIfAbsent(Session session) {
		Assert.notNull(session, "session must not be null");
		Document metadata = toDocument(session.metadata());
		Update update = new Update().setOnInsert(CREATED_AT, toMicros(session.createdAt()))
			.setOnInsert(EXPIRES_AT, toMicrosOrNull(session.expiresAt()))
			.setOnInsert(METADATA, metadata)
			.setOnInsert(INDEX, mkIndex(metadata))
			.setOnInsert(VERSION, 0L);
		addInsertFields(update);
		return this.mongoTemplate.upsert(byId(session.id()), update, this.collection).getUpsertedId() != null;
	}

	/** Adds the fields a model sets on the session document when it is created. */
	abstract void addInsertFields(Update update);

	@Override
	public @Nullable Session findById(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		SessionDoc doc = this.mongoTemplate.findOne(withSessionFields(byId(sessionId)), SessionDoc.class,
				this.collection);
		return (doc != null) ? mkSession(doc) : null;
	}

	/**
	 * Queries the string copy of the attribute, oldest first. A name that is not indexed
	 * finds nothing.
	 */
	@Override
	public List<Session> findByMetadata(String name, String value) {
		Assert.hasText(name, "name must not be null or empty");
		Assert.notNull(value, "value must not be null");
		if (!this.indexedAttributes.contains(name)) {
			return List.of();
		}
		Query query = Query.query(where(INDEX + "." + name).is(value)).with(Sort.by(CREATED_AT, ID));
		return this.mongoTemplate.find(withSessionFields(query), SessionDoc.class, this.collection)
			.stream()
			.map(this::mkSession)
			.toList();
	}

	@Override
	public long getEventVersion(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		Query query = byId(sessionId);
		query.fields().include(VERSION);
		Document doc = this.mongoTemplate.findOne(query, Document.class, this.collection);
		return (doc != null) ? doc.get(VERSION, Number.class).longValue() : 0L;
	}

	/** Creates the indexes of the session collection: one per indexed attribute. */
	void createSessionIndexes() {
		IndexOperations indexes = this.mongoTemplate.indexOps(this.collection);
		for (String name : this.indexedAttributes) {
			indexes.createIndex(new Index().on(INDEX + "." + name, Sort.Direction.ASC)
				.on(CREATED_AT, Sort.Direction.ASC)
				.on(ID, Sort.Direction.ASC));
		}
		indexes.createIndex(new Index().on(EXPIRES_AT, Sort.Direction.ASC));
	}

	boolean exists(String sessionId) {
		return this.mongoTemplate.exists(byId(sessionId), this.collection);
	}

	/**
	 * Checks a batch for {@link #appendEvents}: at least one event, all of the session,
	 * and no id twice.
	 */
	static void checkBatch(String sessionId, List<SessionEvent> events) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		Assert.notEmpty(events, "events must not be empty");
		Set<String> ids = new HashSet<>();
		for (SessionEvent event : events) {
			Assert.isTrue(sessionId.equals(event.getSessionId()),
					() -> "Event '" + event.getId() + "' belongs to session '" + event.getSessionId() + "'");
			Assert.isTrue(ids.add(event.getId()), () -> "Event id '" + event.getId() + "' appears twice in the batch");
		}
	}

	// --- mappers

	static Query byId(String sessionId) {
		return Query.query(where(ID).is(sessionId));
	}

	private static Query withSessionFields(Query query) {
		query.fields().include(CREATED_AT, EXPIRES_AT, METADATA);
		return query;
	}

	/**
	 * The string copy of each indexed attribute the metadata holds. The metadata is the
	 * session's as it reads back, so the copy is the text a lookup compares against.
	 */
	private Document mkIndex(Document metadata) {
		Document index = new Document();
		for (String name : this.indexedAttributes) {
			Object value = metadata.get(name);
			if (value != null) {
				index.put(name, String.valueOf(value));
			}
		}
		return index;
	}

	private Session mkSession(SessionDoc doc) {
		Long expiresAt = doc.expiresAt();
		return Session.builder()
			.id(doc.id())
			.createdAt(fromMicros(doc.createdAt()))
			.expiresAt((expiresAt != null) ? fromMicros(expiresAt) : null)
			.metadata(doc.metadata())
			.build();
	}

	EventDoc mkEventDoc(SessionEvent event) {
		EncodedEvent encoded = this.codec.encode(event);
		return new EventDoc(event.getId(), toMicros(event.getTimestamp()), encoded.type().name(), encoded.messageType(),
				encoded.text(), Document.parse(encoded.payload()), toDocument(event.getMetadata()));
	}

	SessionEvent mkEvent(String sessionId, EventDoc doc) {
		EncodedEvent encoded = new EncodedEvent(EventType.of(doc.type()), doc.messageType(), doc.text(),
				doc.payload().toJson());
		return this.codec.decode(encoded)
			.id(doc.eventId())
			.sessionId(sessionId)
			.timestamp(fromMicros(doc.ts()))
			.metadata(doc.metadata())
			.build();
	}

	/** A map through the codec's JSON, as a document: what the JDBC store reads back. */
	private Document toDocument(Map<String, Object> map) {
		return new Document(this.codec.fromJsonMap(this.codec.toJson(map)));
	}

	static long toMicros(Instant instant) {
		return ChronoUnit.MICROS.between(Instant.EPOCH, instant);
	}

	private static @Nullable Long toMicrosOrNull(@Nullable Instant instant) {
		return (instant != null) ? toMicros(instant) : null;
	}

	static Instant fromMicros(long micros) {
		return Instant.EPOCH.plus(micros, ChronoUnit.MICROS);
	}

	/**
	 * Checks what a builder was given: a template, and indexed attribute names that are
	 * plain field names. Rejects a database that reads from secondaries, which lag behind
	 * the primary so a read could miss a write just made, and one that doesn't
	 * acknowledge writes, so a failed compare-and-set would look like success.
	 */
	static MongoTemplate checkSettings(@Nullable MongoTemplate mongoTemplate, Set<String> indexedAttributes) {
		Assert.notNull(mongoTemplate, "mongoTemplate must be set");
		for (String name : indexedAttributes) {
			Assert.isTrue(!name.contains(".") && !name.startsWith("$"),
					() -> "Indexed attribute '" + name + "' must not contain '.' or start with '$'");
		}
		MongoDatabase database = mongoTemplate.getDb();
		Assert.isTrue(ReadPreference.primary().equals(database.getReadPreference()),
				"The database must read from the primary, not from secondaries");
		// A read preference set on the template overrides the database's
		Assert.isTrue(
				!mongoTemplate.hasReadPreference()
						|| ReadPreference.primary().equals(mongoTemplate.getReadPreference()),
				"The template must read from the primary, not from secondaries");
		WriteConcern writeConcern = database.getWriteConcern();
		Assert.isTrue(writeConcern.isAcknowledged(), "The database must acknowledge writes");
		return mongoTemplate;
	}

	/** The indexed attributes a builder was given, with the defaults added. */
	static Set<String> withDefaultAttributes(Set<String> indexedAttributes) {
		Assert.notNull(indexedAttributes, "indexedAttributes must not be null");
		Set<String> names = new HashSet<>(indexedAttributes);
		names.addAll(DEFAULT_INDEXED_ATTRIBUTES);
		return names;
	}

}
