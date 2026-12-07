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

import com.mongodb.client.MongoClients;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * The MongoDB containers and templates shared by the tests of this module. The embedded
 * model runs on a standalone server, to show it needs no replica set; the split model on
 * a single-node replica set, for its transactions.
 *
 * @author Mandeep Gill
 */
final class MongoSessionTestSupport {

	static final DockerImageName IMAGE = DockerImageName.parse("mongo:8.0");

	static final GenericContainer<?> STANDALONE = new GenericContainer<>(IMAGE).withExposedPorts(27017);

	static final MongoDBContainer REPLICA_SET = new MongoDBContainer(IMAGE).withReplicaSet();

	private static MongoTemplate standalone;

	private static MongoTemplate replicaSet;

	private MongoSessionTestSupport() {
	}

	/** A template on a standalone server, which has no transactions. */
	static synchronized MongoTemplate standaloneTemplate() {
		if (standalone == null) {
			STANDALONE.start();
			String uri = "mongodb://" + STANDALONE.getHost() + ":" + STANDALONE.getMappedPort(27017);
			standalone = new MongoTemplate(MongoClients.create(uri), "sessions");
		}
		return standalone;
	}

	/** A template on a single-node replica set, which has transactions. */
	static synchronized MongoTemplate replicaSetTemplate() {
		if (replicaSet == null) {
			REPLICA_SET.start();
			replicaSet = new MongoTemplate(MongoClients.create(REPLICA_SET.getReplicaSetUrl()), "sessions");
		}
		return replicaSet;
	}

}
