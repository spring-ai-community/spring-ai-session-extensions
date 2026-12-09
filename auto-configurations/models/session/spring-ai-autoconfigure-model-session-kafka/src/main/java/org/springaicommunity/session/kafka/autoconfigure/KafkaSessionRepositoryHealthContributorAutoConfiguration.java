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

import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.health.autoconfigure.contributor.CompositeHealthContributorConfiguration;
import org.springframework.boot.health.autoconfigure.contributor.ConditionalOnEnabledHealthIndicator;
import org.springframework.boot.health.contributor.HealthContributor;
import org.springframework.context.annotation.Bean;

/**
 * Auto-configuration of a {@link KafkaSessionRepositoryHealthIndicator} for every
 * {@link KafkaSessionRepository} bean, whether this module or the application defines it.
 * It shows as {@code kafkaSession} in the health endpoint, and
 * {@code management.health.kafka-session.enabled=false} turns it off.
 *
 * @author Soby Chacko
 * @since 0.13.0
 */
@AutoConfiguration(after = KafkaSessionRepositoryAutoConfiguration.class)
@ConditionalOnClass({ KafkaSessionRepository.class, HealthContributor.class,
		ConditionalOnEnabledHealthIndicator.class })
@ConditionalOnBean(KafkaSessionRepository.class)
@ConditionalOnEnabledHealthIndicator("kafka-session")
public class KafkaSessionRepositoryHealthContributorAutoConfiguration
		extends CompositeHealthContributorConfiguration<KafkaSessionRepositoryHealthIndicator, KafkaSessionRepository> {

	public KafkaSessionRepositoryHealthContributorAutoConfiguration() {
		super(KafkaSessionRepositoryHealthIndicator::new);
	}

	@Bean
	@ConditionalOnMissingBean(name = { "kafkaSessionHealthIndicator", "kafkaSessionHealthContributor" })
	HealthContributor kafkaSessionHealthContributor(ConfigurableListableBeanFactory beanFactory) {
		return createContributor(beanFactory, KafkaSessionRepository.class);
	}

}
