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

package org.springaicommunity.session.redis.autoconfigure;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import org.springframework.ai.session.SessionRepository;

import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Tests for {@link RedisSessionRepositoryCleanup}.
 *
 * @author David J. M. Karlsen
 */
class RedisSessionRepositoryCleanupTests {

	private final SessionRepository repository = mock(SessionRepository.class);

	@Test
	void sweepsAtTheInterval() {
		RedisSessionRepositoryCleanup cleanup = new RedisSessionRepositoryCleanup(this.repository,
				Duration.ofMillis(20));
		cleanup.start();
		try {
			verify(this.repository, timeout(5000).atLeast(2)).deleteExpiredSessions(any(Instant.class));
		}
		finally {
			cleanup.stop();
		}
	}

	@Test
	void aFailedSweepIsLoggedAndTheNextOneRuns() {
		given(this.repository.deleteExpiredSessions(any())).willThrow(new IllegalStateException("down"));
		RedisSessionRepositoryCleanup cleanup = new RedisSessionRepositoryCleanup(this.repository,
				Duration.ofMillis(20));

		assertThatNoException().isThrownBy(cleanup::cleanup);

		cleanup.start();
		try {
			verify(this.repository, timeout(5000).atLeast(3)).deleteExpiredSessions(any(Instant.class));
		}
		finally {
			cleanup.stop();
		}
	}

}
