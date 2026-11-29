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

import org.junit.jupiter.api.Test;
import org.springaicommunity.session.redis.RedisSessionRepository;

import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link RedisSessionRepositoryAutoConfiguration}. No Redis is needed: the
 * connection factory connects on first use, and nothing here uses it.
 *
 * @author David J. M. Karlsen
 */
class RedisSessionRepositoryAutoConfigurationTests {

	// Listed in reverse order: the runner sorts them as Boot does, so the repository
	// must come after the connection factory and before the session service
	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(SessionServiceAutoConfiguration.class,
				RedisSessionRepositoryAutoConfiguration.class, DataRedisAutoConfiguration.class));

	@Test
	void createsTheRepositoryAndTheSessionService() {
		this.contextRunner.run(context -> {
			assertThat(context).hasSingleBean(RedisSessionRepository.class);
			assertThat(context).hasSingleBean(SessionService.class);
			assertThat(context).hasSingleBean(RedisSessionRepositoryCleanup.class);
		});
	}

	@Test
	void backsOffWhenTheApplicationDefinesARepository() {
		this.contextRunner.withUserConfiguration(OwnRepository.class).run(context -> {
			assertThat(context).doesNotHaveBean(RedisSessionRepository.class);
			assertThat(context).doesNotHaveBean(RedisSessionRepositoryCleanup.class);
			assertThat(context).hasSingleBean(SessionRepository.class);
			assertThat(context).hasSingleBean(SessionService.class);
		});
	}

	@Test
	void backsOffWithoutAConnectionFactory() {
		new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(RedisSessionRepositoryAutoConfiguration.class))
			.run(context -> assertThat(context).doesNotHaveBean(SessionRepository.class));
	}

	@Test
	void bindsTheProperties() {
		this.contextRunner
			.withPropertyValues("spring.ai.session.repository.redis.key-prefix=app:session:",
					"spring.ai.session.repository.redis.indexed-attributes=agent,tenant",
					"spring.ai.session.repository.redis.native-ttl-grace=7d",
					"spring.ai.session.repository.redis.cleanup.interval=10m")
			.run(context -> {
				assertThat(context).hasSingleBean(RedisSessionRepository.class);
				RedisSessionRepositoryProperties properties = context.getBean(RedisSessionRepositoryProperties.class);
				assertThat(properties.getKeyPrefix()).isEqualTo("app:session:");
				assertThat(properties.getIndexedAttributes()).containsExactly("agent", "tenant");
				assertThat(properties.getNativeTtlGrace()).isEqualTo(Duration.ofDays(7));
				assertThat(properties.getCleanup().getInterval()).isEqualTo(Duration.ofMinutes(10));
			});
	}

	@Test
	void defaultsMatchTheRepository() {
		this.contextRunner.run(context -> {
			RedisSessionRepositoryProperties properties = context.getBean(RedisSessionRepositoryProperties.class);
			assertThat(properties.getKeyPrefix()).isEqualTo(RedisSessionRepository.DEFAULT_KEY_PREFIX);
			assertThat(properties.getIndexedAttributes()).isEmpty();
			assertThat(properties.getNativeTtlGrace()).isEqualTo(RedisSessionRepository.DEFAULT_NATIVE_TTL_GRACE);
			assertThat(properties.getCleanup().isEnabled()).isTrue();
			assertThat(properties.getCleanup().getInterval()).isEqualTo(Duration.ofHours(1));
		});
	}

	@Test
	void cleanupCanBeDisabled() {
		this.contextRunner.withPropertyValues("spring.ai.session.repository.redis.cleanup.enabled=false")
			.run(context -> {
				assertThat(context).hasSingleBean(RedisSessionRepository.class);
				assertThat(context).doesNotHaveBean(RedisSessionRepositoryCleanup.class);
			});
	}

	@Test
	void cleanupRunsWhileTheContextRuns() {
		this.contextRunner
			.run(context -> assertThat(context.getBean(RedisSessionRepositoryCleanup.class).isRunning()).isTrue());
	}

	@Test
	void failsWhenTheGraceIsNotLongerThanTheInterval() {
		this.contextRunner
			.withPropertyValues("spring.ai.session.repository.redis.native-ttl-grace=1h",
					"spring.ai.session.repository.redis.cleanup.interval=1h")
			.run(context -> assertThat(context).hasFailed()
				.getFailure()
				.rootCause()
				.hasMessageContaining("native-ttl-grace"));
	}

	@Test
	void zeroGraceIsAllowedWithAnyInterval() {
		this.contextRunner.withPropertyValues("spring.ai.session.repository.redis.native-ttl-grace=0")
			.run(context -> assertThat(context).hasSingleBean(RedisSessionRepositoryCleanup.class));
	}

	@Configuration(proxyBeanMethods = false)
	static class OwnRepository {

		@Bean
		SessionRepository sessionRepository() {
			return InMemorySessionRepository.builder().build();
		}

	}

}
