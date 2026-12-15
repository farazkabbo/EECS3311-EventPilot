package com.eventpilot.agent.tools;

import com.eventpilot.agent.llm.ChatMessage;
import java.util.function.Supplier;

/**
 * Hook around every tool execution (and every agent action recorded as a tool).
 * The default does nothing; the evaluation session installs one that records an
 * OpenTelemetry {@code execute_tool} span with the actual arguments and result.
 * Keeping it an interface means the agent core never depends on tracing code.
 */
@FunctionalInterface
public interface ToolInterceptor {

    ToolInterceptor NONE = (call, execution) -> execution.get();

    /** Runs {@code execution} (the real tool) and returns its result unchanged. */
    ChatMessage.ToolResult intercept(ChatMessage.ToolCall call, Supplier<ChatMessage.ToolResult> execution);
}
