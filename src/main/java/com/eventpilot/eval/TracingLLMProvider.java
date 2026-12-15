package com.eventpilot.eval;

import com.eventpilot.agent.llm.ChatMessage;
import com.eventpilot.agent.llm.LLMException;
import com.eventpilot.agent.llm.LLMProvider;
import com.eventpilot.agent.llm.LLMRequest;
import com.eventpilot.agent.llm.LLMResponse;
import com.eventpilot.infra.Json;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import java.util.List;

/**
 * Decorator around the real {@link LLMProvider} that records each actual model call as an
 * OpenTelemetry {@code chat} span with the messages sent and the reply received.
 *
 * <p>Why this exists: the course template relies on the official OpenAI Java SDK instrumentation,
 * but EventPilot calls Claude through the Anthropic Java SDK, which has no automatic OTel
 * instrumentation. The KUMA guide asks for a "missing-model supplement" around the actual call
 * in that case - this is it. Attribute names follow the OTel GenAI conventions the KUMA receiver
 * reads ({@code gen_ai.input.messages} / {@code gen_ai.output.messages}). Retries are visible as
 * separate spans because every attempt goes through {@link #chat(LLMRequest)}.
 */
public final class TracingLLMProvider implements LLMProvider {

    private final LLMProvider delegate;
    private final TraceScope scope;

    public TracingLLMProvider(LLMProvider delegate, TraceScope scope) {
        this.delegate = delegate;
        this.scope = scope;
    }

    @Override
    public String name() {
        return delegate.name();
    }

    @Override
    public String modelFor(LLMRequest.Tier tier) {
        return delegate.modelFor(tier);
    }

    @Override
    public LLMResponse chat(LLMRequest request) throws LLMException {
        Tracer tracer = scope.current();
        if (tracer == null) {
            return delegate.chat(request);
        }
        String model = delegate.modelFor(request.tier());
        Span span = tracer.spanBuilder("chat " + model).setSpanKind(SpanKind.CLIENT).startSpan();
        span.setAttribute("gen_ai.operation.name", "chat");
        span.setAttribute("gen_ai.provider.name", providerName());
        span.setAttribute("gen_ai.system", providerName());
        span.setAttribute("gen_ai.request.model", model);
        span.setAttribute("gen_ai.input.messages", SecretRedactor.redact(inputMessages(request)));
        try (Scope ignored = span.makeCurrent()) {
            LLMResponse response = delegate.chat(request);
            span.setAttribute("gen_ai.response.model", response.model() == null ? model : response.model());
            span.setAttribute("gen_ai.usage.input_tokens", response.inputTokens());
            span.setAttribute("gen_ai.usage.output_tokens", response.outputTokens());
            span.setAttribute("gen_ai.output.messages", SecretRedactor.redact(outputMessages(response)));
            span.setStatus(StatusCode.OK);
            return response;
        } catch (LLMException | RuntimeException e) {
            span.setStatus(StatusCode.ERROR, e.getClass().getSimpleName());
            throw e;
        } finally {
            span.end();
        }
    }

    private String providerName() {
        return switch (delegate.name()) {
            case "claude" -> "anthropic";
            case "ollama" -> "ollama";
            default -> "eventpilot.offline_planner"; // the deterministic mock, labelled honestly
        };
    }

    static String inputMessages(LLMRequest request) {
        ArrayNode messages = Json.array();
        if (request.system() != null && !request.system().isBlank()) {
            messages.addObject().put("role", "system").put("content", request.system());
        }
        for (ChatMessage m : request.messages()) {
            switch (m.role()) {
                case USER -> messages.addObject().put("role", "user").put("content", m.text());
                case ASSISTANT -> messages.add(assistant(m.text(), m.toolCalls()));
                case TOOL_RESULTS -> m.toolResults().forEach(r -> messages.addObject().put("role", "tool")
                        .put("tool_call_id", r.toolCallId()).put("name", r.name()).put("content", r.content()));
            }
        }
        return Json.write(messages);
    }

    static String outputMessages(LLMResponse response) {
        ArrayNode messages = Json.array();
        messages.add(assistant(response.text(), response.toolCalls()).put("finish_reason", response.stopReason()));
        return Json.write(messages);
    }

    private static ObjectNode assistant(String text, List<ChatMessage.ToolCall> calls) {
        ObjectNode node = Json.object().put("role", "assistant").put("content", text == null ? "" : text);
        if (!calls.isEmpty()) {
            ArrayNode toolCalls = node.putArray("tool_calls");
            for (ChatMessage.ToolCall c : calls) {
                toolCalls.addObject().put("id", c.id()).put("type", "function")
                        .putObject("function").put("name", c.name()).put("arguments", c.argumentsJson());
            }
        }
        return node;
    }
}
