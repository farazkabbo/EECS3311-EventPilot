package com.eventpilot.eval;

import com.fasterxml.jackson.databind.JsonNode;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporterBuilder;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collection;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * OTLP/HTTP trace export for one Input, configured from the {@code otlp} object the KUMA runner sends
 * with that Input (endpoint, protocol, and the per-step bearer token). Adapted from the course
 * template's EvalTrace: every export result is kept so {@link #requireDelivered()} reports the REAL
 * outcome. The token is only handed to the exporter - it is never logged or sent to the model.
 */
public final class OtlpInputTrace implements InputTrace {

    static final String SERVICE_VERSION = "0.3.0";

    private final CheckedExporter exporter;
    private final SdkTracerProvider provider;

    OtlpInputTrace(SpanExporter delegate) {
        this.exporter = new CheckedExporter(delegate);
        this.provider = SdkTracerProvider.builder()
                .setResource(Resource.getDefault().merge(Resource.create(Attributes.of(
                        AttributeKey.stringKey("service.name"), "eventpilot",
                        AttributeKey.stringKey("service.version"), SERVICE_VERSION))))
                .addSpanProcessor(SimpleSpanProcessor.create(exporter))
                .build();
    }

    /** Builds the exporter from the Input's settings; throws {@link IllegalArgumentException} if they are unusable. */
    public static OtlpInputTrace fromSettings(JsonNode settings) {
        String endpoint = settings.path("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT").asText("");
        String protocol = settings.path("OTEL_EXPORTER_OTLP_TRACES_PROTOCOL").asText("http/protobuf");
        String headers = settings.path("OTEL_EXPORTER_OTLP_TRACES_HEADERS").asText("");
        if (endpoint.isBlank()) {
            throw new IllegalArgumentException("no OTLP traces endpoint in the Input settings");
        }
        if (!protocol.equals("http/protobuf")) {
            throw new IllegalArgumentException("unsupported OTLP protocol " + protocol);
        }
        OtlpHttpSpanExporterBuilder builder = OtlpHttpSpanExporter.builder()
                .setEndpoint(endpoint)
                .setTimeout(Duration.ofSeconds(3));
        for (String pair : headers.split(",")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                builder.addHeader(decode(pair.substring(0, eq)).trim(), decode(pair.substring(eq + 1)).trim());
            }
        }
        return new OtlpInputTrace(builder.build());
    }

    private static String decode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    @Override
    public Tracer tracer() {
        return provider.get("com.eventpilot.eval", SERVICE_VERSION);
    }

    @Override
    public void requireDelivered() {
        boolean flushed = provider.forceFlush().join(4, TimeUnit.SECONDS).isSuccess();
        boolean delivered = !exporter.exports.isEmpty()
                && CompletableResultCode.ofAll(exporter.exports).join(4, TimeUnit.SECONDS).isSuccess();
        if (!flushed || !delivered) {
            throw new IllegalStateException("Trace export failed");
        }
    }

    @Override
    public void close() {
        provider.close();
    }

    /** Remembers every export result so delivery can be verified, not assumed. */
    private static final class CheckedExporter implements SpanExporter {
        private final SpanExporter delegate;
        private final Collection<CompletableResultCode> exports = new ConcurrentLinkedQueue<>();

        CheckedExporter(SpanExporter delegate) {
            this.delegate = delegate;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            CompletableResultCode result = delegate.export(spans);
            exports.add(result);
            return result;
        }

        @Override
        public CompletableResultCode flush() {
            return delegate.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            return delegate.shutdown();
        }
    }
}
