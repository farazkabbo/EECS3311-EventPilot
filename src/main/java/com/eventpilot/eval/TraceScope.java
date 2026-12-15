package com.eventpilot.eval;

import io.opentelemetry.api.trace.Tracer;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Which Input's tracer is active right now. The session handles one Input at a time, so the
 * model and tool recorders just ask this holder; between Inputs it is empty and nothing is recorded.
 */
public final class TraceScope {

    private final AtomicReference<Tracer> current = new AtomicReference<>();

    public Tracer current() {
        return current.get();
    }

    void set(Tracer tracer) {
        current.set(tracer);
    }

    void clear() {
        current.set(null);
    }
}
