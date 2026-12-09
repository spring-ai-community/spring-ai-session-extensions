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

import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.health.autoconfigure.registry.HealthContributorRegistryAutoConfiguration;
import org.springframework.boot.health.contributor.CompositeHealthContributor;
import org.springframework.boot.health.contributor.HealthContributor;
import org.springframework.boot.health.registry.HealthContributorRegistry;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * Tests for {@link KafkaSessionRepositoryHealthContributorAutoConfiguration}. The
 * repositories are mocks: the contributor only reads their state, and a mock is never
 * started.
 *
 * @author Soby Chacko
 */
class KafkaSessionRepositoryHealthContributorAutoConfigurationTests {

	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(KafkaSessionRepositoryHealthContributorAutoConfiguration.class));

	@Test
	void registersAnIndicatorForTheRepository() {
		this.contextRunner.withBean("sessionRepository", KafkaSessionRepository.class, this::repository)
			.run(context -> assertThat(context.getBean("kafkaSessionHealthContributor"))
				.isInstanceOf(KafkaSessionRepositoryHealthIndicator.class));
	}

	@Test
	void showsAsKafkaSessionInTheHealthRegistry() {
		this.contextRunner.withConfiguration(AutoConfigurations.of(HealthContributorRegistryAutoConfiguration.class))
			.withBean("sessionRepository", KafkaSessionRepository.class, this::repository)
			.run(context -> assertThat(context.getBean(HealthContributorRegistry.class).getContributor("kafkaSession"))
				.isInstanceOf(KafkaSessionRepositoryHealthIndicator.class));
	}

	@Test
	void registersOneIndicatorPerRepository() {
		this.contextRunner.withBean("orders", KafkaSessionRepository.class, this::repository)
			.withBean("support", KafkaSessionRepository.class, this::repository)
			.run(context -> {
				CompositeHealthContributor composite = context.getBean("kafkaSessionHealthContributor",
						CompositeHealthContributor.class);
				assertThat(composite.getContributor("orders"))
					.isInstanceOf(KafkaSessionRepositoryHealthIndicator.class);
				assertThat(composite.getContributor("support"))
					.isInstanceOf(KafkaSessionRepositoryHealthIndicator.class);
			});
	}

	@Test
	void backsOffWithoutARepository() {
		this.contextRunner.run(context -> assertThat(context).doesNotHaveBean(HealthContributor.class));
	}

	@Test
	void canBeDisabled() {
		this.contextRunner.withBean("sessionRepository", KafkaSessionRepository.class, this::repository)
			.withPropertyValues("management.health.kafka-session.enabled=false")
			.run(context -> assertThat(context).doesNotHaveBean(HealthContributor.class));
	}

	@Test
	void backsOffWithoutBootHealth() {
		this.contextRunner.withBean("sessionRepository", KafkaSessionRepository.class, this::repository)
			.withClassLoader(new FilteredClassLoader(HealthContributor.class))
			.run(context -> assertThat(context).doesNotHaveBean("kafkaSessionHealthContributor"));
	}

	private KafkaSessionRepository repository() {
		return mock(KafkaSessionRepository.class);
	}

}
