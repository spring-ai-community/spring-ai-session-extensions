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
import java.util.LinkedHashSet;
import java.util.Set;

import org.springaicommunity.session.redis.RedisSessionRepository;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The properties of the Redis session repository, under
 * {@code spring.ai.session.repository.redis}.
 *
 * @author David J. M. Karlsen
 * @since 0.12.0
 */
@ConfigurationProperties(RedisSessionRepositoryProperties.CONFIG_PREFIX)
public class RedisSessionRepositoryProperties {

	public static final String CONFIG_PREFIX = "spring.ai.session.repository.redis";

	/** The prefix of every key the repository writes. */
	private String keyPrefix = RedisSessionRepository.DEFAULT_KEY_PREFIX;

	/**
	 * The metadata keys indexed besides the principal name, so that
	 * {@code findByMetadata} answers for them.
	 */
	private Set<String> indexedAttributes = new LinkedHashSet<>();

	/**
	 * How long after its expiry Redis removes a session the sweep hasn't deleted; 0 for
	 * no native TTL.
	 */
	private Duration nativeTtlGrace = RedisSessionRepository.DEFAULT_NATIVE_TTL_GRACE;

	private final Cleanup cleanup = new Cleanup();

	public String getKeyPrefix() {
		return this.keyPrefix;
	}

	public void setKeyPrefix(String keyPrefix) {
		this.keyPrefix = keyPrefix;
	}

	public Set<String> getIndexedAttributes() {
		return this.indexedAttributes;
	}

	public void setIndexedAttributes(Set<String> indexedAttributes) {
		this.indexedAttributes = indexedAttributes;
	}

	public Duration getNativeTtlGrace() {
		return this.nativeTtlGrace;
	}

	public void setNativeTtlGrace(Duration nativeTtlGrace) {
		this.nativeTtlGrace = nativeTtlGrace;
	}

	public Cleanup getCleanup() {
		return this.cleanup;
	}

	/** The scheduled sweep of expired sessions. */
	public static class Cleanup {

		/** Whether to delete expired sessions on a schedule. */
		private boolean enabled = true;

		/** The time between two sweeps. */
		private Duration interval = Duration.ofHours(1);

		public boolean isEnabled() {
			return this.enabled;
		}

		public void setEnabled(boolean enabled) {
			this.enabled = enabled;
		}

		public Duration getInterval() {
			return this.interval;
		}

		public void setInterval(Duration interval) {
			this.interval = interval;
		}

	}

}
