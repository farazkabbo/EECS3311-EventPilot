package com.eventpilot.eval;

import com.eventpilot.infra.AppConfig;
import com.eventpilot.infra.Json;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;

/**
 * KUMA evaluation entry point: {@code java -jar my-agent.jar --eval-session}.
 *
 * <p>Protocol (from the course template): the runner writes one UTF-8 JSON line per Input on stdin -
 * {@code {"id":"1","input":"...","otlp":{...}}} - and this class answers each with exactly one JSON
 * line on stdout - {@code {"id":"1","output":"...","telemetry_export_ok":true}} - with the same id,
 * flushed before the next Input is read. All Inputs of a Case go through the same {@link EvalSession}.
 * stdout is reserved for these lines: {@code System.out} is redirected to stderr for the whole run, so
 * no stray print can corrupt the protocol. Diagnostics go to stderr. At EOF the session ends with
 * exit code 0; a broken protocol line or closed pipe ends it with exit code 1.
 */
public final class EvalMain {

    private EvalMain() {
    }

    /** Runs the session on the process's stdin/stdout and exits. Called from {@code Main} for --eval-session. */
    public static void start(AppConfig config) {
        PrintStream protocol = System.out;
        System.setOut(System.err); // anything else that prints goes to stderr, never into the protocol
        int code;
        try {
            EvalSession session = new EvalSession(config);
            System.err.println("EventPilot eval session ready (AI: " + session.describeModel() + ")");
            code = serve(new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)),
                    new PrintWriter(new java.io.OutputStreamWriter(protocol, StandardCharsets.UTF_8), true),
                    System.err, session, OtlpInputTrace::fromSettings);
        } catch (RuntimeException e) {
            System.err.println("Evaluation session could not start: " + e.getMessage());
            code = 1;
        }
        System.exit(code);
    }

    /**
     * Reads Inputs until EOF and writes one response line per Input.
     *
     * @param traces builds the trace pipeline for one Input from its {@code otlp} settings
     * @return the process exit code
     */
    public static int serve(BufferedReader in, PrintWriter out, PrintStream err, EvalSession session,
                            Function<JsonNode, InputTrace> traces) {
        try {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) {
                    // every Input line must get exactly one response; a blank line has no id to answer
                    err.println("Evaluation failed: received a blank Input line (expected one JSON object per line).");
                    return 1;
                }
                JsonNode request;
                try {
                    request = Json.tree(line);
                } catch (IllegalArgumentException e) {
                    err.println("Evaluation failed: an Input line is not valid JSON.");
                    return 1;
                }
                if (!request.path("id").isTextual() || !request.path("input").isTextual()) {
                    err.println("Evaluation failed: an Input line needs text fields \"id\" and \"input\".");
                    return 1;
                }
                String id = request.get("id").asText();
                String answer;
                boolean exported = false;
                InputTrace trace = openTrace(request.path("otlp"), traces, err);
                try {
                    answer = session.answer(request.get("input").asText(), trace == null ? null : trace.tracer());
                    if (trace != null) {
                        try {
                            trace.requireDelivered();
                            exported = true;
                        } catch (RuntimeException exportError) {
                            err.println("Trace export incomplete for Input " + id + "; returning the actual answer.");
                        }
                    }
                } finally {
                    if (trace != null) {
                        trace.close();
                    }
                }
                ObjectNode response = Json.object().put("id", id).put("output", answer).put("telemetry_export_ok", exported);
                out.println(Json.write(response));
                out.flush();
                if (out.checkError()) {
                    err.println("Evaluation failed: the response pipe is closed.");
                    return 1;
                }
            }
            return 0;
        } catch (IOException e) {
            err.println("Evaluation failed: cannot read the Input stream (" + e.getMessage() + ").");
            return 1;
        }
    }

    private static InputTrace openTrace(JsonNode settings, Function<JsonNode, InputTrace> traces, PrintStream err) {
        if (settings == null || settings.isMissingNode() || settings.isNull() || traces == null) {
            return null;
        }
        try {
            return traces.apply(settings);
        } catch (RuntimeException e) {
            err.println("Trace export disabled for this Input: " + e.getMessage());
            return null;
        }
    }
}
