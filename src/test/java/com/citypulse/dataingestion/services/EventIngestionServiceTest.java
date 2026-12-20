package com.citypulse.dataingestion.services;

import com.citypulse.dataingestion.domain.Event;
import com.citypulse.dataingestion.dto.ParisApiResponse;
import com.citypulse.dataingestion.dto.ParisEventDto;
import com.citypulse.dataingestion.dto.ParisEventRequest;
import com.citypulse.dataingestion.exception.EventMappingException;
import com.citypulse.dataingestion.exception.ParisApiException;
import com.citypulse.dataingestion.mapping.ParisEventMapper;
import com.citypulse.dataingestion.messaging.EventProducer;
import com.citypulse.dataingestion.messaging.RunSummaryProducer;
import com.citypulse.events.avro.IngestionRunSummary;
import com.citypulse.dataingestion.validation.EventValidator;
import com.citypulse.dataingestion.validation.ValidationError;
import com.citypulse.dataingestion.validation.ValidationResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class EventIngestionServiceTest {

    @Mock
    private ParisEventClient client;

    @Mock
    private EventValidator validator;

    @Mock
    private ParisEventMapper mapper;

    @Mock
    private EventProducer producer;

    @Mock
    private RunSummaryProducer runSummaryProducer;

    @InjectMocks
    private EventIngestionService service;

    @BeforeEach
    void completeKafkaPublications() {
        lenient().when(producer.publish(any())).thenReturn(CompletableFuture.completedFuture(null));
    }

    @Test
    void shouldFetchValidateAndMapEvents() {
        ParisEventDto dto = mock(ParisEventDto.class);
        Event event = mock(Event.class);

        when(client.fetchEvents(any()))
                .thenReturn(new ParisApiResponse(1, List.of(dto)));

        when(validator.validate(dto))
                .thenReturn(ValidationResult.validResult());

        when(mapper.map(dto)).thenReturn(event);

        service.ingest();

        verify(client).fetchEvents(any());
        verify(validator).validate(dto);
        verify(mapper).map(dto);
        verify(producer).publish(event);
    }

    @Test
    void shouldSkipInvalidEvents() {
        ParisEventDto dto = mock(ParisEventDto.class);

        when(dto.id()).thenReturn("invalid-event");

        when(client.fetchEvents(any()))
                .thenReturn(new ParisApiResponse(1, List.of(dto)));

        when(validator.validate(dto))
                .thenReturn(ValidationResult.invalidResult(List.of(
                        new ValidationError(
                                "title",
                                "Event title is required"
                        )
                )));

        service.ingest();

        verify(validator).validate(dto);
        verifyNoInteractions(mapper);
    }

    @Test
    void skipsEventWhenMappingFails() {
        ParisEventDto first = mock(ParisEventDto.class);
        ParisEventDto bad = mock(ParisEventDto.class);
        ParisEventDto third = mock(ParisEventDto.class);
        Event event = mock(Event.class);

        when(client.fetchEvents(any())).thenReturn(new ParisApiResponse(3, List.of(first, bad, third)));
        when(validator.validate(any())).thenReturn(ValidationResult.validResult());
        when(mapper.map(bad)).thenThrow(new EventMappingException("bad dates"));
        when(mapper.map(first)).thenReturn(event);
        when(mapper.map(third)).thenReturn(event);

        service.ingest();

        verify(producer, times(2)).publish(event);
    }

    @Test
    void shouldFetchAllPages() {
        List<ParisEventDto> firstPage = createEvents(100);
        List<ParisEventDto> secondPage = createEvents(20);

        when(client.fetchEvents(any()))
                .thenReturn(
                        new ParisApiResponse(120, firstPage),
                        new ParisApiResponse(120, secondPage)
                );

        when(validator.validate(any()))
                .thenReturn(ValidationResult.validResult());

        when(mapper.map(any()))
                .thenReturn(mock(Event.class));

        service.ingest();

        ArgumentCaptor<ParisEventRequest> captor =
                ArgumentCaptor.forClass(ParisEventRequest.class);

        verify(client, times(2)).fetchEvents(captor.capture());
        verify(validator, times(120)).validate(any());
        verify(mapper, times(120)).map(any());
        verify(producer, times(120)).publish(any());

        assertThat(captor.getAllValues())
                .extracting(ParisEventRequest::offset)
                .containsExactly(0, 100);
    }

    @Test
    void shouldStopWhenApiReturnsEmptyPage() {
        when(client.fetchEvents(any()))
                .thenReturn(new ParisApiResponse(100, List.of()));

        service.ingest();

        verify(client).fetchEvents(any());
        verifyNoInteractions(validator, mapper);
    }

    @Test
    void shouldFailTheRunWhenKafkaDeliveryFails() {
        ParisEventDto dto = mock(ParisEventDto.class);
        Event event = mock(Event.class);
        CompletableFuture failed = CompletableFuture.failedFuture(new RuntimeException("Kafka unavailable"));

        when(client.fetchEvents(any())).thenReturn(new ParisApiResponse(1, List.of(dto)));
        when(validator.validate(dto)).thenReturn(ValidationResult.validResult());
        when(mapper.map(dto)).thenReturn(event);
        when(producer.publish(event)).thenReturn(failed);

        org.assertj.core.api.Assertions.assertThatThrownBy(service::ingest)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Kafka delivery failed during event ingestion")
                .hasRootCauseMessage("Kafka unavailable");
    }

    @Test
    void publishesSummaryOnSuccess() {
        ParisEventDto valid = mock(ParisEventDto.class);
        ParisEventDto invalid = mock(ParisEventDto.class);
        ParisEventDto unmappable = mock(ParisEventDto.class);

        when(client.fetchEvents(any())).thenReturn(new ParisApiResponse(3, List.of(valid, invalid, unmappable)));
        when(validator.validate(any())).thenReturn(ValidationResult.validResult());
        when(validator.validate(invalid)).thenReturn(ValidationResult.invalidResult(List.of(new ValidationError("title", "required"))));
        when(mapper.map(valid)).thenReturn(mock(Event.class));
        when(mapper.map(unmappable)).thenThrow(new EventMappingException("bad dates"));

        service.ingest();

        IngestionRunSummary summary = captureSummary();
        assertThat(summary.getStatus()).isEqualTo("SUCCESS");
        assertThat(summary.getFetched()).isEqualTo(3);
        assertThat(summary.getPublished()).isEqualTo(1);
        assertThat(summary.getSkipped()).isEqualTo(2);
        assertThat(summary.getFailed()).isZero();
        assertThat(summary.getError()).isNull();
        assertThat(summary.getFinishedAt()).isAfterOrEqualTo(summary.getStartedAt());
    }

    @Test
    void publishesFailedSummaryWhenRunThrows() {
        ParisEventDto ok = mock(ParisEventDto.class);
        ParisEventDto lost = mock(ParisEventDto.class);
        Event okEvent = mock(Event.class);
        Event lostEvent = mock(Event.class);

        when(client.fetchEvents(any())).thenReturn(new ParisApiResponse(2, List.of(ok, lost)));
        when(validator.validate(any())).thenReturn(ValidationResult.validResult());
        when(mapper.map(ok)).thenReturn(okEvent);
        when(mapper.map(lost)).thenReturn(lostEvent);
        when(producer.publish(lostEvent)).thenReturn((CompletableFuture) CompletableFuture.failedFuture(new RuntimeException("Kafka unavailable")));

        org.assertj.core.api.Assertions.assertThatThrownBy(service::ingest)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Kafka delivery failed during event ingestion");

        IngestionRunSummary summary = captureSummary();
        assertThat(summary.getStatus()).isEqualTo("FAILED");
        assertThat(summary.getFetched()).isEqualTo(2);
        assertThat(summary.getPublished()).isEqualTo(1);
        assertThat(summary.getFailed()).isEqualTo(1);
        assertThat(summary.getError()).contains("Kafka delivery failed during event ingestion");
    }

    @Test
    void publishesFailedSummaryWhenFetchThrows() {
        ParisApiException failure = new ParisApiException("Paris API down");
        when(client.fetchEvents(any())).thenThrow(failure);

        org.assertj.core.api.Assertions.assertThatThrownBy(service::ingest).isSameAs(failure);

        IngestionRunSummary summary = captureSummary();
        assertThat(summary.getStatus()).isEqualTo("FAILED");
        assertThat(summary.getFetched()).isZero();
        assertThat(summary.getError()).contains("Paris API down");
    }

    private IngestionRunSummary captureSummary() {
        ArgumentCaptor<IngestionRunSummary> captor = ArgumentCaptor.forClass(IngestionRunSummary.class);
        verify(runSummaryProducer).publish(captor.capture());
        return captor.getValue();
    }

    private List<ParisEventDto> createEvents(int count) {
        return java.util.stream.IntStream.range(0, count)
                .mapToObj(index -> mock(ParisEventDto.class))
                .toList();
    }
}
