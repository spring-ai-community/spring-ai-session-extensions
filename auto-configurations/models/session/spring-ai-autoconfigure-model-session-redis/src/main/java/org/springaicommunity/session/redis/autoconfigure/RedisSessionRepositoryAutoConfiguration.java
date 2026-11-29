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

import org.springaicommunity.session.redis.RedisSessionRepository;

import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.SessionRepository;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnSingleCandidate;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.util.Assert;

/**
 * Auto-configuration of the {@link RedisSessionRepository} on the single
 * {@link RedisConnectionFactory} bean, and of the scheduled sweep of expired sessions.
 * Backs off when the application declares a {@link SessionRepository} of its own, of any
 * type.
 * <p>
 * Ordered after Boot's Redis auto-configuration, so the connection factory is defined
 * when the bean conditions run, and before the {@link SessionServiceAutoConfiguration},
 * which creates the {@code SessionService} only if a repository is defined by then.
 *
 * @author David J. M. Karlsen
 * @since 0.12.0
 */
@AutoConfiguration(afterName = "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration",
		before = SessionServiceAutoConfiguration.class)
@ConditionalOnClass({ RedisSessionRepository.class, RedisConnectionFactory.class })
@ConditionalOnSingleCandidate(RedisConnectionFactory.class)
@EnableConfigurationProperties(RedisSessionRepositoryProperties.class)
public class RedisSessionRepositoryAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean(SessionRepository.class)
	RedisSessionRepository redisSessionRepository(RedisConnectionFactory connectionFactory,
			RedisSessionRepositoryProperties properties) {
		return RedisSessionRepository.builder()
			.connectionFactory(connectionFactory)
			.keyPrefix(properties.getKeyPrefix())
			.indexedAttributes(properties.getIndexedAttributes())
			.nativeTtlGrace(properties.getNativeTtlGrace())
			.build();
	}

	@Bean
	@ConditionalOnBean(RedisSessionRepository.class)
	@ConditionalOnMissingBean
	@ConditionalOnBooleanProperty(name = RedisSessionRepositoryProperties.CONFIG_PREFIX + ".cleanup.enabled",
			matchIfMissing = true)
	RedisSessionRepositoryCleanup redisSessionRepositoryCleanup(RedisSessionRepository repository,
			RedisSessionRepositoryProperties properties) {
		Duration interval = properties.getCleanup().getInterval();
		Duration grace = properties.getNativeTtlGrace();
		// A grace shorter than the interval would let Redis, not the sweep, delete
		// expired sessions, without their index and expiry entries
		Assert.state(grace.isZero() || grace.compareTo(interval) > 0,
				() -> RedisSessionRepositoryProperties.CONFIG_PREFIX + ".native-ttl-grace (" + grace
						+ ") must be longer than " + RedisSessionRepositoryProperties.CONFIG_PREFIX
						+ ".cleanup.interval (" + interval + ")");
		return new RedisSessionRepositoryCleanup(repository, interval);
	}

}
