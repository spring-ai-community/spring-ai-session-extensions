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

import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.common.config.SslConfigs;
import org.jspecify.annotations.Nullable;
import org.springaicommunity.session.kafka.KafkaSessionRepository;

import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.SessionRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.kafka.autoconfigure.KafkaConfigBuilder;
import org.springframework.boot.kafka.autoconfigure.KafkaConnectionDetails;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.boot.kafka.autoconfigure.SslBundleSslEngineFactory;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.context.annotation.Bean;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/**
 * Auto-configuration of the {@link KafkaSessionRepository}. Backs off when the
 * application declares a {@link SessionRepository} of its own, of any type.
 * <p>
 * The repository connects the way the application's other Kafka clients do: it takes the
 * common {@code spring.kafka} settings (the bootstrap servers, the client id, SSL,
 * security and {@code spring.kafka.properties}) and the {@link KafkaConnectionDetails},
 * so a service connection in a test or a container works too. The settings of Boot's
 * producer, consumer, admin and Streams clients are left out, because they are meant for
 * the application's own clients: a transaction id prefix or a consumer group id, for
 * example, has no place in the store.
 * <p>
 * The repository is a {@code SmartLifecycle} bean, so the application context starts it
 * and stops it.
 * <p>
 * Ordered after Boot's Kafka auto-configuration, which defines the connection details,
 * and before the {@link SessionServiceAutoConfiguration}, which creates the
 * {@code SessionService} only if a repository is defined by then.
 *
 * @author Soby Chacko
 * @since 0.13.0
 */
@AutoConfiguration(afterName = "org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration",
		before = SessionServiceAutoConfiguration.class)
@ConditionalOnClass({ KafkaSessionRepository.class, KafkaProperties.class })
@EnableConfigurationProperties({ KafkaSessionRepositoryProperties.class, KafkaProperties.class })
public class KafkaSessionRepositoryAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean(SessionRepository.class)
	KafkaSessionRepository kafkaSessionRepository(KafkaSessionRepositoryProperties properties,
			KafkaProperties kafkaProperties, ObjectProvider<KafkaConnectionDetails> connectionDetails) {
		Map<String, Object> clientProperties = clientProperties(kafkaProperties, connectionDetails.getIfAvailable(),
				properties.getProperties());
		KafkaSessionRepository.Builder builder = KafkaSessionRepository.builder()
			.bootstrapServers(bootstrapServers(clientProperties.remove(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG)))
			.topicPrefix(properties.getTopicPrefix())
			.partitions(properties.getPartitions())
			.replicationFactor(properties.getReplicationFactor())
			.standbyReplicas(properties.getStandbyReplicas())
			.operationTimeout(properties.getOperationTimeout())
			.contentRetention(properties.getContentRetention())
			.maxMessageBytes(properties.getMaxMessageBytes())
			.kafkaProperties(clientProperties);
		if (StringUtils.hasText(properties.getStateDirectory())) {
			builder.stateDirectory(Path.of(properties.getStateDirectory()));
		}
		return builder.build();
	}

	/**
	 * The client properties of the store, from the lowest precedence to the highest: the
	 * common {@code spring.kafka} settings, the connection details, and the store's own
	 * {@code properties}. The repository then sets the ones its guarantees rely on.
	 */
	static Map<String, Object> clientProperties(KafkaProperties kafkaProperties,
			@Nullable KafkaConnectionDetails connectionDetails, Map<String, String> storeProperties) {
		Map<String, Object> clientProperties = new HashMap<>(new CommonConfigBuilder(kafkaProperties).build());
		if (connectionDetails != null) {
			clientProperties.put(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, connectionDetails.getBootstrapServers());
			String securityProtocol = connectionDetails.getSecurityProtocol();
			if (StringUtils.hasLength(securityProtocol)) {
				clientProperties.put(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, securityProtocol);
			}
			SslBundle sslBundle = connectionDetails.getSslBundle();
			if (sslBundle != null) {
				// What Boot sets for its own clients when an SSL bundle is used
				clientProperties.put(SslConfigs.SSL_ENGINE_FACTORY_CLASS_CONFIG, SslBundleSslEngineFactory.class);
				clientProperties.put(SslBundle.class.getName(), sslBundle);
			}
		}
		clientProperties.putAll(storeProperties);
		return clientProperties;
	}

	/**
	 * Boot keeps the servers as a list, and always has some: {@code localhost:9092} by
	 * default. A store property gives them as a string.
	 */
	private static String bootstrapServers(@Nullable Object servers) {
		Assert.state(servers != null, "No Kafka bootstrap servers are configured");
		if (servers instanceof Collection<?> list) {
			return StringUtils.collectionToCommaDelimitedString(list);
		}
		return servers.toString();
	}

	/**
	 * Builds only the settings that Boot shares between all its Kafka clients, before any
	 * client-specific section is added.
	 */
	private static final class CommonConfigBuilder extends KafkaConfigBuilder {

		CommonConfigBuilder(KafkaProperties kafkaProperties) {
			super(kafkaProperties);
		}

		Map<String, Object> build() {
			return initializeKafkaConfig();
		}

	}

}
