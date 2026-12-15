package com.eventpilot.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.eventpilot.agent.llm.ChatMessage;
import com.eventpilot.agent.llm.LLMException;
import com.eventpilot.agent.llm.LLMRequest;
import com.eventpilot.agent.llm.LLMResponse;
import com.eventpilot.agent.llm.MockLLMProvider;
import com.eventpilot.infra.Json;
import com.fasterxml.jackson.databind.JsonNode;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** BR-12: the model/tool evidence recorded for KUMA matches what actually ran. */
class TracingTest {

    private final InMemorySpanExporter memory = InMemorySpanExporter.create();
    private final SdkTracerProvider provider = SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(memory)).build();
    private final TraceScope scope = new TraceScope();

    @BeforeEach
    void activate() {
        scope.set(provider.get("test"));
    }

    @AfterEach
    void close() {
        provider.close();
    }

    private SpanData only() {
        List<SpanData> spans = memory.getFinishedSpanItems();
        assertEquals(1, spans.size(), spans.toString());
        return spans.get(0);
    }

    private static String attr(SpanData s, String key) {
        return s.getAttributes().get(AttributeKey.stringKey(key));
    }

    @Test
    void modelCallIsRecordedWithTheMessagesSentAndTheReply() throws LLMException {
        MockLLMProvider mock = new MockLLMProvider().then(new LLMResponse("", List.of(
                new ChatMessage.ToolCall("c1", "search_venues", "{\"city\":\"Toronto\"}")), "tool_use", 120, 30, "m"));
        TracingLLMProvider traced = new TracingLLMProvider(mock, scope);
        LLMRequest request = new LLMRequest("You plan events.", List.of(ChatMessage.user("Find a venue")),
                List.of(), LLMRequest.Tier.MAIN, 500);

        LLMResponse response = traced.chat(request);

        assertEquals("search_venues", response.toolCalls().get(0).name(), "the reply is passed through unchanged");
        SpanData s = only();
        assertEquals("chat", attr(s, "gen_ai.operation.name"));
        assertEquals("eventpilot.offline_planner", attr(s, "gen_ai.provider.name"), "the mock is labelled honestly");
        JsonNode in = Json.tree(attr(s, "gen_ai.input.messages"));
        assertEquals("system", in.get(0).get("role").asText());
        assertEquals("Find a venue", in.get(1).get("content").asText());
        JsonNode out = Json.tree(attr(s, "gen_ai.output.messages"));
        assertEquals("search_venues", out.get(0).get("tool_calls").get(0).get("function").get("name").asText());
        assertEquals(120L, s.getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens")));
        assertEquals(StatusCode.OK, s.getStatus().getStatusCode());
    }

    @Test
    void failedModelCallIsRecordedAsAnErrorWithoutAnInventedReply() {
        MockLLMProvider mock = new MockLLMProvider().thenFail(new LLMException("rate limited", true));
        TracingLLMProvider traced = new TracingLLMProvider(mock, scope);
        assertThrows(LLMException.class, () -> traced.chat(new LLMRequest("s", List.of(ChatMessage.user("u")),
                List.of(), LLMRequest.Tier.LIGHT, 10)));
        SpanData s = only();
        assertEquals(StatusCode.ERROR, s.getStatus().getStatusCode());
        assertNull(attr(s, "gen_ai.output.messages"));
    }

    @Test
    void toolExecutionIsRecordedWithActualArgumentsAndResult() {
        TracingToolInterceptor tools = new TracingToolInterceptor(scope);
        ChatMessage.ToolCall call = new ChatMessage.ToolCall("t1", "calculate_budget", "{\"limit\":8000}");
        ChatMessage.ToolResult r = tools.intercept(call,
                () -> new ChatMessage.ToolResult("t1", "calculate_budget", "{\"total\":7600}", false));
        assertEquals("{\"total\":7600}", r.content());
        SpanData s = only();
        assertEquals("execute_tool", attr(s, "gen_ai.operation.name"));
        assertEquals("calculate_budget", attr(s, "gen_ai.tool.name"));
        assertEquals("{\"limit\":8000}", attr(s, "gen_ai.tool.call.arguments"));
        assertEquals("{\"total\":7600}", attr(s, "gen_ai.tool.call.result"));
    }

    @Test
    void toolErrorResultMarksTheSpanAsError() {
        new TracingToolInterceptor(scope).intercept(new ChatMessage.ToolCall("t", "x", null),
                () -> new ChatMessage.ToolResult("t", "x", "{\"error\":\"bad\"}", true));
        SpanData s = only();
        assertEquals(StatusCode.ERROR, s.getStatus().getStatusCode());
        assertEquals("{}", attr(s, "gen_ai.tool.call.arguments"), "missing arguments are recorded as {}");
    }

    @Test
    void nothingIsRecordedOutsideAnInput() throws LLMException {
        scope.clear();
        new TracingToolInterceptor(scope).intercept(new ChatMessage.ToolCall("t", "x", "{}"),
                () -> new ChatMessage.ToolResult("t", "x", "{}", false));
        new TracingLLMProvider(new MockLLMProvider().then(LLMResponse.text("hi")), scope)
                .chat(new LLMRequest("s", List.of(ChatMessage.user("u")), List.of(), LLMRequest.Tier.MAIN, 10));
        assertTrue(memory.getFinishedSpanItems().isEmpty());
    }

    @Test
    void otlpSettingsAreValidated() {
        assertThrows(IllegalArgumentException.class, () -> OtlpInputTrace.fromSettings(Json.tree("{}")));
        assertThrows(IllegalArgumentException.class, () -> OtlpInputTrace.fromSettings(Json.tree(
                "{\"OTEL_EXPORTER_OTLP_TRACES_ENDPOINT\":\"http://127.0.0.1:1/v1/traces\","
                        + "\"OTEL_EXPORTER_OTLP_TRACES_PROTOCOL\":\"grpc\"}")));
    }

    @Test
    void exportToAnUnreachableReceiverIsReportedAsNotDelivered() {
        OtlpInputTrace trace = OtlpInputTrace.fromSettings(Json.tree(
                "{\"OTEL_EXPORTER_OTLP_TRACES_ENDPOINT\":\"http://127.0.0.1:1/v1/traces\","
                        + "\"OTEL_EXPORTER_OTLP_TRACES_PROTOCOL\":\"http/protobuf\","
                        + "\"OTEL_EXPORTER_OTLP_TRACES_HEADERS\":\"Authorization=Bearer%20test\"}"));
        trace.tracer().spanBuilder("x").startSpan().end();
        assertThrows(IllegalStateException.class, trace::requireDelivered);
        trace.close();
    }

    @Test
    void noSpansAtAllIsNotReportedAsDelivered() {
        OtlpInputTrace trace = OtlpInputTrace.fromSettings(Json.tree(
                "{\"OTEL_EXPORTER_OTLP_TRACES_ENDPOINT\":\"http://127.0.0.1:1/v1/traces\"}"));
        assertThrows(IllegalStateException.class, trace::requireDelivered);
        trace.close();
    }
}
