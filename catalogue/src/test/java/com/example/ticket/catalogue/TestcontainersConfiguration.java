package com.example.ticket.catalogue;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;

import org.flywaydb.core.Flyway;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * One PostgreSQL and one Kafka for the whole test JVM. A container pair per test class made
 * catalogue the slowest module in `verify`; Spring tests import the bean, plain-JUnit tests read
 * the static fields, so every class shares the same started containers and the same schema.
 */
@TestConfiguration(proxyBeanMethods = false)
class TestcontainersConfiguration {

	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18"));

	// CatalogueListenerTest pushes a 100,000-Seat snapshot through Kafka, above the 1 MiB default.
	static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.2"))
		.withEnv("KAFKA_MESSAGE_MAX_BYTES", "16777216")
		.withStartupTimeout(Duration.ofMinutes(2));

	static final DriverManagerDataSource DATA_SOURCE;

	static final JdbcClient JDBC;

	static {
		POSTGRES.start();
		KAFKA.start();
		try (var admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
				POSTGRES.getPassword()); var statement = admin.createStatement()) {
			statement.execute("CREATE ROLE catalogue LOGIN PASSWORD 'catalogue'");
			statement.execute("CREATE SCHEMA catalogue AUTHORIZATION catalogue");
			// OrderProjectionTest keeps a neighbour's table to prove the catalogue role cannot read it.
			statement.execute("CREATE SCHEMA sales");
			statement.execute("CREATE TABLE sales.marker (id bigint)");
			statement.execute("INSERT INTO sales.marker VALUES (1)");
		}
		catch (SQLException e) {
			throw new IllegalStateException(e);
		}
		String url = POSTGRES.getJdbcUrl();
		DATA_SOURCE = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=catalogue",
				"catalogue", "catalogue");
		Flyway.configure()
			.dataSource(DATA_SOURCE)
			.schemas("catalogue")
			.defaultSchema("catalogue")
			.locations("classpath:db/migration")
			.load()
			.migrate();
		JDBC = JdbcClient.create(DATA_SOURCE);
	}

	// DynamicPropertyRegistrar, not @ServiceConnection: the tests log in as the catalogue role.
	@Bean
	DynamicPropertyRegistrar containers() {
		return (registry) -> {
			registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
			registry.add("spring.datasource.username", () -> "catalogue");
			registry.add("spring.datasource.password", () -> "catalogue");
			registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
		};
	}

}
