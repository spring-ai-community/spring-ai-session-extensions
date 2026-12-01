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

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.testcontainers.mongodb.MongoDBContainer;

import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * One MongoDB container for all test classes of the module. It starts on first use and is
 * removed by Testcontainers when the JVM ends.
 */
final class MongoTestSupport {

	private static final MongoDBContainer MONGO = new MongoDBContainer("mongo:9.0.2");

	private static MongoClient client;

	private MongoTestSupport() {
	}

	static synchronized MongoTemplate template(String database) {
		if (client == null) {
			MONGO.start();
			client = MongoClients.create(MONGO.getReplicaSetUrl());
		}
		return new MongoTemplate(client, database);
	}

}
