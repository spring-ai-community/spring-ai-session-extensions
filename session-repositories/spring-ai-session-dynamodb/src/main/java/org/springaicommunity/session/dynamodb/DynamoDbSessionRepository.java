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

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CancellationReason;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.Delete;
import software.amazon.awssdk.services.dynamodb.model.DeleteRequest;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes;
import software.amazon.awssdk.services.dynamodb.model.LocalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.Put;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.ScanRequest;
import software.amazon.awssdk.services.dynamodb.model.TransactWriteItem;
import software.amazon.awssdk.services.dynamodb.model.TransactionCanceledException;
import software.amazon.awssdk.services.dynamodb.model.Update;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;
import software.amazon.awssdk.services.dynamodb.waiters.DynamoDbWaiter;

import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.support.SessionEventCodec;
import org.springframework.ai.session.support.SessionEventCodec.EncodedEvent;
import org.springframework.util.Assert;

/**
 * A {@link SessionRepository} backed by a single Amazon DynamoDB table.
 *
 * <p>
 * Every item of a session shares the session id as its partition key, so a session, its
 * index entries and its event log form one item collection:
 * <ul>
 * <li>{@code SESSION}: the session itself, with its event version and the sequence number
 * of the next event;</li>
 * <li>{@code IDX#<attribute>}: one entry per {@linkplain Builder#indexedAttributes
 * indexed} metadata attribute, found through the {@value #METADATA_INDEX} global
 * secondary index;</li>
 * <li>{@code EVT#<event id>}: one entry per event, ordered by its sequence number through
 * the {@value #EVENT_ORDER_INDEX} local secondary index.</li>
 * </ul>
 *
 * <p>
 * Every write that changes the event log is one {@code TransactWriteItems} call that
 * moves the session's sequence number with a condition on its current value, so appends
 * are atomic and ordered, and an event whose id is already in the log is never written
 * twice. A transaction that loses a race is retried against the new state.
 *
 * <p>
 * The {@value #METADATA_INDEX} index is a global secondary index and is updated
 * asynchronously by DynamoDB, so {@link #findByMetadata} may miss a session saved a
 * moment before. Every session it returns is read back with a strongly consistent read
 * and checked against the value asked for.
 *
 * <p>
 * DynamoDB limits an item to 400 KB, so a single event cannot be larger than that, and a
 * transaction to 100 items, so {@link #appendEvents} takes at most
 * {@value #MAX_BATCH_SIZE} events at once.
 *
 * @author Durga Dasepalli
 * @since 0.13.0
 */
public final class DynamoDbSessionRepository implements SessionRepository {

	private static final Logger logger = LoggerFactory.getLogger(DynamoDbSessionRepository.class);

	/** The table name used unless {@link Builder#tableName} sets another. */
	public static final String DEFAULT_TABLE_NAME = "spring_ai_session";

	/** The metadata keys that are always indexed: the principal. */
	public static final Set<String> DEFAULT_INDEXED_ATTRIBUTES = Set.of(SessionAttributes.PRINCIPAL_NAME);

	/** The most events {@link #appendEvents} takes at once. */
	public static final int MAX_BATCH_SIZE = 99;

	/** The local secondary index that orders the event log. */
	public static final String EVENT_ORDER_INDEX = "event_order";

	/** The global secondary index that finds sessions by metadata value. */
	public static final String METADATA_INDEX = "metadata_index";

	static final String PK = "session_id";

	static final String SK = "sk";

	static final String SESSION_SK = "SESSION";

	static final String INDEX_SK_PREFIX = "IDX#";

	static final String EVENT_SK_PREFIX = "EVT#";

	private static final String CREATED_AT = "created_at";

	private static final String EXPIRES_AT = "expires_at";

	private static final String METADATA = "metadata";

	private static final String EVENT_VERSION = "event_version";

	private static final String NEXT_SEQ = "next_seq";

	private static final String REVISION = "revision";

	private static final String INDEX_KEY = "index_key";

	private static final String INDEX_NAME = "index_name";

	private static final String INDEX_VALUE = "index_value";

	private static final String SEQ = "seq";

	private static final String EVENT_ID = "event_id";

	private static final String EVENT_TIMESTAMP = "event_timestamp";

	private static final String EVENT_TYPE = "event_type";

	private static final String MESSAGE_TYPE = "message_type";

	private static final String CONTENT = "content";

	private static final String PAYLOAD = "payload";

	private static final String CONDITIONAL_CHECK_FAILED = "ConditionalCheckFailed";

	private static final int MAX_ATTEMPTS = 100;

	private static final int BATCH_WRITE_SIZE = 25;

	private static final BigInteger NANOS_PER_SECOND = BigInteger.valueOf(1_000_000_000L);

	private final DynamoDbClient client;

	private final String tableName;

	private final Set<String> indexedAttributes;

	private final SessionEventCodec codec;

	private DynamoDbSessionRepository(Builder builder) {
		this.client = Objects.requireNonNull(builder.client);
		this.tableName = builder.tableName;
		this.indexedAttributes = Set.copyOf(builder.indexedAttributes);
		this.codec = builder.codec;
		if (builder.createTable) {
			createTableIfMissing();
		}
	}

	/**
	 * Returns a new builder.
	 * @return the builder
	 */
	public static Builder builder() {
		return new Builder();
	}

	/**
	 * The name of the table this repository uses.
	 * @return the table name
	 */
	public String getTableName() {
		return this.tableName;
	}

	/**
	 * The metadata keys this repository indexes; see {@link #findByMetadata}.
	 * @return the indexed keys
	 */
	public Set<String> getIndexedAttributes() {
		return this.indexedAttributes;
	}

	// -------------------------------------------------------------------------
	// Sessions
	// -------------------------------------------------------------------------

	@Override
	public Session save(Session session) {
		Assert.notNull(session, "session must not be null");
		for (int attempt = 1;; attempt++) {
			Map<String, AttributeValue> current = getSessionItem(session.id());
			List<TransactWriteItem> writes = new ArrayList<>();
			Instant createdAt;
			Map<String, Object> previous;
			if (current == null) {
				createdAt = session.createdAt();
				previous = Map.of();
				writes.add(TransactWriteItem.builder().put(newSessionPut(session)).build());
			}
			else {
				createdAt = fromNanos(current.get(CREATED_AT).n());
				previous = this.codec.fromJsonMap(current.get(METADATA).s());
				writes.add(TransactWriteItem.builder()
					.update(sessionUpdate(session, Long.parseLong(current.get(REVISION).n())))
					.build());
			}
			writes.addAll(indexWrites(session.id(), createdAt, previous, session.metadata()));
			try {
				this.client.transactWriteItems(request -> request.transactItems(writes));
				return Session.builder()
					.id(session.id())
					.createdAt(createdAt)
					.expiresAt(session.expiresAt())
					.metadata(session.metadata())
					.build();
			}
			catch (TransactionCanceledException ex) {
				backOff(attempt, "save", session.id(), ex);
			}
		}
	}

	@Override
	public boolean saveIfAbsent(Session session) {
		Assert.notNull(session, "session must not be null");
		List<TransactWriteItem> writes = new ArrayList<>();
		writes.add(TransactWriteItem.builder().put(newSessionPut(session)).build());
		writes.addAll(indexWrites(session.id(), session.createdAt(), Map.of(), session.metadata()));
		for (int attempt = 1;; attempt++) {
			try {
				this.client.transactWriteItems(request -> request.transactItems(writes));
				return true;
			}
			catch (TransactionCanceledException ex) {
				if (failedCondition(ex, 0)) {
					return false;
				}
				backOff(attempt, "saveIfAbsent", session.id(), ex);
			}
		}
	}

	@Override
	public @Nullable Session findById(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		Map<String, AttributeValue> item = getSessionItem(sessionId);
		return (item != null) ? toSession(item) : null;
	}

	/**
	 * Finds the sessions whose metadata attribute has the given value, compared as a
	 * string and case-sensitively, oldest first. Only {@linkplain #getIndexedAttributes()
	 * indexed} attributes are answered; any other yields an empty list.
	 */
	@Override
	public List<Session> findByMetadata(String name, String value) {
		Assert.hasText(name, "name must not be null or empty");
		Assert.notNull(value, "value must not be null");
		if (!this.indexedAttributes.contains(name)) {
			return List.of();
		}
		QueryRequest query = QueryRequest.builder()
			.tableName(this.tableName)
			.indexName(METADATA_INDEX)
			.keyConditionExpression("#k = :k")
			.expressionAttributeNames(Map.of("#k", INDEX_KEY))
			.expressionAttributeValues(Map.of(":k", AttributeValue.fromS(indexKey(name, value))))
			.build();
		Set<String> ids = new LinkedHashSet<>();
		this.client.queryPaginator(query).items().forEach(item -> ids.add(item.get(PK).s()));
		// The index is eventually consistent and may name a session that has since
		// changed; the session read back settles it
		List<Session> sessions = new ArrayList<>();
		for (String id : ids) {
			Session session = findById(id);
			if (session != null && value.equals(stringValue(session.metadata(), name))) {
				sessions.add(session);
			}
		}
		sessions.sort(Comparator.comparing(Session::createdAt).thenComparing(Session::id));
		return List.copyOf(sessions);
	}

	@Override
	public void delete(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		// The session goes first, so no append can land while the rest is removed
		this.client.deleteItem(request -> request.tableName(this.tableName).key(key(sessionId, SESSION_SK)));
		deleteSessionItems(sessionId);
	}

	@Override
	public int deleteExpiredSessions(Instant before) {
		Assert.notNull(before, "before must not be null");
		AttributeValue cutoff = AttributeValue.fromN(toNanos(before));
		ScanRequest scan = ScanRequest.builder()
			.tableName(this.tableName)
			.consistentRead(true)
			.filterExpression("#sk = :session AND #exp < :before")
			.projectionExpression("#pk")
			.expressionAttributeNames(Map.of("#pk", PK, "#sk", SK, "#exp", EXPIRES_AT))
			.expressionAttributeValues(Map.of(":session", AttributeValue.fromS(SESSION_SK), ":before", cutoff))
			.build();
		List<String> expired = new ArrayList<>();
		this.client.scanPaginator(scan).items().forEach(item -> expired.add(item.get(PK).s()));
		int deleted = 0;
		for (String id : expired) {
			try {
				// Deleted only if still expired: a save may have extended it meanwhile
				this.client.deleteItem(request -> request.tableName(this.tableName)
					.key(key(id, SESSION_SK))
					.conditionExpression("#exp < :before")
					.expressionAttributeNames(Map.of("#exp", EXPIRES_AT))
					.expressionAttributeValues(Map.of(":before", cutoff)));
			}
			catch (ConditionalCheckFailedException ex) {
				continue;
			}
			deleteSessionItems(id);
			deleted++;
		}
		return deleted;
	}

	// -------------------------------------------------------------------------
	// Events
	// -------------------------------------------------------------------------

	@Override
	public void appendEvent(SessionEvent event) {
		Assert.notNull(event, "event must not be null");
		String sessionId = event.getSessionId();
		for (int attempt = 1;; attempt++) {
			Map<String, AttributeValue> session = requireSessionItem(sessionId);
			long next = Long.parseLong(session.get(NEXT_SEQ).n());
			Update update = Update.builder()
				.tableName(this.tableName)
				.key(key(sessionId, SESSION_SK))
				.conditionExpression("#seq = :seq")
				.updateExpression("SET #seq = :nextSeq, #ver = #ver + :one")
				.expressionAttributeNames(Map.of("#seq", NEXT_SEQ, "#ver", EVENT_VERSION))
				.expressionAttributeValues(
						Map.of(":seq", number(next), ":nextSeq", number(next + 1), ":one", number(1)))
				.build();
			List<TransactWriteItem> writes = List.of(TransactWriteItem.builder().update(update).build(),
					TransactWriteItem.builder().put(eventPut(event, next)).build());
			try {
				this.client.transactWriteItems(request -> request.transactItems(writes));
				return;
			}
			catch (TransactionCanceledException ex) {
				if (failedCondition(ex, 1)) {
					// The id is already in the log: a replay, which changes nothing
					return;
				}
				backOff(attempt, "appendEvent", sessionId, ex);
			}
		}
	}

	@Override
	public boolean appendEvents(String sessionId, List<SessionEvent> events, long expectedVersion) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		Assert.notNull(events, "events must not be null");
		if (events.isEmpty()) {
			throw new IllegalArgumentException("events must not be empty");
		}
		if (events.size() > MAX_BATCH_SIZE) {
			throw new IllegalArgumentException(
					"At most " + MAX_BATCH_SIZE + " events can be appended at once, got " + events.size());
		}
		Set<String> ids = new LinkedHashSet<>();
		for (SessionEvent event : events) {
			Assert.notNull(event, "events must not contain null");
			if (!sessionId.equals(event.getSessionId())) {
				throw new IllegalArgumentException("Event '" + event.getId() + "' belongs to session '"
						+ event.getSessionId() + "', not '" + sessionId + "'");
			}
			if (!ids.add(event.getId())) {
				throw new IllegalArgumentException("Event id '" + event.getId() + "' appears twice in the batch");
			}
		}
		for (int attempt = 1;; attempt++) {
			Map<String, AttributeValue> session = requireSessionItem(sessionId);
			if (Long.parseLong(session.get(EVENT_VERSION).n()) != expectedVersion) {
				return false;
			}
			Set<String> logged = existingEventIds(sessionId, ids);
			if (!logged.isEmpty()) {
				throw new IllegalArgumentException(
						"Session '" + sessionId + "' already holds events with ids " + logged);
			}
			long next = Long.parseLong(session.get(NEXT_SEQ).n());
			List<TransactWriteItem> writes = new ArrayList<>();
			writes.add(TransactWriteItem.builder()
				.update(Update.builder()
					.tableName(this.tableName)
					.key(key(sessionId, SESSION_SK))
					.conditionExpression("#ver = :ver AND #seq = :seq")
					.updateExpression("SET #ver = :nextVer, #seq = :nextSeq")
					.expressionAttributeNames(Map.of("#ver", EVENT_VERSION, "#seq", NEXT_SEQ))
					.expressionAttributeValues(
							Map.of(":ver", number(expectedVersion), ":nextVer", number(expectedVersion + 1), ":seq",
									number(next), ":nextSeq", number(next + events.size())))
					.build())
				.build());
			for (int i = 0; i < events.size(); i++) {
				writes.add(TransactWriteItem.builder().put(eventPut(events.get(i), next + i)).build());
			}
			try {
				this.client.transactWriteItems(request -> request.transactItems(writes));
				return true;
			}
			catch (TransactionCanceledException ex) {
				// Re-read: a moved version answers false, a clashing id throws
				backOff(attempt, "appendEvents", sessionId, ex);
			}
		}
	}

	@Override
	public long getEventVersion(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		Map<String, AttributeValue> item = getSessionItem(sessionId);
		return (item != null) ? Long.parseLong(item.get(EVENT_VERSION).n()) : 0L;
	}

	@Override
	public List<SessionEvent> findEvents(String sessionId, EventFilter filter) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		Assert.notNull(filter, "filter must not be null");
		QueryRequest query = QueryRequest.builder()
			.tableName(this.tableName)
			.indexName(EVENT_ORDER_INDEX)
			.consistentRead(true)
			.scanIndexForward(true)
			.keyConditionExpression("#pk = :pk")
			.expressionAttributeNames(Map.of("#pk", PK))
			.expressionAttributeValues(Map.of(":pk", AttributeValue.fromS(sessionId)))
			.build();
		List<SessionEvent> events = new ArrayList<>();
		this.client.queryPaginator(query).items().forEach(item -> events.add(toEvent(item)));
		return filter.apply(events);
	}

	// -------------------------------------------------------------------------
	// Items
	// -------------------------------------------------------------------------

	private Put newSessionPut(Session session) {
		Map<String, AttributeValue> item = new HashMap<>(key(session.id(), SESSION_SK));
		item.put(CREATED_AT, AttributeValue.fromN(toNanos(session.createdAt())));
		Instant expiresAt = session.expiresAt();
		if (expiresAt != null) {
			item.put(EXPIRES_AT, AttributeValue.fromN(toNanos(expiresAt)));
		}
		item.put(METADATA, AttributeValue.fromS(this.codec.toJson(session.metadata())));
		item.put(EVENT_VERSION, number(0));
		item.put(NEXT_SEQ, number(0));
		item.put(REVISION, number(0));
		return Put.builder()
			.tableName(this.tableName)
			.item(item)
			.conditionExpression("attribute_not_exists(#pk)")
			.expressionAttributeNames(Map.of("#pk", PK))
			.build();
	}

	private Update sessionUpdate(Session session, long revision) {
		Map<String, AttributeValue> values = new HashMap<>();
		values.put(":meta", AttributeValue.fromS(this.codec.toJson(session.metadata())));
		values.put(":rev", number(revision));
		values.put(":nextRev", number(revision + 1));
		String expression = "SET #meta = :meta, #rev = :nextRev";
		Instant expiresAt = session.expiresAt();
		if (expiresAt != null) {
			values.put(":exp", AttributeValue.fromN(toNanos(expiresAt)));
			expression += ", #exp = :exp";
		}
		else {
			expression += " REMOVE #exp";
		}
		// The creation time and the event log are left as they are
		return Update.builder()
			.tableName(this.tableName)
			.key(key(session.id(), SESSION_SK))
			.conditionExpression("#rev = :rev")
			.updateExpression(expression)
			.expressionAttributeNames(Map.of("#meta", METADATA, "#rev", REVISION, "#exp", EXPIRES_AT))
			.expressionAttributeValues(values)
			.build();
	}

	private List<TransactWriteItem> indexWrites(String sessionId, Instant createdAt, Map<String, Object> previous,
			Map<String, Object> metadata) {
		List<TransactWriteItem> writes = new ArrayList<>();
		for (String name : this.indexedAttributes) {
			String before = stringValue(previous, name);
			String after = stringValue(metadata, name);
			if (after != null && !after.equals(before)) {
				Map<String, AttributeValue> item = new HashMap<>(key(sessionId, INDEX_SK_PREFIX + name));
				item.put(INDEX_KEY, AttributeValue.fromS(indexKey(name, after)));
				item.put(INDEX_NAME, AttributeValue.fromS(name));
				item.put(INDEX_VALUE, AttributeValue.fromS(after));
				item.put(CREATED_AT, AttributeValue.fromN(toNanos(createdAt)));
				writes.add(TransactWriteItem.builder()
					.put(Put.builder().tableName(this.tableName).item(item).build())
					.build());
			}
			else if (after == null && before != null) {
				writes.add(TransactWriteItem.builder()
					.delete(Delete.builder()
						.tableName(this.tableName)
						.key(key(sessionId, INDEX_SK_PREFIX + name))
						.build())
					.build());
			}
		}
		return writes;
	}

	private Put eventPut(SessionEvent event, long seq) {
		EncodedEvent encoded = this.codec.encode(event);
		Map<String, AttributeValue> item = new HashMap<>(key(event.getSessionId(), EVENT_SK_PREFIX + event.getId()));
		item.put(SEQ, number(seq));
		item.put(EVENT_ID, AttributeValue.fromS(event.getId()));
		item.put(EVENT_TIMESTAMP, AttributeValue.fromN(toNanos(event.getTimestamp())));
		item.put(EVENT_TYPE, AttributeValue.fromS(encoded.type().name()));
		MessageType messageType = encoded.messageType();
		if (messageType != null) {
			item.put(MESSAGE_TYPE, AttributeValue.fromS(messageType.name()));
		}
		String text = encoded.text();
		if (text != null) {
			item.put(CONTENT, AttributeValue.fromS(text));
		}
		item.put(PAYLOAD, AttributeValue.fromS(encoded.payload()));
		item.put(METADATA, AttributeValue.fromS(this.codec.toJson(event.getMetadata())));
		// Written only if the id is not yet in this session's log
		return Put.builder()
			.tableName(this.tableName)
			.item(item)
			.conditionExpression("attribute_not_exists(#sk)")
			.expressionAttributeNames(Map.of("#sk", SK))
			.build();
	}

	private Session toSession(Map<String, AttributeValue> item) {
		AttributeValue expiresAt = item.get(EXPIRES_AT);
		return Session.builder()
			.id(item.get(PK).s())
			.createdAt(fromNanos(item.get(CREATED_AT).n()))
			.expiresAt((expiresAt != null) ? fromNanos(expiresAt.n()) : null)
			.metadata(this.codec.fromJsonMap(item.get(METADATA).s()))
			.build();
	}

	private SessionEvent toEvent(Map<String, AttributeValue> item) {
		AttributeValue messageType = item.get(MESSAGE_TYPE);
		AttributeValue content = item.get(CONTENT);
		EncodedEvent encoded = new EncodedEvent(EventType.of(item.get(EVENT_TYPE).s()),
				(messageType != null) ? MessageType.valueOf(messageType.s()) : null,
				(content != null) ? content.s() : null, item.get(PAYLOAD).s());
		return this.codec.decode(encoded)
			.id(item.get(EVENT_ID).s())
			.sessionId(item.get(PK).s())
			.timestamp(fromNanos(item.get(EVENT_TIMESTAMP).n()))
			.metadata(this.codec.fromJsonMap(item.get(METADATA).s()))
			.build();
	}

	private @Nullable Map<String, AttributeValue> getSessionItem(String sessionId) {
		Map<String, AttributeValue> item = this.client
			.getItem(request -> request.tableName(this.tableName).key(key(sessionId, SESSION_SK)).consistentRead(true))
			.item();
		return (item == null || item.isEmpty()) ? null : item;
	}

	private Map<String, AttributeValue> requireSessionItem(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		Map<String, AttributeValue> item = getSessionItem(sessionId);
		if (item == null) {
			throw new IllegalArgumentException("Session '" + sessionId + "' does not exist");
		}
		return item;
	}

	private Set<String> existingEventIds(String sessionId, Set<String> ids) {
		List<Map<String, AttributeValue>> keys = new ArrayList<>();
		for (String id : ids) {
			keys.add(key(sessionId, EVENT_SK_PREFIX + id));
		}
		Set<String> found = new HashSet<>();
		Map<String, KeysAndAttributes> pending = Map.of(this.tableName,
				KeysAndAttributes.builder()
					.keys(keys)
					.consistentRead(true)
					.projectionExpression("#id")
					.expressionAttributeNames(Map.of("#id", EVENT_ID))
					.build());
		for (int attempt = 1; !pending.isEmpty(); attempt++) {
			Map<String, KeysAndAttributes> request = pending;
			BatchGetItemResponse response = this.client.batchGetItem(builder -> builder.requestItems(request));
			response.responses()
				.getOrDefault(this.tableName, List.of())
				.forEach(item -> found.add(item.get(EVENT_ID).s()));
			pending = response.unprocessedKeys();
			if (!pending.isEmpty()) {
				pause(attempt);
			}
		}
		return found;
	}

	/**
	 * Removes every item of a session but the session itself: its index entries and its
	 * events.
	 */
	private void deleteSessionItems(String sessionId) {
		QueryRequest query = QueryRequest.builder()
			.tableName(this.tableName)
			.consistentRead(true)
			.keyConditionExpression("#pk = :pk")
			.projectionExpression("#pk, #sk")
			.expressionAttributeNames(Map.of("#pk", PK, "#sk", SK))
			.expressionAttributeValues(Map.of(":pk", AttributeValue.fromS(sessionId)))
			.build();
		List<WriteRequest> deletes = new ArrayList<>();
		for (Map<String, AttributeValue> item : this.client.queryPaginator(query).items()) {
			if (SESSION_SK.equals(item.get(SK).s())) {
				// Left to a concurrent save that has created the session again
				continue;
			}
			deletes.add(WriteRequest.builder().deleteRequest(DeleteRequest.builder().key(item).build()).build());
			if (deletes.size() == BATCH_WRITE_SIZE) {
				batchWrite(deletes);
				deletes = new ArrayList<>();
			}
		}
		if (!deletes.isEmpty()) {
			batchWrite(deletes);
		}
	}

	private void batchWrite(List<WriteRequest> writes) {
		Map<String, List<WriteRequest>> pending = Map.of(this.tableName, writes);
		for (int attempt = 1; !pending.isEmpty(); attempt++) {
			Map<String, List<WriteRequest>> request = pending;
			BatchWriteItemResponse response = this.client.batchWriteItem(builder -> builder.requestItems(request));
			pending = response.unprocessedItems();
			if (!pending.isEmpty()) {
				pause(attempt);
			}
		}
	}

	// -------------------------------------------------------------------------
	// Table
	// -------------------------------------------------------------------------

	private void createTableIfMissing() {
		try {
			this.client.describeTable(request -> request.tableName(this.tableName));
			return;
		}
		catch (ResourceNotFoundException ex) {
			// created below
		}
		try {
			this.client.createTable(request -> request.tableName(this.tableName)
				.billingMode(BillingMode.PAY_PER_REQUEST)
				.attributeDefinitions(attribute(PK, ScalarAttributeType.S), attribute(SK, ScalarAttributeType.S),
						attribute(SEQ, ScalarAttributeType.N), attribute(INDEX_KEY, ScalarAttributeType.S))
				.keySchema(keyElement(PK, KeyType.HASH), keyElement(SK, KeyType.RANGE))
				.localSecondaryIndexes(LocalSecondaryIndex.builder()
					.indexName(EVENT_ORDER_INDEX)
					.keySchema(keyElement(PK, KeyType.HASH), keyElement(SEQ, KeyType.RANGE))
					.projection(Projection.builder().projectionType(ProjectionType.ALL).build())
					.build())
				.globalSecondaryIndexes(GlobalSecondaryIndex.builder()
					.indexName(METADATA_INDEX)
					.keySchema(keyElement(INDEX_KEY, KeyType.HASH))
					.projection(Projection.builder().projectionType(ProjectionType.KEYS_ONLY).build())
					.build()));
			logger.info("Created DynamoDB table '{}'", this.tableName);
		}
		catch (ResourceInUseException ex) {
			// Created concurrently by another instance
		}
		try (DynamoDbWaiter waiter = this.client.waiter()) {
			waiter.waitUntilTableExists(request -> request.tableName(this.tableName));
		}
	}

	private static AttributeDefinition attribute(String name, ScalarAttributeType type) {
		return AttributeDefinition.builder().attributeName(name).attributeType(type).build();
	}

	private static KeySchemaElement keyElement(String name, KeyType type) {
		return KeySchemaElement.builder().attributeName(name).keyType(type).build();
	}

	// -------------------------------------------------------------------------
	// Helpers
	// -------------------------------------------------------------------------

	private static Map<String, AttributeValue> key(String sessionId, String sortKey) {
		return Map.of(PK, AttributeValue.fromS(sessionId), SK, AttributeValue.fromS(sortKey));
	}

	private static AttributeValue number(long value) {
		return AttributeValue.fromN(Long.toString(value));
	}

	private static @Nullable String stringValue(Map<String, Object> metadata, String name) {
		Object value = metadata.get(name);
		return (value != null) ? String.valueOf(value) : null;
	}

	/**
	 * The index key of an attribute value: a SHA-256 digest of name and value, so that
	 * values of any length fit a key and are told apart exactly.
	 */
	static String indexKey(String name, String value) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			digest.update(name.getBytes(StandardCharsets.UTF_8));
			digest.update((byte) 0);
			digest.update(value.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest.digest());
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is not available", ex);
		}
	}

	/** An instant as epoch nanoseconds, the full precision of {@link Instant}. */
	static String toNanos(Instant instant) {
		return BigInteger.valueOf(instant.getEpochSecond())
			.multiply(NANOS_PER_SECOND)
			.add(BigInteger.valueOf(instant.getNano()))
			.toString();
	}

	static Instant fromNanos(String nanos) {
		BigInteger[] parts = new BigInteger(nanos).divideAndRemainder(NANOS_PER_SECOND);
		return Instant.ofEpochSecond(parts[0].longValueExact(), parts[1].longValueExact());
	}

	private static boolean failedCondition(TransactionCanceledException ex, int index) {
		List<CancellationReason> reasons = ex.cancellationReasons();
		return reasons != null && reasons.size() > index && CONDITIONAL_CHECK_FAILED.equals(reasons.get(index).code());
	}

	private static void backOff(int attempt, String operation, String sessionId, TransactionCanceledException ex) {
		if (attempt >= MAX_ATTEMPTS) {
			throw new IllegalStateException("Gave up on " + operation + " of session '" + sessionId + "' after "
					+ MAX_ATTEMPTS + " conflicting attempts", ex);
		}
		logger.debug("Retrying {} of session '{}' after a cancelled transaction: {}", operation, sessionId,
				ex.cancellationReasons());
		pause(attempt);
	}

	private static void pause(int attempt) {
		long bound = Math.min(100L, 5L * attempt);
		try {
			Thread.sleep(ThreadLocalRandom.current().nextLong(1, bound + 1));
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while retrying a DynamoDB write", ex);
		}
	}

	/**
	 * Builds a {@link DynamoDbSessionRepository}.
	 */
	public static final class Builder {

		private @Nullable DynamoDbClient client;

		private String tableName = DEFAULT_TABLE_NAME;

		private Set<String> indexedAttributes = DEFAULT_INDEXED_ATTRIBUTES;

		private boolean createTable;

		private SessionEventCodec codec = new SessionEventCodec();

		private Builder() {
		}

		/**
		 * The DynamoDB client; required.
		 * @param client the client
		 * @return this builder
		 */
		public Builder dynamoDbClient(DynamoDbClient client) {
			Assert.notNull(client, "client must not be null");
			this.client = client;
			return this;
		}

		/**
		 * The table to use; {@value DynamoDbSessionRepository#DEFAULT_TABLE_NAME} by
		 * default.
		 * @param tableName the table name
		 * @return this builder
		 */
		public Builder tableName(String tableName) {
			Assert.hasText(tableName, "tableName must not be null or empty");
			this.tableName = tableName;
			return this;
		}

		/**
		 * The metadata keys indexed so that
		 * {@link DynamoDbSessionRepository#findByMetadata} answers for them; the
		 * {@link DynamoDbSessionRepository#DEFAULT_INDEXED_ATTRIBUTES}, the principal,
		 * are always indexed.
		 * @param indexedAttributes the keys to index
		 * @return this builder
		 */
		public Builder indexedAttributes(Set<String> indexedAttributes) {
			Assert.notNull(indexedAttributes, "indexedAttributes must not be null");
			Set<String> keys = new HashSet<>(indexedAttributes);
			keys.addAll(DEFAULT_INDEXED_ATTRIBUTES);
			this.indexedAttributes = keys;
			return this;
		}

		/**
		 * Whether to create the table, with its indexes, when it does not exist; off by
		 * default, for tables managed by infrastructure code.
		 * @param createTable whether to create the table
		 * @return this builder
		 */
		public Builder createTable(boolean createTable) {
			this.createTable = createTable;
			return this;
		}

		/**
		 * The codec that turns events into stored fields; a default one otherwise.
		 * @param codec the codec
		 * @return this builder
		 */
		public Builder codec(SessionEventCodec codec) {
			Assert.notNull(codec, "codec must not be null");
			this.codec = codec;
			return this;
		}

		/**
		 * Builds the repository, creating the table first if asked to.
		 * @return the repository
		 */
		public DynamoDbSessionRepository build() {
			Assert.state(this.client != null, "dynamoDbClient must be set");
			return new DynamoDbSessionRepository(this);
		}

	}

}
