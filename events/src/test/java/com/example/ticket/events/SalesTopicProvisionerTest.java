package com.example.ticket.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.InvalidReplicationFactorException;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaAdmin;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

class SalesTopicProvisionerTest {

	private static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"))
		.withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE", "false")
		.withEnv("KAFKA_MESSAGE_MAX_BYTES", "16777216")
		.withStartupTimeout(Duration.ofMinutes(2));

	static {
		KAFKA.start();
	}

	@Test
	void createsMissingTopicWithExpectedPartitionsRetentionAndMaxMessageBytes() throws Exception {
		String topic = "provision-new-" + UUID.randomUUID();
		var provisioner = new SalesTopicProvisioner(kafkaAdmin(), topic, true);

		provisioner.afterSingletonsInstantiated();

		try (Admin admin = admin()) {
			var description = admin.describeTopics(List.of(topic)).allTopicNames().get(10, TimeUnit.SECONDS).get(topic);
			assertThat(description.partitions()).hasSize(6);
			assertThat(description.partitions().getFirst().replicas()).hasSize(1);

			var resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
			var config = admin.describeConfigs(List.of(resource)).all().get(10, TimeUnit.SECONDS).get(resource);
			assertThat(config.get("cleanup.policy").value()).isEqualTo("delete");
			assertThat(config.get("retention.ms").value()).isEqualTo("-1");
			assertThat(config.get("retention.bytes").value()).isEqualTo("-1");
			assertThat(config.get("max.message.bytes").value()).isEqualTo("16777216");
			assertThat(config.get("min.insync.replicas").source())
				.isNotEqualTo(ConfigEntry.ConfigSource.DYNAMIC_TOPIC_CONFIG);
		}
	}

	@Test
	void createsTheTopicWithTheConfiguredReplicationFactorAndMinInsyncReplicas() throws Exception {
		String topic = "provision-replicated-" + UUID.randomUUID();
		new SalesTopicProvisioner(kafkaAdmin(), topic, true, (short) 1, "1").afterSingletonsInstantiated();
		try (Admin admin = admin()) {
			var resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
			var config = admin.describeConfigs(List.of(resource)).all().get(10, TimeUnit.SECONDS).get(resource);
			assertThat(config.get("min.insync.replicas").source())
				.isEqualTo(ConfigEntry.ConfigSource.DYNAMIC_TOPIC_CONFIG);
		}

		// one broker: a factor of 3 reaches the broker, which refuses it
		assertThatThrownBy(() -> new SalesTopicProvisioner(kafkaAdmin(), "provision-rf3-" + UUID.randomUUID(), true,
				(short) 3, "2").afterSingletonsInstantiated())
			.hasCauseInstanceOf(InvalidReplicationFactorException.class);
	}

	@Test
	void updatesMaxMessageBytesIdempotentlyWithoutAlteringExistingPartitionsOrRetention() throws Exception {
		String topic = "provision-existing-" + UUID.randomUUID();
		try (Admin admin = admin()) {
			admin.createTopics(List.of(new NewTopic(topic, 8, (short) 1)
				.configs(Map.of("retention.ms", "60000", "max.message.bytes", "1048576"))))
				.all()
				.get(10, TimeUnit.SECONDS);
		}

		var provisioner = new SalesTopicProvisioner(kafkaAdmin(), topic, true);
		provisioner.afterSingletonsInstantiated();
		provisioner.afterSingletonsInstantiated();

		try (Admin admin = admin()) {
			var description = admin.describeTopics(List.of(topic)).allTopicNames().get(10, TimeUnit.SECONDS).get(topic);
			assertThat(description.partitions()).hasSize(8);

			var resource = new ConfigResource(ConfigResource.Type.TOPIC, topic);
			var config = admin.describeConfigs(List.of(resource)).all().get(10, TimeUnit.SECONDS).get(resource);
			assertThat(config.get("retention.ms").value()).isEqualTo("60000");
			assertThat(config.get("max.message.bytes").value()).isEqualTo("16777216");
		}
	}

	@Test
	void skipsWhenDisabledOrBrokerIsUnreachable() throws Exception {
		String disabledTopic = "provision-disabled-" + UUID.randomUUID();
		new SalesTopicProvisioner(kafkaAdmin(), disabledTopic, false).afterSingletonsInstantiated();
		try (Admin admin = admin()) {
			assertThat(admin.listTopics().names().get(10, TimeUnit.SECONDS)).doesNotContain(disabledTopic);
		}

		var unreachable = new KafkaAdmin(Map.of(
				AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:1",
				AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 500,
				AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 1000));
		assertThatCode(() -> new SalesTopicProvisioner(unreachable, "ignored", true).afterSingletonsInstantiated())
			.doesNotThrowAnyException();
	}

	private static KafkaAdmin kafkaAdmin() {
		return new KafkaAdmin(Map.of(
				AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
				AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5_000,
				AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 10_000));
	}

	private static Admin admin() {
		return Admin.create(kafkaAdmin().getConfigurationProperties());
	}
}
