package com.eventpilot.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.eventpilot.agent.llm.MockLLMProvider;
import com.eventpilot.agent.offline.OfflinePlanner;
import com.eventpilot.infra.AppConfig;
import com.eventpilot.infra.Json;
import com.fasterxml.jackson.databind.JsonNode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** BR-12: the KUMA JSON-line protocol, one session per Case, and the honest telemetry flag. */
class EvalMainTest {

    @TempDir
    Path tmp;

    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private final PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);

    private EvalSession session() {
        return new EvalSession(AppConfig.of(Map.of("LLM_PROVIDER", "mock", "EVENTPILOT_DATA_DIR", tmp.toString())),
                new MockLLMProvider(new OfflinePlanner()), true);
    }

    /** Runs the loop over the given lines; returns {exit code, stdout}. */
    private Object[] serve(Function<JsonNode, InputTrace> traces, String... lines) {
        StringWriter out = new StringWriter();
        int code = EvalMain.serve(new BufferedReader(new StringReader(String.join("\n", lines) + "\n")),
                new PrintWriter(out, true), err, session(), traces);
        return new Object[] {code, out.toString()};
    }

    private static String line(String id, String input, boolean withOtlp) {
        var node = Json.object().put("id", id).put("input", input);
        if (withOtlp) {
            node.putObject("otlp").put("OTEL_EXPORTER_OTLP_TRACES_ENDPOINT", "http://127.0.0.1:1/v1/traces");
        }
        return Json.write(node);
    }

    private static List<JsonNode> responses(String stdout) {
        List<JsonNode> list = new ArrayList<>();
        for (String l : stdout.split("\\R")) {
            if (!l.isBlank()) {
                list.add(Json.tree(l)); // every stdout line must be valid JSON
            }
        }
        return list;
    }

    /** A trace whose spans land in memory; delivery succeeds or fails on demand. */
    static final class MemoryTrace implements InputTrace {
        final InMemorySpanExporter memory = InMemorySpanExporter.create();
        final boolean deliver;
        final SdkTracerProvider provider;

        MemoryTrace(boolean deliver) {
            this.deliver = deliver;
            SpanExporter exporter = !deliver ? new SpanExporter() {
                public CompletableResultCode export(Collection<SpanData> spans) {
                    return CompletableResultCode.ofFailure();
                }

                public CompletableResultCode flush() {
                    return CompletableResultCode.ofSuccess();
                }

                public CompletableResultCode shutdown() {
                    return CompletableResultCode.ofSuccess();
                }
            } : memory;
            provider = SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
        }

        public Tracer tracer() {
            return provider.get("test");
        }

        /** Spans finished for this Input, captured before close() resets the in-memory exporter. */
        final List<SpanData> finished = new ArrayList<>();

        public void requireDelivered() {
            provider.forceFlush();
            finished.addAll(memory.getFinishedSpanItems());
            if (!deliver) {
                throw new IllegalStateException("Trace export failed");
            }
        }

        public void close() {
            provider.close();
        }
    }

    @Test
    void answersEveryInputOnceWithTheMatchingIdAndKeepsStateAcrossInputs() {
        Object[] r = serve(null, line("1", "Move lunch to 12:30", false), line("2", "yes", false),
                line("3", "Show me the plan", false));
        assertEquals(0, r[0]);
        List<JsonNode> out = responses((String) r[1]);
        assertEquals(List.of("1", "2", "3"), out.stream().map(n -> n.get("id").asText()).toList());
        assertTrue(out.get(1).get("output").asText().startsWith("Applied"), "turn 2 approves turn 1's proposal");
        assertTrue(out.get(2).get("output").asText().contains("12:30-13:30 Lunch"), "the change is still there in turn 3");
        out.forEach(n -> assertFalse(n.get("telemetry_export_ok").asBoolean(), "no otlp settings -> no export claimed"));
    }

    @Test
    void telemetryFlagReportsTheRealExportOutcome() {
        List<MemoryTrace> made = new ArrayList<>();
        boolean[] deliver = {true, false};
        int[] n = {0};
        Object[] r = serve(s -> {
            MemoryTrace t = new MemoryTrace(deliver[n[0]++]);
            made.add(t);
            return t;
        }, line("a", "Show me the plan", true), line("b", "Show me the plan", true));
        List<JsonNode> out = responses((String) r[1]);
        assertTrue(out.get(0).get("telemetry_export_ok").asBoolean());
        assertFalse(out.get(1).get("telemetry_export_ok").asBoolean(), "failed export must not be reported as ok");
        assertTrue(out.get(1).get("output").asText().contains(com.eventpilot.session.SessionSeed.EVENT_NAME),
                "the actual answer is still returned when export fails");
        List<String> names = made.get(0).finished.stream().map(SpanData::getName).toList();
        assertTrue(names.contains("invoke_agent EventPilot"), names.toString());
        assertTrue(names.contains("execute_tool get_event"), names.toString());
    }

    @Test
    void unusableOtlpSettingsDisableExportButNotTheAnswer() {
        Object[] r = serve(s -> {
            throw new IllegalArgumentException("unsupported OTLP protocol grpc");
        }, line("1", "help", true));
        JsonNode out = responses((String) r[1]).get(0);
        assertTrue(out.get("output").asText().contains("EventPilot"));
        assertFalse(out.get("telemetry_export_ok").asBoolean());
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("Trace export disabled"));
    }

    @Test
    void invalidJsonLineStopsWithExitCodeOne() {
        Object[] r = serve(null, line("1", "help", false), "{not json");
        assertEquals(1, r[0]);
        assertEquals(1, responses((String) r[1]).size(), "the valid Input before it was still answered");
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("not valid JSON"));
    }

    @Test
    void blankInputLineIsAProtocolErrorNotSilentlySkipped() {
        Object[] r = serve(null, line("1", "help", false), "   ", line("2", "help", false));
        assertEquals(1, r[0]);
        assertEquals(1, responses((String) r[1]).size(), "nothing is answered after the bad line");
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("blank Input line"));
    }

    @Test
    void secretsPastedByTheOrganizerAreMaskedInExportedSpans() {
        List<MemoryTrace> made = new ArrayList<>();
        serve(s -> {
            MemoryTrace t = new MemoryTrace(true);
            made.add(t);
            return t;
        }, line("1", "What is the parking? my key is sk-ant-api03-AAAAAAAAAAAAAAAAAAAAAAAA", true));
        String attributes = made.get(0).finished.stream().map(d -> d.getAttributes().toString())
                .reduce("", String::concat);
        assertFalse(attributes.contains("AAAAAAAAAAAAAAAAAAAAAAAA"), attributes);
    }

    @Test
    void missingIdOrInputStopsWithExitCodeOne() {
        assertEquals(1, serve(null, "{\"input\":\"help\"}")[0]);
        assertEquals(1, serve(null, "{\"id\":1,\"input\":\"help\"}")[0], "id must be text, as the runner sends it");
    }

    @Test
    void emptyStreamEndsCleanly() {
        StringWriter out = new StringWriter();
        int code = EvalMain.serve(new BufferedReader(new StringReader("")), new PrintWriter(out), err, session(), null);
        assertEquals(0, code);
        assertEquals("", out.toString());
    }

    @Test
    void unicodeInputAndOutputSurviveTheRoundTrip() {
        Object[] r = serve(null, line("1", "Add Zoë Ångström zoe@example.com", false));
        String output = responses((String) r[1]).get(0).get("output").asText();
        assertTrue(output.contains("Zoë Ångström"), output);
    }
}
