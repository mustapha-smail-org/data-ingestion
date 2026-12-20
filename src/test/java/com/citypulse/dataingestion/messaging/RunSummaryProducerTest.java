package com.citypulse.dataingestion.messaging;

import com.citypulse.events.avro.IngestionRunSummary;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.*;

class RunSummaryProducerTest {

    private static final String TOPIC = "citypulse.ingestion-runs.v1";

    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, IngestionRunSummary> kafkaTemplate = mock(KafkaTemplate.class);
    private final RunSummaryProducer producer = new RunSummaryProducer(kafkaTemplate, TOPIC);

    private final IngestionRunSummary summary = new IngestionRunSummary(
            Instant.parse("2026-12-20T03:00:00Z"), Instant.parse("2026-12-20T03:01:00Z"),
            "SUCCESS", 3, 2, 1, 0, null);

    @Test
    void sendsSummaryToRunsTopic() {
        when(kafkaTemplate.send(TOPIC, summary)).thenReturn(CompletableFuture.completedFuture(null));

        producer.publish(summary);

        verify(kafkaTemplate).send(TOPIC, summary);
    }

    @Test
    void neverThrowsWhenSendFails() {
        when(kafkaTemplate.send(TOPIC, summary)).thenReturn(CompletableFuture.failedFuture(new RuntimeException("Kafka down")));

        assertThatCode(() -> producer.publish(summary)).doesNotThrowAnyException();
    }

    @Test
    void neverThrowsWhenSendThrows() {
        when(kafkaTemplate.send(TOPIC, summary)).thenThrow(new RuntimeException("metadata timeout"));

        assertThatCode(() -> producer.publish(summary)).doesNotThrowAnyException();
    }
}
