package com.citypulse.dataingestion.services;

import com.citypulse.dataingestion.domain.Event;
import com.citypulse.dataingestion.dto.ParisApiResponse;
import com.citypulse.dataingestion.dto.ParisEventDto;
import com.citypulse.dataingestion.dto.ParisEventRequest;
import com.citypulse.dataingestion.exception.EventMappingException;
import com.citypulse.dataingestion.mapping.ParisEventMapper;
import com.citypulse.dataingestion.messaging.EventProducer;
import com.citypulse.dataingestion.messaging.RunSummaryProducer;
import com.citypulse.dataingestion.validation.EventValidator;
import com.citypulse.dataingestion.validation.ValidationResult;
import com.citypulse.events.avro.IngestionRunSummary;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

@Slf4j
@Service
public class EventIngestionService {

    private static final int PAGE_SIZE = 100;

    private final ParisEventClient client;
    private final EventValidator validator;
    private final ParisEventMapper mapper;
    private final EventProducer eventProducer;
    private final RunSummaryProducer runSummaryProducer;

    public EventIngestionService(ParisEventClient client, EventValidator validator, ParisEventMapper mapper, EventProducer eventProducer, RunSummaryProducer runSummaryProducer) {
        this.client = client;
        this.validator = validator;
        this.mapper = mapper;
        this.eventProducer = eventProducer;
        this.runSummaryProducer = runSummaryProducer;
    }

    public void ingest() {
        Instant startedAt = Instant.now();
        int fetched = 0, published = 0, skipped = 0, failed = 0;
        String error = null;
        try {
            ParisEventRequest request = ParisEventRequest.firstPage(PAGE_SIZE);
            int totalCount = 0;
            while (true) {
                ParisApiResponse response = client.fetchEvents(request);

                List<ParisEventDto> events = response.results() == null ? List.of() : response.results();
                List<CompletableFuture<?>> publications = new ArrayList<>(events.size());
                fetched += events.size();

                for (ParisEventDto dto : events) {
                    Optional<CompletableFuture<?>> publication = processEvent(dto);
                    if (publication.isPresent()) {
                        publications.add(publication.get());
                    } else {
                        skipped++;
                    }
                }
                try {
                    awaitPublications(publications);
                } finally {
                    // allOf waits for every future, so each one is done here
                    int pageFailed = (int) publications.stream().filter(CompletableFuture::isCompletedExceptionally).count();
                    failed += pageFailed;
                    published += publications.size() - pageFailed;
                }

                totalCount = Math.toIntExact(response.totalCount());
                int processedCount = request.offset() + events.size();

                if (events.isEmpty() || processedCount >= response.totalCount()) {
                    break;
                }

                request = request.nextPage();
            }
            log.info("Processed {} events out of {}", published, totalCount);
        } catch (Throwable throwable) {
            error = throwable.toString();
            throw throwable;
        } finally {
            runSummaryProducer.publish(new IngestionRunSummary(startedAt, Instant.now(), error == null ? "SUCCESS" : "FAILED",
                    fetched, published, skipped, failed, error));
        }
    }

    private Optional<CompletableFuture<?>> processEvent(ParisEventDto dto) {
        ValidationResult validation = validator.validate(dto);

        if (!validation.valid()) {
            log.warn("Skipping invalid event {}: {}", dto != null ? dto.id() : null, validation.errors());
            return Optional.empty();
        }

        Event event;
        try {
            event = mapper.map(dto);
        } catch (EventMappingException e) {
            log.warn("Skipping unmappable event {}: {}", dto.id(), e.getMessage());
            return Optional.empty();
        }

        log.debug("Event {} ready for publication", event.id());

        return Optional.of(eventProducer.publish(event));
    }

    private void awaitPublications(List<CompletableFuture<?>> publications) {
        try {
            CompletableFuture.allOf(publications.toArray(CompletableFuture[]::new)).join();
        } catch (CompletionException exception) {
            throw new IllegalStateException("Kafka delivery failed during event ingestion", exception.getCause());
        }
    }
}
