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
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.ai.session.SessionRepository;
import org.springframework.context.SmartLifecycle;
import org.springframework.util.Assert;

/**
 * Calls {@link SessionRepository#deleteExpiredSessions(Instant)} at a fixed interval, on
 * a thread of its own, while the application context runs. A failed sweep is logged and
 * the next one runs as planned.
 *
 * @author David J. M. Karlsen
 * @since 0.12.0
 */
public class RedisSessionRepositoryCleanup implements SmartLifecycle {

	private static final Logger logger = LoggerFactory.getLogger(RedisSessionRepositoryCleanup.class);

	private final SessionRepository repository;

	private final Duration interval;

	private @Nullable ScheduledExecutorService executor;

	public RedisSessionRepositoryCleanup(SessionRepository repository, Duration interval) {
		Assert.notNull(repository, "repository must not be null");
		Assert.notNull(interval, "interval must not be null");
		Assert.isTrue(!interval.isZero() && !interval.isNegative(), "interval must be positive");
		this.repository = repository;
		this.interval = interval;
	}

	/** Deletes the sessions that expired before now. */
	public void cleanup() {
		try {
			int deleted = this.repository.deleteExpiredSessions(Instant.now());
			logger.debug("Deleted {} expired sessions", deleted);
		}
		catch (RuntimeException ex) {
			logger.warn("Deleting expired sessions failed", ex);
		}
	}

	@Override
	public synchronized void start() {
		if (this.executor == null) {
			this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
				Thread thread = new Thread(runnable, "redis-session-cleanup");
				thread.setDaemon(true);
				return thread;
			});
			long millis = this.interval.toMillis();
			this.executor.scheduleWithFixedDelay(this::cleanup, millis, millis, TimeUnit.MILLISECONDS);
		}
	}

	@Override
	public synchronized void stop() {
		if (this.executor != null) {
			this.executor.shutdownNow();
			this.executor = null;
		}
	}

	@Override
	public synchronized boolean isRunning() {
		return this.executor != null;
	}

}
