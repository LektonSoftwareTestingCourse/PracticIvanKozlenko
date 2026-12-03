package com.processing.transactionlogger;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.SimpleMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static com.processing.transactionlogger.config.RabbitMQConfig.DLQ_QUEUE;
import static com.processing.transactionlogger.config.RabbitMQConfig.DLQ_ROUTING_KEY;
import static com.processing.transactionlogger.config.RabbitMQConfig.DLX_EXCHANGE;
import static com.processing.transactionlogger.config.RabbitMQConfig.EXCHANGE;
import static com.processing.transactionlogger.config.RabbitMQConfig.QUEUE;
import static com.processing.transactionlogger.config.RabbitMQConfig.ROUTING_KEY;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.notNullValue;

@SpringBootTest
@Import(TransactionLogDlqIT.ListenerTopology.class)
@Testcontainers
class TransactionLogDlqIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management");

    @Autowired
    private RabbitTemplate rabbit;
    @Autowired
    private RabbitAdmin queues;
    @Autowired
    private JdbcTemplate jdbc;

    @BeforeEach
    void clearDatabaseAndQueues() {
        jdbc.execute("TRUNCATE transactions RESTART IDENTITY CASCADE");
        queues.purgeQueue(QUEUE);
        queues.purgeQueue(DLQ_QUEUE);
    }

    @Test
    void deadLettersMalformedJsonAndPersistsTheNextValidMessage() {
        TransactionRequest valid = approvedTransaction();
        byte[] invalidJson = "{\"stan\":".getBytes(StandardCharsets.UTF_8);
        MessageProperties properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setMessageId(UUID.randomUUID().toString());

        rabbit.send(EXCHANGE, ROUTING_KEY, new Message(invalidJson, properties));

        Message deadLetter = await("rejected message in the DLQ").atMost(5, SECONDS)
                .pollInterval(100, MILLISECONDS).until(() -> rabbit.receive(DLQ_QUEUE), notNullValue());
        assertThat(deadLetter.getBody()).isEqualTo(invalidJson);
        assertThat(deadLetter.getMessageProperties().getMessageId()).isEqualTo(properties.getMessageId());
        assertThat(deadLetter.getMessageProperties().getXDeathHeader()).singleElement().satisfies(death -> {
            assertThat(death.get("queue")).isEqualTo(QUEUE);
            assertThat(death.get("reason")).isEqualTo("rejected");
            assertThat(death.get("count")).isEqualTo(1L);
        });
        assertThat(queues.getQueueInfo(QUEUE).getMessageCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transactions", Integer.class)).isZero();

        rabbit.convertAndSend(EXCHANGE, ROUTING_KEY, valid);

        await("valid transaction committed").atMost(5, SECONDS).pollInterval(100, MILLISECONDS)
                .untilAsserted(() -> assertThat(jdbc.queryForList(
                        "SELECT id FROM transactions WHERE rrn = ? AND stan = ? AND status = 'APPROVED'",
                        UUID.class, valid.rrn(), valid.stan())).containsExactly(valid.id()));
    }

    private static TransactionRequest approvedTransaction() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        String stan = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        String rrn = String.format(Locale.ROOT, "%012d", random.nextLong(1_000_000_000_000L));
        String pan = String.format(Locale.ROOT, "400000%010d", random.nextLong(10_000_000_000L));
        Instant time = Instant.parse("2026-01-15T10:15:30Z");
        return new TransactionRequest(UUID.randomUUID(), "0100", stan, rrn, pan, "000000", new BigDecimal("300"),
                "643", "TERM0001", "POS", "MERCH0000000001", "5411", "ACQ001", "ISS001",
                new BigDecimal("5"), TransactionStatus.APPROVED, null, "123456", 15, time, time);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ListenerTopology {

        @Bean
        Declarables deadLetterTopology() {
            DirectExchange exchange = new DirectExchange(DLX_EXCHANGE, true, false);
            Queue queue = QueueBuilder.durable(DLQ_QUEUE).ttl(60_000).build();
            return new Declarables(exchange, queue, BindingBuilder.bind(queue).to(exchange).with(DLQ_ROUTING_KEY));
        }

        @Bean
        SimpleMessageConverter transactionMessageConverter() {
            SimpleMessageConverter converter = new SimpleMessageConverter();
            converter.setAllowedListPatterns(List.of(TransactionRequest.class.getName(),
                    TransactionStatus.class.getName(), Enum.class.getName(), "java.time.*", "java.math.*",
                    "java.util.UUID"));
            return converter;
        }
    }
}
