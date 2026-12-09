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

import org.junit.jupiter.api.Test;
import org.springaicommunity.session.kafka.KafkaSessionRepository;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

/**
 * Tests for {@link KafkaSessionRepositoryHealthIndicator}.
 *
 * @author Soby Chacko
 */
class KafkaSessionRepositoryHealthIndicatorTests {

	private final KafkaSessionRepository repository = mock(KafkaSessionRepository.class);

	private final KafkaSessionRepositoryHealthIndicator indicator = new KafkaSessionRepositoryHealthIndicator(
			this.repository);

	@Test
	void upWhileTheStoreRunsNormally() {
		given(this.repository.isRunning()).willReturn(true);
		given(this.repository.isHealthy()).willReturn(true);

		assertThat(this.indicator.health().getStatus()).isEqualTo(Status.UP);
	}

	@Test
	void downWhenTheStoreIsNotRunning() {
		Health health = this.indicator.health();

		assertThat(health.getStatus()).isEqualTo(Status.DOWN);
		assertThat(health.getDetails()).containsEntry("reason", "The session store is not running");
	}

	@Test
	void downWhenTheStreamsEngineStoppedAfterAFailure() {
		given(this.repository.isRunning()).willReturn(true);

		Health health = this.indicator.health();

		assertThat(health.getStatus()).isEqualTo(Status.DOWN);
		assertThat(health.getDetails()).hasEntrySatisfying("reason",
				reason -> assertThat(reason.toString()).contains("restart this instance"));
	}

}
