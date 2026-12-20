package com.citypulse.dataingestion.messaging;

import com.citypulse.events.avro.IngestionRunSummary;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class RunSummaryProducer {

    private static final long SEND_TIMEOUT_SECONDS = 8;

    private final KafkaTemplate<String, IngestionRunSummary> kafkaTemplate;
    private final String topic;

    public RunSummaryProducer(KafkaTemplate<String, IngestionRunSummary> kafkaTemplate, @Value("${app.kafka.topic.ingestion-runs}") String topic) {
        this.kafkaTemplate = kafkaTemplate;
        this.topic = topic;
    }

    // Never throws: it runs in the ingestion's finally and must not hide the run's own outcome.
    public void publish(IngestionRunSummary summary) {
        try {
            kafkaTemplate.send(topic, summary).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            log.info("Published ingestion run summary status={} to topic {}", summary.getStatus(), topic);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            log.error("Interrupted while publishing ingestion run summary to topic {}", topic, exception);
        } catch (Exception exception) {
            log.error("Failed to publish ingestion run summary to topic {}", topic, exception);
        }
    }
}
