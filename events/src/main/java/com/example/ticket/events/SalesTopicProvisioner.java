package com.example.ticket.events;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.LeaderNotAvailableException;
import org.apache.kafka.common.errors.NotControllerException;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.kafka.core.KafkaAdmin;

/**
 * Ensures the sales outbox topic exists with infinite retention and 16 MiB records before a consumer listener starts,
 * preserving existing topics and partitions while raising {@code max.message.bytes}. The replication factor and
 * {@code min.insync.replicas} apply when the topic is created: 1 and the broker's default unless configured (the
 * high-availability overlay sets 3 and 2).
 */
public class SalesTopicProvisioner implements SmartInitializingSingleton {

	private static final Logger log = LoggerFactory.getLogger(SalesTopicProvisioner.class);

	private static final int PARTITIONS = 6;

	private static final String MAX_MESSAGE_BYTES = "16777216";

	private static final long ADMIN_TIMEOUT_SECONDS = 15;

	private static final int MAX_ATTEMPTS = 5;

	private static final long RETRY_BACKOFF_MILLIS = 500;

	private final KafkaAdmin kafkaAdmin;

	private final String topic;

	private final boolean enabled;

	private final short replicationFactor;

	private final String minInsyncReplicas;

	public SalesTopicProvisioner(KafkaAdmin kafkaAdmin, String topic, boolean enabled) {
		this(kafkaAdmin, topic, enabled, (short) 1, "");
	}

	/** {@code minInsyncReplicas} blank: the broker's default. */
	public SalesTopicProvisioner(KafkaAdmin kafkaAdmin, String topic, boolean enabled, short replicationFactor,
			String minInsyncReplicas) {
		this.kafkaAdmin = kafkaAdmin;
		this.topic = topic;
		this.enabled = enabled;
		this.replicationFactor = replicationFactor;
		this.minInsyncReplicas = minInsyncReplicas;
	}

	@Override
	public void afterSingletonsInstantiated() {
		if (!enabled) {
			return;
		}
		provision();
	}

	public void provision() {
		try (Admin admin = Admin.create(kafkaAdmin.getConfigurationProperties())) {
			for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
				try {
					ensureTopic(admin);
					return;
				}
				catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException("interrupted while provisioning Kafka topic " + topic, e);
				}
				catch (ExecutionException e) {
					Throwable cause = e.getCause();
					if (isRetryableStartupRace(cause) && attempt < MAX_ATTEMPTS) {
						log.debug("retrying Kafka topic provisioning for {} (attempt {}/{})", topic, attempt,
								MAX_ATTEMPTS, cause);
						sleep(RETRY_BACKOFF_MILLIS);
						continue;
					}
					if (isBrokerUnavailable(cause)) {
						log.warn("skipping Kafka topic provisioning for {}: broker unreachable", topic, cause);
						return;
					}
					throw new IllegalStateException("failed to provision Kafka topic " + topic, cause);
				}
				catch (TimeoutException e) {
					log.warn("skipping Kafka topic provisioning for {}: timed out", topic, e);
					return;
				}
			}
		}
	}

	private void ensureTopic(Admin admin) throws ExecutionException, InterruptedException, TimeoutException {
		var configs = new HashMap<>(Map.of(
				"cleanup.policy", "delete",
				"retention.ms", "-1",
				"retention.bytes", "-1",
				"max.message.bytes", MAX_MESSAGE_BYTES));
		if (minInsyncReplicas != null && !minInsyncReplicas.isBlank()) {
			configs.put("min.insync.replicas", minInsyncReplicas);
		}
		var definition = new NewTopic(topic, PARTITIONS, replicationFactor).configs(configs);
		try {
			admin.createTopics(List.of(definition)).all().get(ADMIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		}
		catch (ExecutionException e) {
			if (!(e.getCause() instanceof TopicExistsException)) {
				throw e;
			}
		}
		var resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
		Collection<AlterConfigOp> ops = List.of(
				new AlterConfigOp(new ConfigEntry("max.message.bytes", MAX_MESSAGE_BYTES), AlterConfigOp.OpType.SET));
		admin.incrementalAlterConfigs(Map.of(resource, ops)).all().get(ADMIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		awaitMetadataPropagation(admin, resource);
	}

	private void awaitMetadataPropagation(Admin admin, ConfigResource resource)
			throws ExecutionException, InterruptedException, TimeoutException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(ADMIN_TIMEOUT_SECONDS);
		while (true) {
			try {
				admin.describeTopics(List.of(topic)).allTopicNames().get(ADMIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
				var config = admin.describeConfigs(List.of(resource)).all().get(ADMIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
					.get(resource);
				var maxBytes = config == null ? null : config.get("max.message.bytes");
				if (maxBytes != null && MAX_MESSAGE_BYTES.equals(maxBytes.value())) {
					return;
				}
			}
			catch (ExecutionException e) {
				if (!isRetryableStartupRace(e.getCause()) || System.nanoTime() >= deadline) {
					throw e;
				}
			}
			if (System.nanoTime() >= deadline) {
				throw new IllegalStateException("timed out waiting for Kafka topic metadata " + topic);
			}
			sleep(50);
		}
	}

	private static boolean isRetryableStartupRace(Throwable cause) {
		return cause instanceof NotControllerException
				|| cause instanceof LeaderNotAvailableException
				|| cause instanceof UnknownTopicOrPartitionException;
	}

	private static boolean isBrokerUnavailable(Throwable cause) {
		return cause instanceof org.apache.kafka.common.errors.TimeoutException;
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}
}
