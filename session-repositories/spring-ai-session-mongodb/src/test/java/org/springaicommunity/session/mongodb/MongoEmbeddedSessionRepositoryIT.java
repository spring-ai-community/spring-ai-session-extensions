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

import java.util.Set;

import org.bson.BsonMaximumSizeExceededException;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionRepository;
import org.springframework.data.mongodb.core.MongoTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Runs the {@link SessionRepository} contract against
 * {@link MongoEmbeddedSessionRepository} on a standalone MongoDB server, plus its layout
 * and its size limit.
 *
 * @author Mandeep Gill
 */
class MongoEmbeddedSessionRepositoryIT extends AbstractMongoSessionRepositoryIT {

	@Override
	MongoTemplate template() {
		return MongoSessionTestSupport.standaloneTemplate();
	}

	@Override
	SessionRepository createRepository(MongoTemplate template, Set<String> indexedAttributes) {
		return MongoEmbeddedSessionRepository.builder()
			.mongoTemplate(template)
			.indexedAttributes(indexedAttributes)
			.build();
	}

	@Test
	void sessionAndItsLogAreOneDocument() {
		Session session = newSession("user-layout");
		append(session.id(), new UserMessage("hi"));

		Document doc = template().findById(session.id(), Document.class, SESSIONS);

		assertThat(doc).isNotNull().containsKeys("createdAt", "metadata", "index").containsEntry("version", 1L);
		assertThat(doc.getList("events", Document.class)).singleElement()
			.satisfies(event -> assertThat(event).containsEntry("type", "MESSAGE")
				.containsEntry("messageType", "USER")
				.containsEntry("text", "hi"));

		this.repository.delete(session.id());
		assertThat(template().findById(session.id(), Document.class, SESSIONS)).isNull();
	}

	@Test
	void appendThatWouldCrossTheDocumentLimitFailsAndKeepsTheLog() {
		Session session = newSession("user-large");
		append(session.id(), new UserMessage("kept"));
		String text = "x".repeat(17 * 1024 * 1024);

		assertThatThrownBy(() -> append(session.id(), new UserMessage(text)))
			.isInstanceOf(BsonMaximumSizeExceededException.class);
		assertThat(texts(session.id(), EventFilter.all())).containsExactly("kept");
	}

	@Test
	void builderNeedsTemplate() {
		assertThatThrownBy(() -> MongoEmbeddedSessionRepository.builder().build())
			.isInstanceOf(IllegalArgumentException.class);
	}

}
