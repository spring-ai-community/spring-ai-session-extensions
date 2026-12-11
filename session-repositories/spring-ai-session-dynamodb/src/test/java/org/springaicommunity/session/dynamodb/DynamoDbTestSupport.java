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

import java.net.URI;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * DynamoDB Local in a container, shared by the tests of this module.
 *
 * @author Durga Dasepalli
 */
final class DynamoDbTestSupport {

	static final String IMAGE = "amazon/dynamodb-local:2.5.2";

	private static final int PORT = 8000;

	private DynamoDbTestSupport() {
	}

	static GenericContainer<?> container() {
		return new GenericContainer<>(IMAGE).withExposedPorts(PORT)
			.withCommand("-jar", "DynamoDBLocal.jar", "-inMemory", "-sharedDb")
			.waitingFor(Wait.forListeningPort());
	}

	static DynamoDbClient client(GenericContainer<?> container) {
		return DynamoDbClient.builder()
			.endpointOverride(URI.create("http://" + container.getHost() + ":" + container.getMappedPort(PORT)))
			.region(Region.US_EAST_1)
			.credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("local", "local")))
			.build();
	}

}
