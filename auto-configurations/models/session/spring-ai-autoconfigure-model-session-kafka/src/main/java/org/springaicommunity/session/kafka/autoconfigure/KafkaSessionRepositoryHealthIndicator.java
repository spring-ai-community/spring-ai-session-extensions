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

package org.springaicommunity.session.kafka.autoconfigure;

import org.springaicommunity.session.kafka.KafkaSessionRepository;

import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.util.Assert;

/**
 * Reports whether this instance's part of the Kafka session store works.
 * <p>
 * Each instance runs a Kafka Streams engine that serves its share of the sessions. When
 * that engine stops after a processing failure, the other instances take over its
 * sessions, so calls from this instance still get answers. The instance itself is broken
 * though and should be restarted, so the health is down.
 *
 * @author Soby Chacko
 * @since 0.13.0
 */
public class KafkaSessionRepositoryHealthIndicator extends AbstractHealthIndicator {

	private final KafkaSessionRepository repository;

	public KafkaSessionRepositoryHealthIndicator(KafkaSessionRepository repository) {
		super("Kafka session store health check failed");
		Assert.notNull(repository, "repository must not be null");
		this.repository = repository;
	}

	@Override
	protected void doHealthCheck(Health.Builder builder) {
		if (this.repository.isHealthy()) {
			builder.up();
		}
		else if (!this.repository.isRunning()) {
			builder.down().withDetail("reason", "The session store is not running");
		}
		else {
			builder.down()
				.withDetail("reason",
						"The session store's Kafka Streams engine stopped after a failure; restart this instance");
		}
	}

}
