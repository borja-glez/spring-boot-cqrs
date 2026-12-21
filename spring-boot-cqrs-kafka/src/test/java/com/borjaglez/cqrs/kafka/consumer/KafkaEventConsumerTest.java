package com.borjaglez.cqrs.kafka.consumer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.borjaglez.cqrs.command.registry.CommandHandlerRegistry;
import com.borjaglez.cqrs.context.MessageContext;
import com.borjaglez.cqrs.discovery.BeanPostProcessorHandlerDiscoverer;
import com.borjaglez.cqrs.event.annotation.EventHandler;
import com.borjaglez.cqrs.event.annotation.HandleEvent;
import com.borjaglez.cqrs.event.registry.EventHandlerRegistry;
import com.borjaglez.cqrs.kafka.fixtures.RecordingMiddleware;
import com.borjaglez.cqrs.kafka.fixtures.TestEvent;
import com.borjaglez.cqrs.kafka.infrastructure.KafkaMessageHeaders;
import com.borjaglez.cqrs.middleware.BusMiddleware;
import com.borjaglez.cqrs.middleware.DispatchPhase;
import com.borjaglez.cqrs.naming.DefaultMessageNamingStrategy;
import com.borjaglez.cqrs.query.registry.QueryHandlerRegistry;
import com.borjaglez.cqrs.serialization.MessageSerializer;

class KafkaEventConsumerTest {

  private EventHandlerRegistry registry;
  private MessageSerializer serializer;
  private KafkaEventConsumer consumer;

  @BeforeEach
  void setUp() {
    registry = mock(EventHandlerRegistry.class);
    serializer = mock(MessageSerializer.class);
    consumer = new KafkaEventConsumer(registry, Collections.emptyList(), serializer);
  }

  @Test
  void shouldIgnoreAnEventTypeThatOnlyAnotherServiceKnows() {
    ConsumerRecord<String, byte[]> record =
        new ConsumerRecord<>("cqrs.events", 0, 0L, "key", "payload".getBytes(UTF_8));
    record
        .headers()
        .add(
            new RecordHeader(
                KafkaMessageHeaders.PAYLOAD_TYPE, "com.example.Missing".getBytes(UTF_8)));

    consumer.consume(record);

    verifyNoInteractions(serializer, registry);
  }

  @Test
  void shouldHandleEvent() {
    TestEvent event = new TestEvent("value");
    ConsumerRecord<String, byte[]> record = recordFor();
    when(serializer.deserialize(record.value(), TestEvent.class)).thenReturn(event);

    consumer.consume(record);

    verify(registry).handleRemote(event);
  }

  @Test
  void dispatchesConsumedEventsOnlyToRemoteHandlers() {
    EventHandlerRegistry handlers = new EventHandlerRegistry();
    TestProjector projector = new TestProjector();
    new BeanPostProcessorHandlerDiscoverer(
            new CommandHandlerRegistry(),
            handlers,
            new QueryHandlerRegistry(),
            new DefaultMessageNamingStrategy("test"))
        .discover(projector, "projector");
    TestEvent event = new TestEvent("value");
    ConsumerRecord<String, byte[]> record = recordFor();
    when(serializer.deserialize(record.value(), TestEvent.class)).thenReturn(event);

    new KafkaEventConsumer(handlers, List.of(), serializer).consume(record);

    assertThat(projector.remote).containsExactly(event);
    assertThat(projector.local).isEmpty();

    handlers.handle(event);
    assertThat(projector.local).containsExactly(event);
  }

  @EventHandler
  static class TestProjector {
    final List<TestEvent> local = new ArrayList<>();
    final List<TestEvent> remote = new ArrayList<>();

    @HandleEvent(remote = false)
    public void onLocal(TestEvent event) {
      local.add(event);
    }

    @HandleEvent
    public void onRemote(TestEvent event) {
      remote.add(event);
    }
  }

  @Test
  void shouldRethrowFailures() {
    TestEvent event = new TestEvent("value");
    ConsumerRecord<String, byte[]> record = recordFor();
    when(serializer.deserialize(record.value(), TestEvent.class)).thenReturn(event);
    org.mockito.Mockito.doThrow(new RuntimeException("boom")).when(registry).handleRemote(event);

    assertThatThrownBy(() -> consumer.consume(record)).hasMessage("boom");
  }

  @Test
  void shouldWrapCheckedFailures() {
    TestEvent event = new TestEvent("value");
    ConsumerRecord<String, byte[]> record = recordFor();
    when(serializer.deserialize(record.value(), TestEvent.class)).thenReturn(event);
    BusMiddleware failingMiddleware =
        (message, chain) -> {
          throw new Exception("boom");
        };
    consumer = new KafkaEventConsumer(registry, List.of(failingMiddleware), serializer);

    assertThatThrownBy(() -> consumer.consume(record))
        .isInstanceOf(RuntimeException.class)
        .hasCauseInstanceOf(Exception.class)
        .rootCause()
        .hasMessage("boom");
  }

  @Test
  void shouldReportAPayloadThatCannotBeDeserializedAsUnprocessable() {
    ConsumerRecord<String, byte[]> record = recordFor();
    IllegalArgumentException cause = new IllegalArgumentException("bad json");
    when(serializer.deserialize(record.value(), TestEvent.class)).thenThrow(cause);

    assertThatThrownBy(() -> consumer.consume(record))
        .isInstanceOf(UnprocessableRecordException.class)
        .hasMessage("Cannot deserialize Kafka CQRS payload of type " + TestEvent.class.getName())
        .hasCause(cause);
    verifyNoInteractions(registry);
  }

  @Test
  void shouldReportARecordWithoutPayloadTypeAsUnprocessable() {
    ConsumerRecord<String, byte[]> record =
        new ConsumerRecord<>("cqrs.events", 0, 0L, "key", "payload".getBytes(UTF_8));

    assertThatThrownBy(() -> consumer.consume(record))
        .isInstanceOf(UnprocessableRecordException.class)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Missing Kafka CQRS payload type header");
  }

  @Test
  void shouldExposeContextFromHeaders() {
    java.util.concurrent.atomic.AtomicReference<String> observed =
        new java.util.concurrent.atomic.AtomicReference<>();
    BusMiddleware middleware =
        (msg, chain) -> {
          observed.set(MessageContext.current().correlationId());
          return chain.proceed(msg);
        };
    consumer = new KafkaEventConsumer(registry, List.of(middleware), serializer, "cqrs.context.");

    TestEvent event = new TestEvent("value");
    ConsumerRecord<String, byte[]> record = recordFor();
    record.headers().add(new RecordHeader("cqrs.context.correlationId", "cid-ev".getBytes(UTF_8)));
    when(serializer.deserialize(record.value(), TestEvent.class)).thenReturn(event);

    consumer.consume(record);

    org.assertj.core.api.Assertions.assertThat(observed.get()).isEqualTo("cid-ev");
  }

  private ConsumerRecord<String, byte[]> recordFor() {
    ConsumerRecord<String, byte[]> record =
        new ConsumerRecord<>("cqrs.events", 0, 0L, "key", "payload".getBytes(UTF_8));
    record
        .headers()
        .add(
            new RecordHeader(
                KafkaMessageHeaders.PAYLOAD_TYPE, TestEvent.class.getName().getBytes(UTF_8)));
    return record;
  }

  @Test
  void runsOnlyMiddlewaresDeclaringTheInboundPhase() {
    List<String> calls = new ArrayList<>();
    KafkaEventConsumer inbound = new KafkaEventConsumer(registry, phased(calls), serializer);
    TestEvent event = new TestEvent("value");
    ConsumerRecord<String, byte[]> record = recordFor();
    when(serializer.deserialize(record.value(), TestEvent.class)).thenReturn(event);

    inbound.consume(record);

    assertThat(calls).containsExactly("inbound");
    verify(registry).handleRemote(event);
  }

  private static List<BusMiddleware> phased(List<String> calls) {
    return List.of(
        new RecordingMiddleware(calls, "inbound", DispatchPhase.INBOUND),
        new RecordingMiddleware(calls, "outbound", DispatchPhase.OUTBOUND),
        new RecordingMiddleware(calls, "local", DispatchPhase.LOCAL));
  }

  @Test
  void handlesAnEventWhoseProducerClassIsUnknownHereByItsMessageName() {
    TestEvent event = new TestEvent("value");
    ConsumerRecord<String, byte[]> record =
        record("com.example.producer.RenamedEvent", "svc.1.event.mod.renamed");
    when(registry.findMessageClass("svc.1.event.mod.renamed"))
        .thenReturn(Optional.<Class<?>>of(TestEvent.class));
    when(serializer.deserialize(record.value(), TestEvent.class)).thenReturn(event);

    consumer.consume(record);

    verify(registry).handleRemote(event);
  }

  @Test
  void fallsBackToThePayloadTypeWhenTheNameIsUnknown() {
    TestEvent event = new TestEvent("value");
    ConsumerRecord<String, byte[]> record =
        record(TestEvent.class.getName(), "svc.1.event.mod.unknown");
    when(serializer.deserialize(record.value(), TestEvent.class)).thenReturn(event);

    consumer.consume(record);

    verify(registry).handleRemote(event);
  }

  @Test
  void resolvesByNameWithoutPayloadTypeHeader() {
    TestEvent event = new TestEvent("value");
    ConsumerRecord<String, byte[]> record = record(null, "svc.1.event.mod.renamed");
    when(registry.findMessageClass("svc.1.event.mod.renamed"))
        .thenReturn(Optional.<Class<?>>of(TestEvent.class));
    when(serializer.deserialize(record.value(), TestEvent.class)).thenReturn(event);

    consumer.consume(record);

    verify(registry).handleRemote(event);
  }

  private ConsumerRecord<String, byte[]> record(String payloadType, String messageName) {
    ConsumerRecord<String, byte[]> record =
        new ConsumerRecord<>("cqrs.events", 0, 0L, "key", "payload".getBytes(UTF_8));
    if (payloadType != null) {
      record
          .headers()
          .add(new RecordHeader(KafkaMessageHeaders.PAYLOAD_TYPE, payloadType.getBytes(UTF_8)));
    }
    record
        .headers()
        .add(new RecordHeader(KafkaMessageHeaders.MESSAGE_NAME, messageName.getBytes(UTF_8)));
    return record;
  }
}
