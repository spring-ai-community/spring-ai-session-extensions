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
package org.springaicommunity.session.dynamodb.autoconfigure;

import java.net.URI;
import java.util.HashSet;
import java.util.Set;

import org.jspecify.annotations.Nullable;
import org.springaicommunity.session.dynamodb.DynamoDbSessionRepository;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings of the {@link DynamoDbSessionRepository} that
 * {@link DynamoDbSessionRepositoryAutoConfiguration} creates.
 *
 * @author Durga Dasepalli
 * @since 0.13.0
 */
@ConfigurationProperties(DynamoDbSessionRepositoryProperties.CONFIG_PREFIX)
public class DynamoDbSessionRepositoryProperties {

	public static final String CONFIG_PREFIX = "spring.ai.session.repository.dynamodb";

	/**
	 * The table that holds the sessions.
	 */
	private String tableName = DynamoDbSessionRepository.DEFAULT_TABLE_NAME;

	/**
	 * Whether to create the table and its indexes when it does not exist. Off by default,
	 * for tables managed by infrastructure code.
	 */
	private boolean createTable;

	/**
	 * Metadata keys to index for lookups by metadata, besides the principal, which is
	 * always indexed.
	 */
	private Set<String> indexedAttributes = new HashSet<>();

	/**
	 * The AWS region of the client this module creates. Ignored when the application
	 * defines its own DynamoDbClient; when unset, the SDK's default region lookup
	 * applies.
	 */
	private @Nullable String region;

	/**
	 * An endpoint for the client this module creates, such as DynamoDB Local. Ignored
	 * when the application defines its own DynamoDbClient.
	 */
	private @Nullable URI endpoint;

	public String getTableName() {
		return this.tableName;
	}

	public void setTableName(String tableName) {
		this.tableName = tableName;
	}

	public boolean isCreateTable() {
		return this.createTable;
	}

	public void setCreateTable(boolean createTable) {
		this.createTable = createTable;
	}

	public Set<String> getIndexedAttributes() {
		return this.indexedAttributes;
	}

	public void setIndexedAttributes(Set<String> indexedAttributes) {
		this.indexedAttributes = indexedAttributes;
	}

	public @Nullable String getRegion() {
		return this.region;
	}

	public void setRegion(@Nullable String region) {
		this.region = region;
	}

	public @Nullable URI getEndpoint() {
		return this.endpoint;
	}

	public void setEndpoint(@Nullable URI endpoint) {
		this.endpoint = endpoint;
	}

}
