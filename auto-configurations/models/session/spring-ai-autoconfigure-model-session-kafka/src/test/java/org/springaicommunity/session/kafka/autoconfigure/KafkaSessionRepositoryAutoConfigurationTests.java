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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.common.config.SslConfigs;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springaicommunity.session.kafka.KafkaSessionRepository;

import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.model.session.autoconfigure.SessionServiceAutoConfiguration;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionRepository;
import org.springframework.ai.session.SessionService;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.boot.kafka.autoconfigure.KafkaConnectionDetails;
import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
import org.springframework.boot.kafka.autoconfigure.SslBundleSslEngineFactory;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslStoreBundle;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.listener.AbstractMessageListenerContainer;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link KafkaSessionRepositoryAutoConfiguration}. The tests that start a
 * repository run on an embedded single-node broker; the others define a repository of
 * their own, so nothing connects to Kafka.
 *
 * @author Soby Chacko
 */
@EmbeddedKafka(brokerProperties = { "auto.create.topics.enable=false", "transaction.state.log.replication.factor=1",
		"transaction.state.log.min.isr=1" })
class KafkaSessionRepositoryAutoConfigurationTests {

	@TempDir
	static Path stateDirectory;

	// Listed in reverse order: the runner sorts them as Boot does, so the repository
	// must come after Boot's Kafka auto-configuration and before the session service
	private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(SessionServiceAutoConfiguration.class,
				KafkaSessionRepositoryAutoConfiguration.class, KafkaAutoConfiguration.class));

	@Test
	void createsAStartedRepositoryAndTheSessionService(EmbeddedKafkaBroker broker) {
		this.contextRunner.withPropertyValues(bootstrapServers(broker))
			.withPropertyValues(storeProperties("service"))
			.run(context -> {
				assertThat(context).hasSingleBean(KafkaSessionRepository.class);
				assertThat(context.getBean(KafkaSessionRepository.class).isRunning()).isTrue();

				SessionService sessionService = context.getBean(SessionService.class);
				Session session = sessionService.create(CreateSessionRequest.builder().build());
				sessionService.appendMessage(session.id(), new UserMessage("Hello"));
				assertThat(sessionService.getEvents(session.id())).hasSize(1);
			});
	}

	@Test
	void stopsTheRepositoryWithTheContext(EmbeddedKafkaBroker broker) {
		AtomicReference<KafkaSessionRepository> repository = new AtomicReference<>();
		this.contextRunner.withPropertyValues(bootstrapServers(broker))
			.withPropertyValues(storeProperties("lifecycle"))
			.run(context -> repository.set(context.getBean(KafkaSessionRepository.class)));
		assertThat(repository.get().isRunning()).isFalse();
	}

	@Test
	void storeRunsWhileAKafkaListenerThatCallsItRuns(EmbeddedKafkaBroker broker) {
		List<Boolean> storeRunning = new CopyOnWriteArrayList<>();
		this.contextRunner.withPropertyValues(bootstrapServers(broker))
			.withPropertyValues(storeProperties("phase"))
			.withBean(StoreCaller.class,
					() -> new StoreCaller(AbstractMessageListenerContainer.DEFAULT_PHASE, storeRunning))
			.run(context -> assertThat(storeRunning).containsExactly(true));
		// The second entry is recorded when the context stops the caller
		assertThat(storeRunning).containsExactly(true, true);
	}

	@Test
	void connectionDetailsWinOverTheProperties(EmbeddedKafkaBroker broker) {
		// No broker listens on the configured servers; only the details point to one
		this.contextRunner.withPropertyValues("spring.kafka.bootstrap-servers=localhost:1")
			.withPropertyValues(storeProperties("details"))
			.withBean(KafkaConnectionDetails.class, () -> () -> List.of(broker.getBrokersAsString().split(",")))
			.run(context -> assertThat(context.getBean(KafkaSessionRepository.class).isRunning()).isTrue());
	}

	@Test
	void backsOffWhenTheApplicationDefinesARepository() {
		this.contextRunner.withUserConfiguration(OwnRepository.class).run(context -> {
			assertThat(context).doesNotHaveBean(KafkaSessionRepository.class);
			assertThat(context).hasSingleBean(SessionRepository.class);
			assertThat(context).hasSingleBean(SessionService.class);
		});
	}

	@Test
	void backsOffWithoutTheKafkaStore() {
		this.contextRunner.withClassLoader(new FilteredClassLoader(KafkaSessionRepository.class))
			.run(context -> assertThat(context).doesNotHaveBean(SessionRepository.class));
	}

	@Test
	void bindsTheProperties() {
		this.contextRunner.withUserConfiguration(OwnRepository.class)
			.withPropertyValues("spring.ai.session.repository.kafka.topic-prefix=my-app.ai-session",
					"spring.ai.session.repository.kafka.partitions=24",
					"spring.ai.session.repository.kafka.replication-factor=2",
					"spring.ai.session.repository.kafka.standby-replicas=0",
					"spring.ai.session.repository.kafka.state-directory=/var/lib/sessions",
					"spring.ai.session.repository.kafka.operation-timeout=10s",
					"spring.ai.session.repository.kafka.content-retention=7d",
					"spring.ai.session.repository.kafka.max-message-bytes=1048576",
					"spring.ai.session.repository.kafka.properties[num.stream.threads]=2")
			.run(context -> {
				KafkaSessionRepositoryProperties properties = context.getBean(KafkaSessionRepositoryProperties.class);
				assertThat(properties.getTopicPrefix()).isEqualTo("my-app.ai-session");
				assertThat(properties.getPartitions()).isEqualTo(24);
				assertThat(properties.getReplicationFactor()).isEqualTo((short) 2);
				assertThat(properties.getStandbyReplicas()).isZero();
				assertThat(properties.getStateDirectory()).isEqualTo("/var/lib/sessions");
				assertThat(properties.getOperationTimeout()).isEqualTo(Duration.ofSeconds(10));
				assertThat(properties.getContentRetention()).isEqualTo(Duration.ofDays(7));
				assertThat(properties.getMaxMessageBytes()).isEqualTo(1048576);
				assertThat(properties.getProperties()).containsExactly(Map.entry("num.stream.threads", "2"));
			});
	}

	@Test
	void defaultsMatchTheRepository() {
		this.contextRunner.withUserConfiguration(OwnRepository.class).run(context -> {
			KafkaSessionRepositoryProperties properties = context.getBean(KafkaSessionRepositoryProperties.class);
			assertThat(properties.getTopicPrefix()).isEqualTo(KafkaSessionRepository.DEFAULT_TOPIC_PREFIX);
			assertThat(properties.getPartitions()).isEqualTo(KafkaSessionRepository.DEFAULT_PARTITIONS);
			assertThat(properties.getReplicationFactor()).isEqualTo(KafkaSessionRepository.DEFAULT_REPLICATION_FACTOR);
			assertThat(properties.getStandbyReplicas()).isEqualTo(KafkaSessionRepository.DEFAULT_STANDBY_REPLICAS);
			assertThat(properties.getStateDirectory()).isNull();
			assertThat(properties.getOperationTimeout()).isEqualTo(KafkaSessionRepository.DEFAULT_OPERATION_TIMEOUT);
			assertThat(properties.getContentRetention()).isEqualTo(KafkaSessionRepository.DEFAULT_CONTENT_RETENTION);
			assertThat(properties.getMaxMessageBytes()).isEqualTo(KafkaSessionRepository.DEFAULT_MAX_MESSAGE_BYTES);
			assertThat(properties.getProperties()).isEmpty();
		});
	}

	@Test
	void clientPropertiesTakeTheCommonKafkaSettingsOnly() {
		KafkaProperties kafkaProperties = new KafkaProperties();
		kafkaProperties.setBootstrapServers(List.of("broker-1:9092", "broker-2:9092"));
		kafkaProperties.setClientId("my-app");
		kafkaProperties.getSecurity().setProtocol("SASL_SSL");
		kafkaProperties.getProperties().put("sasl.mechanism", "PLAIN");
		// Settings for the application's own clients
		kafkaProperties.getProducer().setAcks("1");
		kafkaProperties.getConsumer().setGroupId("my-app-group");
		kafkaProperties.getStreams().setStateDir("/tmp/my-app-streams");
		kafkaProperties.getAdmin().getProperties().put("request.timeout.ms", "1000");

		Map<String, Object> clientProperties = KafkaSessionRepositoryAutoConfiguration.clientProperties(kafkaProperties,
				null, Map.of());

		assertThat(clientProperties)
			.containsEntry(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, List.of("broker-1:9092", "broker-2:9092"))
			.containsEntry(CommonClientConfigs.CLIENT_ID_CONFIG, "my-app")
			.containsEntry(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, "SASL_SSL")
			.containsEntry("sasl.mechanism", "PLAIN")
			.doesNotContainKeys("acks", "group.id", "state.dir", "request.timeout.ms");
	}

	@Test
	void clientPropertiesTakeTheConnectionDetailsOverTheProperties() {
		KafkaProperties kafkaProperties = new KafkaProperties();
		kafkaProperties.setBootstrapServers(List.of("from-properties:9092"));
		kafkaProperties.getSecurity().setProtocol("PLAINTEXT");
		SslBundle sslBundle = SslBundle.of(SslStoreBundle.NONE);

		Map<String, Object> clientProperties = KafkaSessionRepositoryAutoConfiguration.clientProperties(kafkaProperties,
				new SecureConnectionDetails(sslBundle), Map.of());

		assertThat(clientProperties)
			.containsEntry(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, List.of("from-details:9093"))
			.containsEntry(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, "SSL")
			.containsEntry(SslConfigs.SSL_ENGINE_FACTORY_CLASS_CONFIG, SslBundleSslEngineFactory.class)
			.containsEntry(SslBundle.class.getName(), sslBundle);
	}

	@Test
	void clientPropertiesTakeTheStorePropertiesOverEverythingElse() {
		KafkaProperties kafkaProperties = new KafkaProperties();
		kafkaProperties.getProperties().put("compression.type", "gzip");

		Map<String, Object> clientProperties = KafkaSessionRepositoryAutoConfiguration.clientProperties(kafkaProperties,
				new SecureConnectionDetails(null),
				Map.of("compression.type", "zstd", CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, "sessions:9092"));

		assertThat(clientProperties).containsEntry("compression.type", "zstd")
			.containsEntry(CommonClientConfigs.BOOTSTRAP_SERVERS_CONFIG, "sessions:9092");
	}

	private static String bootstrapServers(EmbeddedKafkaBroker broker) {
		return "spring.kafka.bootstrap-servers=" + broker.getBrokersAsString();
	}

	/** Store settings that fit the single-node broker, with topics of their own. */
	private static String[] storeProperties(String topicPrefix) {
		return new String[] { "spring.ai.session.repository.kafka.topic-prefix=" + topicPrefix,
				"spring.ai.session.repository.kafka.partitions=2",
				"spring.ai.session.repository.kafka.replication-factor=1",
				"spring.ai.session.repository.kafka.standby-replicas=0",
				"spring.ai.session.repository.kafka.state-directory=" + stateDirectory.resolve(topicPrefix) };
	}

	@Configuration(proxyBeanMethods = false)
	static class OwnRepository {

		@Bean
		SessionRepository sessionRepository() {
			return InMemorySessionRepository.builder().build();
		}

	}

	/**
	 * Stands in for a component that takes work in and calls the store, a Kafka listener
	 * container for example: it records whether the store runs when it starts and when it
	 * stops.
	 */
	static final class StoreCaller implements SmartLifecycle, ApplicationContextAware {

		private final int phase;

		private final List<Boolean> storeRunning;

		private @Nullable ApplicationContext context;

		private volatile boolean running;

		StoreCaller(int phase, List<Boolean> storeRunning) {
			this.phase = phase;
			this.storeRunning = storeRunning;
		}

		@Override
		public void setApplicationContext(ApplicationContext context) {
			this.context = context;
		}

		@Override
		public void start() {
			record();
			this.running = true;
		}

		@Override
		public void stop() {
			record();
			this.running = false;
		}

		private void record() {
			this.storeRunning
				.add(Objects.requireNonNull(this.context).getBean(KafkaSessionRepository.class).isRunning());
		}

		@Override
		public boolean isRunning() {
			return this.running;
		}

		@Override
		public int getPhase() {
			return this.phase;
		}

	}

	private record SecureConnectionDetails(@Nullable SslBundle sslBundle) implements KafkaConnectionDetails {

		@Override
		public List<String> getBootstrapServers() {
			return List.of("from-details:9093");
		}

		@Override
		public String getSecurityProtocol() {
			return "SSL";
		}

		@Override
		public @Nullable SslBundle getSslBundle() {
			return this.sslBundle;
		}

	}

}
