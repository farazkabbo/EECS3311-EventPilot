package com.eventpilot.eval;

import com.eventpilot.agent.llm.ChatMessage;
import com.eventpilot.agent.tools.ToolInterceptor;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import java.util.function.Supplier;

/**
 * Records every executed tool - the LLM's tools (venue search, budget calculator, conflict check...)
 * and the assistant's own actions (apply_plan_changes, add_attendee, send_invitations...) - as an
 * {@code execute_tool} span with the ACTUAL arguments and result. The span surrounds the real
 * execution; nothing is recorded for a tool that did not run.
 */
public final class TracingToolInterceptor implements ToolInterceptor {

    private final TraceScope scope;

    public TracingToolInterceptor(TraceScope scope) {
        this.scope = scope;
    }

    @Override
    public ChatMessage.ToolResult intercept(ChatMessage.ToolCall call, Supplier<ChatMessage.ToolResult> execution) {
        Tracer tracer = scope.current();
        if (tracer == null) {
            return execution.get();
        }
        Span span = tracer.spanBuilder("execute_tool " + call.name()).startSpan();
        span.setAttribute("gen_ai.operation.name", "execute_tool");
        span.setAttribute("gen_ai.tool.name", call.name());
        span.setAttribute("gen_ai.tool.type", "function");
        span.setAttribute("gen_ai.tool.call.id", SecretRedactor.redact(call.id()));
        span.setAttribute("gen_ai.tool.call.arguments", call.argumentsJson() == null ? "{}" : SecretRedactor.redact(call.argumentsJson()));
        try (Scope ignored = span.makeCurrent()) {
            ChatMessage.ToolResult result = execution.get();
            span.setAttribute("gen_ai.tool.call.result", SecretRedactor.redact(result.content()));
            span.setStatus(result.isError() ? StatusCode.ERROR : StatusCode.OK);
            return result;
        } catch (RuntimeException e) {
            span.setStatus(StatusCode.ERROR, e.getClass().getSimpleName());
            throw e;
        } finally {
            span.end();
        }
    }
}
