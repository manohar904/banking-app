package com.bank.common.events;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.common.header.Headers;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Carries a request's trace from the moment an event is recorded to the moment the outbox sends it,
 * which can be seconds later and on another thread. The trace's W3C traceparent is stored with the
 * event, and the send becomes a span of that same trace, so Tempo shows the event as part of the
 * request that caused it, and so does whatever reads it from Kafka.
 */
@Component
public class EventTracing {

    static final String TRACEPARENT = "traceparent";
    static final String SEND_SPAN = "bank.events send";

    private final Tracer tracer;
    private final Propagator propagator;

    public EventTracing(ObjectProvider<Tracer> tracer, ObjectProvider<Propagator> propagator) {
        // Without tracing (it can be switched off), events are simply sent without a trace.
        this.tracer = tracer.getIfAvailable(() -> Tracer.NOOP);
        this.propagator = propagator.getIfAvailable(() -> Propagator.NOOP);
    }

    /** The traceparent of the request being handled now, or null outside one (background jobs). */
    String currentTraceparent() {
        Span current = tracer.currentSpan();
        if (current == null || current.isNoop()) {
            return null;
        }
        Map<String, String> headers = new HashMap<>();
        propagator.inject(current.context(), headers, Map::put);
        return headers.get(TRACEPARENT);
    }

    /**
     * Starts the span for sending one event, inside the trace it was recorded in, and writes that
     * span's traceparent into the Kafka headers. Returns null for an event recorded outside a trace.
     */
    Span startSend(String traceparent, String topic, Headers kafkaHeaders) {
        if (traceparent == null) {
            return null;
        }
        Span span = propagator.extract(Map.of(TRACEPARENT, traceparent), Map::get)
                .name(SEND_SPAN)
                .kind(Span.Kind.PRODUCER)
                .tag("messaging.system", "kafka")
                .tag("messaging.destination.name", topic)
                .start();
        propagator.inject(span.context(), kafkaHeaders,
                (headers, key, value) -> headers.add(key, value.getBytes(StandardCharsets.UTF_8)));
        return span;
    }
}
