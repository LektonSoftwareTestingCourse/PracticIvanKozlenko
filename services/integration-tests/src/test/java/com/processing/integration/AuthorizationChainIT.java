package com.processing.integration;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static io.restassured.RestAssured.given;
import static io.restassured.http.ContentType.JSON;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;

@Testcontainers(parallel = true)
class AuthorizationChainIT {

    private static final int HTTP_PORT = 8080;
    private static final String BIN = "400000";
    private static final String ISSUER_ID = "ISS001";
    private static final String CARD_DB = "cards";
    private static final String AUTH_DB = "authorization";
    private static final String LOG_DB = "transaction_logger";
    private static final BigDecimal AMOUNT = new BigDecimal("300");
    private static final BigDecimal FEE = new BigDecimal("5");
    private static final Instant TRANSMISSION_TIME = Instant.parse("2026-01-15T10:15:30Z");
    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withNetwork(NETWORK).withNetworkAliases("postgres")
            .withInitScript("create-service-databases.sql");

    @Container
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management")
            .withAdminUser("practice6").withAdminPassword(UUID.randomUUID().toString())
            .withNetwork(NETWORK).withNetworkAliases("rabbitmq");

    @Container
    static final GenericContainer<?> WIREMOCK = new GenericContainer<>("wiremock/wiremock:3.13.1")
            .withNetwork(NETWORK).withNetworkAliases("wiremock")
            .withExposedPorts(HTTP_PORT).waitingFor(Wait.forHttp("/__admin/mappings"));

    @Container
    static final GenericContainer<?> CARDS = service("card-management")
            .withEnv(databaseEnvironment(CARD_DB)).withEnv(brokerEnvironment())
            .dependsOn(POSTGRES, RABBIT);

    @Container
    static final GenericContainer<?> AUTHORIZATION = service("authorization")
            .withEnv(databaseEnvironment(AUTH_DB))
            .withEnv("CARD_MGMT_URL", "http://card-management:8080")
            .withEnv("BIN_LOOKUP_URL", "http://wiremock:8080")
            .dependsOn(POSTGRES, CARDS, WIREMOCK);

    @Container
    static final GenericContainer<?> LOGGER = service("transaction-logger")
            .withEnv(databaseEnvironment(LOG_DB)).withEnv(brokerEnvironment())
            .withEnv("SPRING_AMQP_DESERIALIZATION_TRUST_ALL", "true")
            .dependsOn(POSTGRES, RABBIT);

    @Container
    static final GenericContainer<?> SWITCH = service("switch")
            .withEnv(brokerEnvironment())
            .withEnv("AUTH_URL", "http://authorization:8080")
            .withEnv("LOGGER_URL", "http://transaction-logger:8080")
            .withEnv("MERCHANT_URL", "http://wiremock:8080")
            .dependsOn(AUTHORIZATION, LOGGER, RABBIT, WIREMOCK);

    @BeforeEach
    void resetState() throws Exception {
        database(CARD_DB).execute("""
                TRUNCATE cards, reservations, reservation_rollbacks, outbox_event RESTART IDENTITY CASCADE
                """);
        database(AUTH_DB).execute("TRUNCATE limit_usage RESTART IDENTITY CASCADE");
        database(LOG_DB).execute("TRUNCATE transactions RESTART IDENTITY CASCADE");

        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(RABBIT.getHost());
        factory.setPort(RABBIT.getAmqpPort());
        factory.setUsername(RABBIT.getAdminUsername());
        factory.setPassword(RABBIT.getAdminPassword());
        try (Connection connection = factory.newConnection(); Channel channel = connection.createChannel()) {
            channel.queuePurge("transaction-log");
            channel.queuePurge("transaction-log-dlq");
            channel.queuePurge("card-notifications");
            channel.queuePurge("card-notifications-dlq");
        }

        requestTo(WIREMOCK).post("/__admin/reset").then().statusCode(200);
    }

    @Test
    void approvedTransactionCommitsUsageReservationAndRabbitLog() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        String pan = BIN + String.format(Locale.ROOT, "%010d", random.nextLong(10_000_000_000L));
        String stan = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        LocalDate usageDate = TRANSMISSION_TIME.atZone(ZoneOffset.UTC).toLocalDate();
        insertActiveCard(pan);
        stubUnmanagedDependencies(pan, stan);

        String rrn = requestTo(SWITCH).body(Map.ofEntries(
                        Map.entry("mti", "0100"), Map.entry("stan", stan), Map.entry("pan", pan),
                        Map.entry("processingCode", "000000"), Map.entry("amount", AMOUNT),
                        Map.entry("currencyCode", "643"), Map.entry("terminalId", "TERM0001"),
                        Map.entry("terminalType", "POS"), Map.entry("merchantId", "MERCH0000000001"),
                        Map.entry("mcc", "5411"), Map.entry("acquirerId", "ACQ001"),
                        Map.entry("transmissionDateTime", TRANSMISSION_TIME.toString())))
                .post("/api/internal/route")
                .then().statusCode(200).body("status", equalTo("APPROVED")).body("responseCode", equalTo("00"))
                .body("stan", equalTo(stan)).body("rrn", matchesPattern("[0-9]{12}")).extract().path("rrn");

        assertThat(database(AUTH_DB).queryForList(
                "SELECT daily_amount, monthly_amount FROM limit_usage WHERE pan = ? AND usage_date = ?", pan, usageDate))
                .singleElement().satisfies(row -> {
                    assertThat((BigDecimal) row.get("daily_amount")).isEqualByComparingTo(AMOUNT);
                    assertThat((BigDecimal) row.get("monthly_amount")).isEqualByComparingTo(AMOUNT);
                });
        assertThat(database(CARD_DB).queryForList(
                "SELECT reservation_amount, status FROM reservations WHERE pan = ? AND rrn = ?", pan, rrn))
                .singleElement().satisfies(row -> {
                    assertThat(row.get("status")).isEqualTo("RESERVED");
                    assertThat((BigDecimal) row.get("reservation_amount")).isEqualByComparingTo(AMOUNT);
                });
        JdbcTemplate loggerDb = database(LOG_DB);
        await("approved transaction stored by the RabbitMQ consumer").atMost(5, SECONDS)
                .pollInterval(100, MILLISECONDS).untilAsserted(() -> assertThat(loggerDb.queryForList("""
                                SELECT stan, pan, status, amount, acquiring_fee FROM transactions WHERE rrn = ?
                                """, rrn))
                        .singleElement().satisfies(row -> {
                            assertThat(row).containsEntry("stan", stan).containsEntry("pan", pan)
                                    .containsEntry("status", "APPROVED");
                            assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo(AMOUNT);
                            assertThat((BigDecimal) row.get("acquiring_fee")).isEqualByComparingTo(FEE);
                        }));
        requestTo(WIREMOCK).body(Map.of("method", "GET", "url", "/api/bin/" + BIN))
                .post("/__admin/requests/count").then().statusCode(200).body("count", equalTo(1));
    }

    private static void insertActiveCard(String pan) {
        database(CARD_DB).update("""
                INSERT INTO cards (id, pan, bin, cardholder_name, expiry_date, status, currency_code,
                                   daily_limit, monthly_limit, available_balance, issuer_id)
                VALUES (?, ?, ?, 'TEST CARDHOLDER', '0629', 'ACTIVE', '643', 1000, 5000, 10000, ?)
                """, UUID.randomUUID(), pan, BIN, ISSUER_ID);
    }

    private static void stubUnmanagedDependencies(String pan, String stan) {
        addStub(Map.of("method", "GET", "url", "/api/bin/" + BIN),
                Map.of("bin", BIN, "issuerId", ISSUER_ID));
        addStub(Map.of("method", "POST", "url", "/api/simulator/merchant/fee", "bodyPatterns", List.of(
                        Map.of("matchesJsonPath", Map.of("expression", "$.pan", "equalTo", pan)),
                        Map.of("matchesJsonPath", Map.of("expression", "$.stan", "equalTo", stan)))),
                Map.of("acquirerFee", FEE));
    }

    private static void addStub(Map<String, ?> request, Map<String, ?> response) {
        requestTo(WIREMOCK).body(Map.of("request", request, "response", Map.of(
                        "status", 200, "headers", Map.of("Content-Type", "application/json"), "jsonBody", response)))
                .post("/__admin/mappings").then().statusCode(201);
    }

    private static RequestSpecification requestTo(GenericContainer<?> service) {
        return given().baseUri("http://" + service.getHost()).port(service.getMappedPort(HTTP_PORT))
                .contentType(JSON).log().ifValidationFails();
    }

    private static JdbcTemplate database(String name) {
        String url = "jdbc:postgresql://%s:%d/%s".formatted(POSTGRES.getHost(), POSTGRES.getMappedPort(5432), name);
        return new JdbcTemplate(new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    private static GenericContainer<?> service(String name) {
        Path jar = Path.of("target", "service-jars", name + ".jar").toAbsolutePath();
        return new GenericContainer<>("eclipse-temurin:21-jre-alpine")
                .withNetwork(NETWORK).withNetworkAliases(name)
                .withExposedPorts(HTTP_PORT)
                .withCopyFileToContainer(MountableFile.forHostPath(jar), "/app.jar")
                .withEnv("PORT", Integer.toString(HTTP_PORT))
                .withEnv("SERVER_PORT", Integer.toString(HTTP_PORT))
                .withCommand("java", "-Xmx256m", "-XX:ActiveProcessorCount=2", "-jar", "/app.jar")
                .waitingFor(Wait.forHttp("/actuator/health").withStartupTimeout(Duration.ofMinutes(2)));
    }

    private static Map<String, String> databaseEnvironment(String name) {
        return Map.of("POSTGRES_HOST", "postgres", "POSTGRES_DB", name,
                "POSTGRES_USER", POSTGRES.getUsername(), "POSTGRES_PASSWORD", POSTGRES.getPassword());
    }

    private static Map<String, String> brokerEnvironment() {
        return Map.of("SPRING_RABBITMQ_HOST", "rabbitmq", "SPRING_RABBITMQ_USERNAME", RABBIT.getAdminUsername(),
                "SPRING_RABBITMQ_PASSWORD", RABBIT.getAdminPassword());
    }
}
