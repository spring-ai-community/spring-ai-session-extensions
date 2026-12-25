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
package org.springaicommunity.session.dynamodb.autoconfigure;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springaicommunity.session.dynamodb.DynamoDbSessionRepository;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionRepository;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs the auto-configured repository against DynamoDB Local: the table is created on
 * startup, and the client connects with the application's credentials provider.
 *
 * @author Durga Dasepalli
 */
@Testcontainers(disabledWithoutDocker = true)
class DynamoDbSessionRepositoryAutoConfigurationContainerTests {

	private static final int PORT = 8000;

	@Container
	static final GenericContainer<?> dynamoDb = new GenericContainer<>("amazon/dynamodb-local:2.5.2")
		.withExposedPorts(PORT)
		.withCommand("-jar", "DynamoDBLocal.jar", "-inMemory", "-sharedDb")
		.waitingFor(Wait.forListeningPort());

	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(SessionServiceAutoConfiguration.class,
				DynamoDbSessionRepositoryAutoConfiguration.class))
		.withUserConfiguration(Credentials.class);

	@Test
	void createsTheTableAndStoresSessions() {
		this.contextRunner
			.withPropertyValues(endpoint(), "spring.ai.session.repository.dynamodb.region=us-east-1",
					"spring.ai.session.repository.dynamodb.table-name=boot_sessions",
					"spring.ai.session.repository.dynamodb.create-table=true")
			.run(context -> {
				assertThat(context.getBean(DynamoDbClient.class).listTables().tableNames()).contains("boot_sessions");
				SessionRepository repository = context.getBean(SessionRepository.class);
				assertThat(repository).isInstanceOf(DynamoDbSessionRepository.class);
				Session session = repository.save(Session.builder().id("boot-session").build());
				repository.appendEvent(
						SessionEvent.builder().sessionId(session.id()).message(new UserMessage("hello")).build());

				List<SessionEvent> events = repository.findEvents(session.id(), EventFilter.all());
				assertThat(events).singleElement()
					.satisfies(event -> assertThat(event.getMessage().getText()).isEqualTo("hello"));
			});
	}

	private static String endpoint() {
		return "spring.ai.session.repository.dynamodb.endpoint=http://" + dynamoDb.getHost() + ":"
				+ dynamoDb.getMappedPort(PORT);
	}

	@Configuration(proxyBeanMethods = false)
	static class Credentials {

		@Bean
		AwsCredentialsProvider awsCredentialsProvider() {
			return StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local"));
		}

	}

}
