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

import java.math.BigDecimal;
import java.util.Set;
import java.util.UUID;

import com.mongodb.ReadPreference;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.test.session.AbstractSessionRepositoryContractTests;
import org.springframework.data.mongodb.core.MongoTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The {@link SessionRepository} contract plus what both MongoDB models share: the string
 * copy of the indexed attributes, event ids scoped per session, and the settings a
 * builder refuses.
 *
 * @author Mandeep Gill
 */
abstract class AbstractMongoSessionRepositoryIT extends AbstractSessionRepositoryContractTests {

	static final String SESSIONS = "ai_session";

	/** The template on the server the model runs on. */
	abstract MongoTemplate template();

	/** A repository of the model under test, built on the template. */
	abstract SessionRepository createRepository(MongoTemplate template, Set<String> indexedAttributes);

	@Override
	protected SessionRepository createRepository() {
		return createRepository(template(), Set.of());
	}

	@Test
	void indexHoldsTheTextOfEachIndexedAttribute() {
		SessionRepository repository = createRepository(template(), Set.of("tier"));
		String user = "user-" + UUID.randomUUID();
		Session session = repository.save(Session.builder()
			.id(UUID.randomUUID().toString())
			.metadata("tier", 2)
			.metadata(SessionAttributes.PRINCIPAL_NAME, user)
			.build());

		Document doc = template().findById(session.id(), Document.class, SESSIONS);

		assertThat(doc).isNotNull();
		assertThat(doc.get("index", Document.class)).containsEntry("tier", "2")
			.containsEntry(SessionAttributes.PRINCIPAL_NAME, user);
	}

	@Test
	void numericAttributeIsFoundByTheValueItReadsBackAs() {
		SessionRepository repository = createRepository(template(), Set.of("tier"));
		Session session = repository
			.save(Session.builder().id(UUID.randomUUID().toString()).metadata("tier", new BigDecimal("1.00")).build());

		String stored = String.valueOf(session.metadata().get("tier"));

		assertThat(repository.findByMetadata("tier", stored)).extracting(Session::id).contains(session.id());
	}

	@Test
	void lookupOnAttributeThatIsNotIndexedFindsNothing() {
		this.repository.save(Session.builder().id(UUID.randomUUID().toString()).metadata("agent", "support").build());

		assertThat(this.repository.findByMetadata("agent", "support")).isEmpty();
	}

	@Test
	void extraIndexedAttributeIsFoundAndThePrincipalStillIs() {
		SessionRepository repository = createRepository(template(), Set.of("agent"));
		String agent = "agent-" + UUID.randomUUID();
		String user = "user-" + UUID.randomUUID();
		Session session = Session.builder()
			.id(UUID.randomUUID().toString())
			.metadata("agent", agent)
			.metadata(SessionAttributes.PRINCIPAL_NAME, user)
			.build();
		repository.save(session);

		assertThat(repository.findByMetadata("agent", agent)).extracting(Session::id).containsExactly(session.id());
		assertThat(repository.findByMetadata(SessionAttributes.PRINCIPAL_NAME, user)).extracting(Session::id)
			.containsExactly(session.id());
	}

	@Test
	void sameEventIdInTwoSessionsIsStoredInBoth() {
		Session first = newSession("user-ids-a");
		Session second = newSession("user-ids-b");
		String eventId = UUID.randomUUID().toString();

		this.repository.appendEvent(
				SessionEvent.builder().id(eventId).sessionId(first.id()).message(new UserMessage("a")).build());
		this.repository.appendEvent(
				SessionEvent.builder().id(eventId).sessionId(second.id()).message(new UserMessage("b")).build());

		assertThat(this.repository.findEvents(second.id(), EventFilter.all())).extracting(SessionEvent::getId)
			.containsExactly(eventId);
	}

	@Test
	void builderRejectsTemplateThatReadsFromSecondaries() {
		try (MongoClient client = MongoClients.create("mongodb://localhost/?readPreference=secondaryPreferred")) {
			MongoTemplate secondaryReads = new MongoTemplate(client, "sessions");

			assertThatThrownBy(() -> createRepository(secondaryReads, Set.of()))
				.isInstanceOf(IllegalArgumentException.class);
		}
	}

	@Test
	void builderRejectsTemplateWithItsOwnSecondaryReadPreference() {
		try (MongoClient client = MongoClients.create("mongodb://localhost/")) {
			MongoTemplate secondaryReads = new MongoTemplate(client, "sessions");
			secondaryReads.setReadPreference(ReadPreference.secondaryPreferred());

			assertThatThrownBy(() -> createRepository(secondaryReads, Set.of()))
				.isInstanceOf(IllegalArgumentException.class);
		}
	}

	@Test
	void builderRejectsTemplateThatDoesNotAcknowledgeWrites() {
		try (MongoClient client = MongoClients.create("mongodb://localhost/?w=0")) {
			MongoTemplate unacknowledged = new MongoTemplate(client, "sessions");

			assertThatThrownBy(() -> createRepository(unacknowledged, Set.of()))
				.isInstanceOf(IllegalArgumentException.class);
		}
	}

	@Test
	void builderRejectsIndexedAttributeThatIsNotAPlainFieldName() {
		assertThatThrownBy(() -> createRepository(template(), Set.of("a.b")))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> createRepository(template(), Set.of("$a")))
			.isInstanceOf(IllegalArgumentException.class);
	}

}
