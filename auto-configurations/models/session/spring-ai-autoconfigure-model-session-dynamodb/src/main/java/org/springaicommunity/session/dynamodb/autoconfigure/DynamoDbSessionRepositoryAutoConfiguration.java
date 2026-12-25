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

import org.jspecify.annotations.Nullable;
import org.springaicommunity.session.dynamodb.DynamoDbSessionRepository;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClientBuilder;

import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.SessionRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

/**
 * Auto-configuration of the {@link DynamoDbSessionRepository}. Backs off when the
 * application declares a {@link SessionRepository} of its own, of any type.
 * <p>
 * The repository uses the application's {@link DynamoDbClient} when there is one, for
 * example the client Spring Cloud AWS defines, so it connects with the same region,
 * credentials and endpoint as the application's other DynamoDB calls. Without one, this
 * module creates a client from the {@code region} and {@code endpoint} properties, with
 * the application's {@link AwsCredentialsProvider} if it defines one and the SDK's
 * default credential chain otherwise.
 * <p>
 * Ordered after Spring Cloud AWS's DynamoDB auto-configuration, which defines its client,
 * and before the {@link SessionServiceAutoConfiguration}, which creates the
 * {@code SessionService} only if a repository is defined by then.
 *
 * @author Durga Dasepalli
 * @since 0.13.0
 */
@AutoConfiguration(afterName = "io.awspring.cloud.autoconfigure.dynamodb.DynamoDbAutoConfiguration",
		before = SessionServiceAutoConfiguration.class)
@ConditionalOnClass({ DynamoDbSessionRepository.class, DynamoDbClient.class })
@EnableConfigurationProperties(DynamoDbSessionRepositoryProperties.class)
public class DynamoDbSessionRepositoryAutoConfiguration {

	/**
	 * The repository and, if the application has none, its client. Both back off on a
	 * repository of the application's own, so no client is created that nothing uses.
	 */
	@Configuration(proxyBeanMethods = false)
	@ConditionalOnMissingBean(SessionRepository.class)
	static class RepositoryConfiguration {

		@Bean(destroyMethod = "close")
		@ConditionalOnMissingBean
		DynamoDbClient sessionDynamoDbClient(DynamoDbSessionRepositoryProperties properties,
				ObjectProvider<AwsCredentialsProvider> credentialsProvider) {
			return clientBuilder(properties, credentialsProvider.getIfUnique()).build();
		}

		@Bean
		DynamoDbSessionRepository dynamoDbSessionRepository(DynamoDbSessionRepositoryProperties properties,
				DynamoDbClient dynamoDbClient) {
			return DynamoDbSessionRepository.builder()
				.dynamoDbClient(dynamoDbClient)
				.tableName(properties.getTableName())
				.indexedAttributes(properties.getIndexedAttributes())
				.createTable(properties.isCreateTable())
				.build();
		}

	}

	/**
	 * The builder of the client this module creates, from the store's properties.
	 */
	static DynamoDbClientBuilder clientBuilder(DynamoDbSessionRepositoryProperties properties,
			@Nullable AwsCredentialsProvider credentialsProvider) {
		DynamoDbClientBuilder builder = DynamoDbClient.builder();
		if (StringUtils.hasText(properties.getRegion())) {
			builder.region(Region.of(properties.getRegion()));
		}
		URI endpoint = properties.getEndpoint();
		if (endpoint != null) {
			builder.endpointOverride(endpoint);
		}
		if (credentialsProvider != null) {
			builder.credentialsProvider(credentialsProvider);
		}
		return builder;
	}

}
