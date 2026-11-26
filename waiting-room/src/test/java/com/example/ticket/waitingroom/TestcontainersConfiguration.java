package com.example.ticket.waitingroom;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.config.TopicBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

/** Redis and Kafka, shared by every test context; Redis is static so a test can pause it. */
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

	public static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
		.withExposedPorts(6379);

	@Bean
	@ServiceConnection(name = "redis")
	GenericContainer<?> redisContainer() {
		return REDIS;
	}

	@Bean
	@ServiceConnection
	KafkaContainer kafkaContainer() {
		return new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"));
	}

	/** The sales outbox topic, created before the listener is assigned its partitions. */
	@Bean
	NewTopic salesTopic() {
		return TopicBuilder.name("ticket.sales.events.v1").partitions(2).replicas(1).build();
	}
}
