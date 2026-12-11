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

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.test.session.AbstractSessionRepositoryContractTests;

/**
 * Runs the {@link SessionRepository} contract against DynamoDB Local.
 *
 * @author Durga Dasepalli
 */
@Testcontainers(disabledWithoutDocker = true)
class DynamoDbSessionRepositoryTests extends AbstractSessionRepositoryContractTests {

	@Container
	static final GenericContainer<?> dynamoDb = DynamoDbTestSupport.container();

	private static DynamoDbClient client;

	@BeforeAll
	static void createClient() {
		client = DynamoDbTestSupport.client(dynamoDb);
	}

	@AfterAll
	static void closeClient() {
		client.close();
	}

	@Override
	protected SessionRepository createRepository() {
		return DynamoDbSessionRepository.builder().dynamoDbClient(client).createTable(true).build();
	}

}
