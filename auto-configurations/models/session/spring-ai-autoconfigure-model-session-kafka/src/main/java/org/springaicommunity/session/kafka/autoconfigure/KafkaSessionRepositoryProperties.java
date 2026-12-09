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

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.session.kafka.KafkaSessionRepository;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The properties of the Kafka session repository, under
 * {@code spring.ai.session.repository.kafka}.
 * <p>
 * The connection to Kafka is not set here. The repository connects the way the
 * application's other Kafka clients do, with the {@code spring.kafka} settings or a
 * service connection.
 *
 * @author Soby Chacko
 * @since 0.13.0
 */
@ConfigurationProperties(KafkaSessionRepositoryProperties.CONFIG_PREFIX)
public class KafkaSessionRepositoryProperties {

	public static final String CONFIG_PREFIX = "spring.ai.session.repository.kafka";

	/**
	 * The prefix of the requests and replies topics, and the Kafka Streams application
	 * id; {@code spring-ai-session} by default. Every instance of the application uses
	 * the same prefix, and it must not change once the store holds sessions.
	 */
	private String topicPrefix = KafkaSessionRepository.DEFAULT_TOPIC_PREFIX;

	/**
	 * The number of partitions of the topics, which is the most instances that share the
	 * work; 12 by default. It cannot change once the topics exist.
	 */
	private int partitions = KafkaSessionRepository.DEFAULT_PARTITIONS;

	/** The replication factor of the topics and the changelogs; 3 by default. */
	private short replicationFactor = KafkaSessionRepository.DEFAULT_REPLICATION_FACTOR;

	/**
	 * The number of warm copies of each store kept on other instances, for a fast
	 * takeover; 1 by default.
	 */
	private int standbyReplicas = KafkaSessionRepository.DEFAULT_STANDBY_REPLICAS;

	/**
	 * The directory of the local stores; the Kafka Streams default when not set.
	 */
	private @Nullable String stateDirectory;

	/**
	 * How long a call waits for its answer, and startup for Kafka Streams; 30 seconds by
	 * default.
	 */
	private Duration operationTimeout = KafkaSessionRepository.DEFAULT_OPERATION_TIMEOUT;

	/**
	 * How long conversation content stays in Kafka after it is no longer needed; 1 day by
	 * default.
	 */
	private Duration contentRetention = KafkaSessionRepository.DEFAULT_CONTENT_RETENTION;

	/** The largest request, reply or changelog record, in bytes; 8 MB by default. */
	private int maxMessageBytes = KafkaSessionRepository.DEFAULT_MAX_MESSAGE_BYTES;

	/**
	 * Kafka client properties for the store's clients only. They are applied over the
	 * {@code spring.kafka} settings; the settings the store's guarantees rely on are
	 * applied over both.
	 */
	private Map<String, String> properties = new HashMap<>();

	public String getTopicPrefix() {
		return this.topicPrefix;
	}

	public void setTopicPrefix(String topicPrefix) {
		this.topicPrefix = topicPrefix;
	}

	public int getPartitions() {
		return this.partitions;
	}

	public void setPartitions(int partitions) {
		this.partitions = partitions;
	}

	public short getReplicationFactor() {
		return this.replicationFactor;
	}

	public void setReplicationFactor(short replicationFactor) {
		this.replicationFactor = replicationFactor;
	}

	public int getStandbyReplicas() {
		return this.standbyReplicas;
	}

	public void setStandbyReplicas(int standbyReplicas) {
		this.standbyReplicas = standbyReplicas;
	}

	public @Nullable String getStateDirectory() {
		return this.stateDirectory;
	}

	public void setStateDirectory(@Nullable String stateDirectory) {
		this.stateDirectory = stateDirectory;
	}

	public Duration getOperationTimeout() {
		return this.operationTimeout;
	}

	public void setOperationTimeout(Duration operationTimeout) {
		this.operationTimeout = operationTimeout;
	}

	public Duration getContentRetention() {
		return this.contentRetention;
	}

	public void setContentRetention(Duration contentRetention) {
		this.contentRetention = contentRetention;
	}

	public int getMaxMessageBytes() {
		return this.maxMessageBytes;
	}

	public void setMaxMessageBytes(int maxMessageBytes) {
		this.maxMessageBytes = maxMessageBytes;
	}

	public Map<String, String> getProperties() {
		return this.properties;
	}

	public void setProperties(Map<String, String> properties) {
		this.properties = properties;
	}

}
