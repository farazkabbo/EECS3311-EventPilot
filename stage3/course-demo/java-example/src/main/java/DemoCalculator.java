import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Scope;
import io.opentelemetry.instrumentation.openai.v1_1.OpenAITelemetry;
import org.json.JSONObject;

/** Automatic model instrumentation plus an optional missing-tool supplement. */
final class DemoCalculator {
    private final OpenAIClient rawClient = OpenAIOkHttpClient.fromEnv();
    private Integer lastResult;

    String answer(String question, EvalTrace trace) {
        Span invocation = trace.tracer().spanBuilder("invoke_agent calculator").startSpan();
        invocation.setAttribute("gen_ai.operation.name", "invoke_agent");
        try (Scope ignored = invocation.makeCurrent()) {
            // Official instrumentation records the actual SDK call automatically.
            OpenAIClient client = OpenAITelemetry.builder(trace.telemetry())
                .setCaptureMessageContent(true).build().wrap(rawClient);
            ChatCompletion reply = client.chat().completions().create(
                ChatCompletionCreateParams.builder().model("local-calculator-fixture")
                    .addSystemMessage("Return JSON with integer left and right for multiplication.")
                    .addUserMessage("Previous result: " + lastResult + "\n" + question).build());
            JSONObject args = new JSONObject(reply.choices().get(0).message().content().orElseThrow());
            int left = args.getInt("left");
            int right = args.getInt("right");
            int product;
            if (!"1".equals(System.getenv("EVAL_CAPTURE_TOOL_GAPS"))) {
                product = Math.multiplyExact(left, right);
            } else {
                // Enable after preflight shows this custom tool is missing.
                Span tool = trace.tracer().spanBuilder("execute_tool multiply").startSpan();
                tool.setAttribute("gen_ai.operation.name", "execute_tool");
                tool.setAttribute("gen_ai.tool.name", "multiply");
                tool.setAttribute("gen_ai.tool.call.arguments", args.toString());
                try (Scope toolScope = tool.makeCurrent()) {
                    product = Math.multiplyExact(left, right);
                    tool.setAttribute("gen_ai.tool.call.result",
                        new JSONObject().put("product", product).toString());
                    tool.setStatus(StatusCode.OK);
                } catch (RuntimeException error) {
                    tool.setStatus(StatusCode.ERROR);
                    throw error;
                } finally {
                    tool.end();
                }
            }
            lastResult = product;
            invocation.setStatus(StatusCode.OK);
            return Integer.toString(product);
        } catch (RuntimeException error) {
            invocation.setStatus(StatusCode.ERROR);
            throw error;
        } finally {
            invocation.end();
        }
    }
}
