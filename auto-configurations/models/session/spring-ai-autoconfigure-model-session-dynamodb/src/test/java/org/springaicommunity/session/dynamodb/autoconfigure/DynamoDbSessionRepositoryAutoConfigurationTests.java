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

import java.net.URI;

import org.junit.jupiter.api.Test;
import org.springaicommunity.session.dynamodb.DynamoDbSessionRepository;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.SessionAttributes;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link DynamoDbSessionRepositoryAutoConfiguration}. Nothing here connects to
 * DynamoDB: the table is not created, so building the repository sends no request.
 *
 * @author Durga Dasepalli
 */
class DynamoDbSessionRepositoryAutoConfigurationTests {

	// Listed in reverse order: the runner sorts them as Boot does, so the repository
	// must come before the session service
	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(SessionServiceAutoConfiguration.class,
				DynamoDbSessionRepositoryAutoConfiguration.class))
		.withPropertyValues("spring.ai.session.repository.dynamodb.region=us-east-1");

	@Test
	void createsTheRepositoryAndTheSessionService() {
		this.contextRunner.run(context -> {
			assertThat(context).hasSingleBean(DynamoDbSessionRepository.class)
				.hasSingleBean(DynamoDbClient.class)
				.hasSingleBean(SessionService.class);
			DynamoDbSessionRepository repository = context.getBean(DynamoDbSessionRepository.class);
			assertThat(repository.getTableName()).isEqualTo(DynamoDbSessionRepository.DEFAULT_TABLE_NAME);
			assertThat(repository.getIndexedAttributes())
				.containsExactlyElementsOf(DynamoDbSessionRepository.DEFAULT_INDEXED_ATTRIBUTES);
		});
	}

	@Test
	void usesTheApplicationsClient() {
		this.contextRunner.withUserConfiguration(OwnClient.class).run(context -> {
			assertThat(context).hasSingleBean(DynamoDbClient.class)
				.hasSingleBean(DynamoDbSessionRepository.class)
				.doesNotHaveBean("sessionDynamoDbClient");
			assertThat(context.getBean(DynamoDbClient.class)).isSameAs(context.getBean("ownClient"));
		});
	}

	@Test
	void createsTheClientFromTheProperties() {
		this.contextRunner
			.withPropertyValues("spring.ai.session.repository.dynamodb.region=eu-west-1",
					"spring.ai.session.repository.dynamodb.endpoint=http://localhost:8000")
			.run(context -> {
				DynamoDbClient client = context.getBean(DynamoDbClient.class);
				assertThat(client.serviceClientConfiguration().region()).isEqualTo(Region.EU_WEST_1);
				assertThat(client.serviceClientConfiguration().endpointOverride())
					.contains(URI.create("http://localhost:8000"));
			});
	}

	@Test
	void passesThePropertiesToTheRepository() {
		this.contextRunner
			.withPropertyValues("spring.ai.session.repository.dynamodb.table-name=my-app-sessions",
					"spring.ai.session.repository.dynamodb.indexed-attributes=" + SessionAttributes.AGENT_NAME)
			.run(context -> {
				DynamoDbSessionRepository repository = context.getBean(DynamoDbSessionRepository.class);
				assertThat(repository.getTableName()).isEqualTo("my-app-sessions");
				assertThat(repository.getIndexedAttributes())
					.containsExactlyInAnyOrder(SessionAttributes.PRINCIPAL_NAME, SessionAttributes.AGENT_NAME);
			});
	}

	@Test
	void backsOffWhenTheApplicationDefinesARepository() {
		this.contextRunner.withUserConfiguration(OwnRepository.class).run(context -> {
			assertThat(context).hasSingleBean(SessionRepository.class)
				.doesNotHaveBean(DynamoDbSessionRepository.class)
				.doesNotHaveBean(DynamoDbClient.class);
			assertThat(context.getBean(SessionRepository.class)).isInstanceOf(InMemorySessionRepository.class);
		});
	}

	@Test
	void backsOffWithoutTheDynamoDbStore() {
		this.contextRunner.withClassLoader(new FilteredClassLoader(DynamoDbSessionRepository.class))
			.run(context -> assertThat(context).doesNotHaveBean(SessionRepository.class)
				.doesNotHaveBean(DynamoDbClient.class)
				.doesNotHaveBean(DynamoDbSessionRepositoryProperties.class));
	}

	@Test
	void bindsTheProperties() {
		this.contextRunner.withUserConfiguration(OwnRepository.class)
			.withPropertyValues("spring.ai.session.repository.dynamodb.table-name=my-app-sessions",
					"spring.ai.session.repository.dynamodb.create-table=true",
					"spring.ai.session.repository.dynamodb.indexed-attributes=agentName,agentModel",
					"spring.ai.session.repository.dynamodb.region=ap-south-1",
					"spring.ai.session.repository.dynamodb.endpoint=http://dynamodb.local:8000")
			.run(context -> {
				DynamoDbSessionRepositoryProperties properties = context
					.getBean(DynamoDbSessionRepositoryProperties.class);
				assertThat(properties.getTableName()).isEqualTo("my-app-sessions");
				assertThat(properties.isCreateTable()).isTrue();
				assertThat(properties.getIndexedAttributes()).containsExactlyInAnyOrder("agentName", "agentModel");
				assertThat(properties.getRegion()).isEqualTo("ap-south-1");
				assertThat(properties.getEndpoint()).isEqualTo(URI.create("http://dynamodb.local:8000"));
			});
	}

	@Test
	void defaultsMatchTheRepository() {
		new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(DynamoDbSessionRepositoryAutoConfiguration.class))
			.withUserConfiguration(OwnRepository.class)
			.run(context -> {
				DynamoDbSessionRepositoryProperties properties = context
					.getBean(DynamoDbSessionRepositoryProperties.class);
				assertThat(properties.getTableName()).isEqualTo(DynamoDbSessionRepository.DEFAULT_TABLE_NAME);
				assertThat(properties.isCreateTable()).isFalse();
				assertThat(properties.getIndexedAttributes()).isEmpty();
				assertThat(properties.getRegion()).isNull();
				assertThat(properties.getEndpoint()).isNull();
			});
	}

	@Configuration(proxyBeanMethods = false)
	static class OwnRepository {

		@Bean
		SessionRepository sessionRepository() {
			return InMemorySessionRepository.builder().build();
		}

	}

	@Configuration(proxyBeanMethods = false)
	static class OwnClient {

		@Bean(destroyMethod = "close")
		DynamoDbClient ownClient() {
			return DynamoDbClient.builder()
				.region(Region.US_WEST_2)
				.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("key", "secret")))
				.build();
		}

	}

}
