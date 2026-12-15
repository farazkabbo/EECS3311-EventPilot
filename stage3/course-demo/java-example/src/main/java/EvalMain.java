import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** One application session per Case; one JSON line per Input and response. */
public final class EvalMain {
    public static void main(String[] args) {
        if (args.length != 1 || !args[0].equals("--eval-session")) {
            System.err.println("Usage: java -jar my-agent.jar --eval-session");
            System.exit(2);
        }
        // Create your own Agent, conversation and business state once here.
        DemoCalculator agent = new DemoCalculator();
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(
                System.in, StandardCharsets.UTF_8));
            PrintWriter out = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
            String line;
            while ((line = in.readLine()) != null) {
                JSONObject request = new JSONObject(line);
                String answer;
                boolean exported = false;
                try (EvalTrace trace = EvalTrace.fromSettings(request.getJSONObject("otlp"))) {
                    answer = agent.answer(request.getString("input"), trace);
                    try {
                        trace.requireDelivered();
                        exported = true;
                    } catch (RuntimeException exportError) {
                        System.err.println("Trace export incomplete; returning the actual answer.");
                    }
                }
                out.println(new JSONObject().put("id", request.getString("id"))
                    .put("output", answer).put("telemetry_export_ok", exported));
                if (out.checkError()) {
                    throw new IllegalStateException("Response pipe closed");
                }
            }
        } catch (Exception error) {
            System.err.println("Evaluation failed. Check Agent execution and Trace export.");
            System.exit(1);
        }
    }
}
