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

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import com.mongodb.MongoException;
import org.bson.Document;
import org.jspecify.annotations.Nullable;

import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.compaction.CompactionBoundary;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.index.IndexOperations;
import org.springframework.data.mongodb.core.mapping.Unwrapped;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.Assert;

import static org.springframework.data.mongodb.core.query.Criteria.where;

/**
 * A {@link SessionRepository} on MongoDB that keeps the sessions in one collection and
 * their events in another, one document per event.
 *
 * <p>
 * A session's log has no size limit, and the active view reads only the events it shows.
 * The writes that touch both collections run in a transaction, so the repository needs a
 * replica set or a sharded cluster.
 *
 * <p>
 * Event ids are scoped per session.
 *
 * @author Mandeep Gill
 * @since 0.13.0
 * @see MongoEmbeddedSessionRepository
 */
public final class MongoSplitSessionRepository extends MongoSessionRepositorySupport {

	/**
	 * The session collection used unless {@link Builder#collection(String)} sets another.
	 */
	public static final String DEFAULT_COLLECTION = "ai_session";

	// Field of the session document: the seq the next appended event gets
	private static final String NEXT = "next";

	// Fields of the event document
	private static final String SESSION_ID = "sessionId";

	private static final String SEQ = "seq";

	private static final String EVENT_ID = "eventId";

	private static final String TYPE = "type";

	private static final RetryTemplate CONFLICT_RETRY = mkConflictRetry();

	private final String eventCollection;

	private final TransactionTemplate transactions;

	private MongoSplitSessionRepository(MongoTemplate mongoTemplate, String collection, Set<String> indexedAttributes) {
		super(mongoTemplate, collection, indexedAttributes);
		this.eventCollection = collection + "_event";
		this.transactions = new TransactionTemplate(
				new MongoTransactionManager(mongoTemplate.getMongoDatabaseFactory()));
	}

	/** Returns a new {@link Builder}. */
	public static Builder builder() {
		return new Builder();
	}

	/**
	 * One event of a session's log.
	 *
	 * @param seq the event's place in the log, from 0
	 * @param event the event, stored flat in the same document
	 */
	record LogEventDoc(String sessionId, long seq, @Unwrapped.Empty EventDoc event) {
	}

	@Override
	void addInsertFields(Update update) {
		update.setOnInsert(NEXT, 0L);
	}

	// --- sessions

	@Override
	public void delete(String sessionId) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		doInTransaction(status -> deleteSession(byId(sessionId), sessionId));
	}

	/**
	 * Deletes each expired session with its events in a transaction of its own. A session
	 * whose expiry was extended meanwhile no longer matches and is kept.
	 */
	@Override
	public int deleteExpiredSessions(Instant before) {
		Assert.notNull(before, "before must not be null");
		long cutoff = toMicros(before);
		Query expired = Query.query(where(EXPIRES_AT).lt(cutoff));
		List<String> ids = this.mongoTemplate.findDistinct(expired, ID, this.collection, String.class);
		int deleted = 0;
		for (String id : ids) {
			Query query = Query.query(where(ID).is(id).and(EXPIRES_AT).lt(cutoff));
			if (doInTransaction(status -> deleteSession(query, id))) {
				deleted++;
			}
		}
		return deleted;
	}

	/** Deletes the session the query matches, and its events only if it did. */
	private boolean deleteSession(Query query, String sessionId) {
		if (this.mongoTemplate.remove(query, this.collection).getDeletedCount() == 0) {
			return false;
		}
		this.mongoTemplate.remove(eventsOf(sessionId), this.eventCollection);
		return true;
	}

	// --- events

	/**
	 * Appends the event unless its id is already in the log, which makes a retried append
	 * a no-op.
	 */
	@Override
	public void appendEvent(SessionEvent event) {
		Assert.notNull(event, "event must not be null");
		String sessionId = event.getSessionId();
		try {
			doInTransaction(status -> {
				Long next = claimSeqs(byId(sessionId), 1);
				if (next == null) {
					throw new IllegalArgumentException("Session not found: " + sessionId);
				}
				insertEvents(sessionId, next, List.of(event));
				return true;
			});
		}
		catch (DuplicateKeyException ex) {
			// The unique (sessionId, eventId) index refused it: the log already holds it
		}
	}

	@Override
	public boolean appendEvents(String sessionId, List<SessionEvent> events, long expectedVersion) {
		checkBatch(sessionId, events);
		try {
			return doInTransaction(status -> {
				Long next = claimSeqs(Query.query(where(ID).is(sessionId).and(VERSION).is(expectedVersion)),
						events.size());
				if (next == null) {
					// Missing or stale: the version guard failed
					if (!exists(sessionId)) {
						throw new IllegalArgumentException("Session not found: " + sessionId);
					}
					return false;
				}
				insertEvents(sessionId, next, events);
				return true;
			});
		}
		catch (DuplicateKeyException ex) {
			throw new IllegalArgumentException("An event id of the batch is already in the log of " + sessionId, ex);
		}
	}

	/**
	 * Bumps the version of the session the query matches and reserves {@code count} seqs.
	 * Returns the first of them, or {@code null} when nothing matched.
	 */
	private @Nullable Long claimSeqs(Query query, int count) {
		// The update makes concurrent transactions on one session conflict, so one wins
		query.fields().include(NEXT);
		Update update = new Update().inc(VERSION, 1).inc(NEXT, count);
		Document before = this.mongoTemplate.findAndModify(query, update, Document.class, this.collection);
		return (before != null) ? before.get(NEXT, Number.class).longValue() : null;
	}

	private void insertEvents(String sessionId, long firstSeq, List<SessionEvent> events) {
		List<LogEventDoc> docs = IntStream.range(0, events.size())
			.mapToObj(i -> new LogEventDoc(sessionId, firstSeq + i, mkEventDoc(events.get(i))))
			.toList();
		this.mongoTemplate.insert(docs, this.eventCollection);
	}

	/**
	 * Reads the events the filter needs and hands them to {@link EventFilter#apply}. The
	 * active view reads only its own events, from one snapshot; any other filter reads
	 * the events of its types, or the whole log.
	 */
	@Override
	public List<SessionEvent> findEvents(String sessionId, EventFilter filter) {
		Assert.hasText(sessionId, "sessionId must not be null or empty");
		Assert.notNull(filter, "filter must not be null");
		Query query = eventsOf(sessionId);
		if (filter.eventTypes() != null) {
			// The window applies after the types, so the query may narrow by them
			query.addCriteria(where(TYPE).in(filter.eventTypes().stream().map(EventType::name).toList()));
		}
		List<LogEventDoc> docs = filter.activeView() ? doInTransaction(status -> findActive(sessionId))
				: findLog(query);
		return filter.apply(docs.stream().map(doc -> mkEvent(sessionId, doc.event())).toList());
	}

	/**
	 * The newest compaction boundary, the events after it and the older events it names:
	 * the input {@link CompactionBoundary#project} needs. Run in a transaction, so a
	 * boundary appended between its two reads can't change the view.
	 */
	private List<LogEventDoc> findActive(String sessionId) {
		Query newest = eventsOf(sessionId).addCriteria(where(TYPE).is(EventType.COMPACTION.name()))
			.with(Sort.by(Sort.Direction.DESC, SEQ))
			.limit(1);
		LogEventDoc boundaryDoc = this.mongoTemplate.findOne(newest, LogEventDoc.class, this.eventCollection);
		if (boundaryDoc == null) {
			return findLog(eventsOf(sessionId));
		}
		CompactionBoundary boundary = CompactionBoundary.from(mkEvent(sessionId, boundaryDoc.event()));
		List<String> named = Stream
			.of(boundary.pinnedEventIds(), boundary.summaryEventIds(), boundary.preservedEventIds())
			.flatMap(List::stream)
			.toList();
		Criteria view = new Criteria().orOperator(where(SEQ).gte(boundaryDoc.seq()), where(EVENT_ID).in(named));
		return findLog(eventsOf(sessionId).addCriteria(view));
	}

	/** The events the query matches, in log order. */
	private List<LogEventDoc> findLog(Query query) {
		return this.mongoTemplate.find(query.with(Sort.by(SEQ)), LogEventDoc.class, this.eventCollection);
	}

	private static Query eventsOf(String sessionId) {
		return Query.query(where(SESSION_ID).is(sessionId));
	}

	/**
	 * Creates the indexes of the event collection: a seq and an event id are unique per
	 * session, and a read by type, the newest boundary for one, is a seek.
	 */
	void createEventIndexes() {
		IndexOperations indexes = this.mongoTemplate.indexOps(this.eventCollection);
		indexes.createIndex(new Index().on(SESSION_ID, Sort.Direction.ASC).on(SEQ, Sort.Direction.ASC).unique());
		indexes.createIndex(new Index().on(SESSION_ID, Sort.Direction.ASC).on(EVENT_ID, Sort.Direction.ASC).unique());
		indexes.createIndex(new Index().on(SESSION_ID, Sort.Direction.ASC)
			.on(TYPE, Sort.Direction.ASC)
			.on(SEQ, Sort.Direction.ASC));
	}

	// --- transactions

	/**
	 * Runs the callback in a transaction, retrying it when it conflicts with a concurrent
	 * one. Other exceptions reach the caller as thrown.
	 */
	private <T> T doInTransaction(TransactionCallback<T> callback) {
		return CONFLICT_RETRY.invoke(() -> Objects.requireNonNull(this.transactions.execute(callback)));
	}

	private static RetryTemplate mkConflictRetry() {
		RetryPolicy policy = RetryPolicy.builder()
			.maxRetries(4)
			.delay(Duration.ofMillis(20))
			.jitter(Duration.ofMillis(10))
			.multiplier(2.0)
			.maxDelay(Duration.ofMillis(500))
			.predicate(MongoSplitSessionRepository::isTransientConflict)
			.build();
		return new RetryTemplate(policy);
	}

	/**
	 * Whether any cause carries the driver's transient transaction error label, which
	 * marks a conflict with another transaction.
	 */
	private static boolean isTransientConflict(Throwable ex) {
		// The label, not the type: Spring may translate a conflict as non-transient
		for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
			if (cause instanceof MongoException mongo
					&& mongo.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Builds a {@link MongoSplitSessionRepository} on a
	 * {@link #mongoTemplate(MongoTemplate) template}; everything else has a default.
	 */
	public static final class Builder {

		private @Nullable MongoTemplate mongoTemplate;

		private String collection = DEFAULT_COLLECTION;

		private Set<String> indexedAttributes = DEFAULT_INDEXED_ATTRIBUTES;

		private boolean createIndexes = true;

		private Builder() {
		}

		/** The template whose database holds the sessions; it must be a replica set. */
		public Builder mongoTemplate(MongoTemplate mongoTemplate) {
			Assert.notNull(mongoTemplate, "mongoTemplate must not be null");
			this.mongoTemplate = mongoTemplate;
			return this;
		}

		/**
		 * The collection of the sessions;
		 * {@value MongoSplitSessionRepository#DEFAULT_COLLECTION} by default. The events
		 * go in the same name with {@code _event} added.
		 */
		public Builder collection(String collection) {
			Assert.hasText(collection, "collection must not be empty");
			this.collection = collection;
			return this;
		}

		/**
		 * The metadata keys {@link MongoSplitSessionRepository#findByMetadata} answers
		 * for. The principal name is always included, and a lookup on any other key finds
		 * nothing.
		 */
		public Builder indexedAttributes(Set<String> indexedAttributes) {
			this.indexedAttributes = withDefaultAttributes(indexedAttributes);
			return this;
		}

		/**
		 * Whether {@link #build()} creates the indexes of both collections; {@code true}
		 * by default. Turn it off when the indexes are managed elsewhere.
		 */
		public Builder createIndexes(boolean createIndexes) {
			this.createIndexes = createIndexes;
			return this;
		}

		/** Builds the repository, creating its indexes unless told not to. */
		public MongoSplitSessionRepository build() {
			MongoTemplate template = checkSettings(this.mongoTemplate, this.indexedAttributes);
			MongoSplitSessionRepository repository = new MongoSplitSessionRepository(template, this.collection,
					this.indexedAttributes);
			if (this.createIndexes) {
				repository.createSessionIndexes();
				repository.createEventIndexes();
			}
			return repository;
		}

	}

}
