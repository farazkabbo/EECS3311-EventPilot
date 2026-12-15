package com.eventpilot.eval;

import io.opentelemetry.api.trace.Tracer;

/** The trace pipeline owned by ONE evaluation Input (fresh export settings arrive with every Input). */
public interface InputTrace extends AutoCloseable {

    Tracer tracer();

    /** Flushes and checks that every span batch was accepted by the receiver; throws if not. */
    void requireDelivered();

    @Override
    void close();
}
