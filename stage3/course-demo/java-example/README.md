# Automatic instrumentation first

Start with `../READ-ME-FIRST.txt` for the file map and the full sequence:
run this sample, connect your own Agent, check locally, then run official KUMA.
This folder is a calculator example; its model fixture only supports its local
arithmetic checks. Replace the Agent call and requirement.md for your own project.

Use JDK 17+, Maven and Docker from the extracted course-demo directory. The sample
uses the actual OpenAI Java SDK 2.20.1, automatically instrumented by the official
OTel library 2.34.0-alpha. The model HTTP server in local_model.py returns offline
fixtures. Calls pass through the actual SDK. Each Case keeps one Java session.

## 1. Enable automatic model capture and inspect what is missing

```bash
mvn -f java-example/pom.xml package
cp java-example/target/my-agent.jar my-agent.jar
mkdir -p results
docker build -t java-agent-eval:auto .
export PREFLIGHT_MOCK_MODEL=1
export PREFLIGHT_EXPECTED='["391","782"]'
docker run --rm -e PREFLIGHT_MOCK_MODEL -e PREFLIGHT_EXPECTED \
  --mount "type=bind,source=$PWD/results,target=/results" \
  java-agent-eval:auto python preflight.py
```

This first check should report one model observation and zero tool observations,
and a capture note for the missing tool. Execution still passes both steps. Inspect the
saved step-0000.json under results/.kuma/runs/. Its automatic model span has scope
io.opentelemetry.openai-java-1.1. Both model input and output should be present.
The custom multiplication code has no framework-provided tool instrumentation.
The pinned receiver also reports partial Trace with trace_attribute_not_allowlisted
for extra metadata. Retain this diagnostic when interpreting a PASS. Inspect the
model/tool content statuses separately.

## 2. Optionally improve the missing custom-tool record

```bash
export EVAL_CAPTURE_TOOL_GAPS=1
docker run --rm -e PREFLIGHT_MOCK_MODEL -e PREFLIGHT_EXPECTED \
  -e EVAL_CAPTURE_TOOL_GAPS \
  --mount "type=bind,source=$PWD/results,target=/results" \
  java-agent-eval:auto python preflight.py
```

Expect PASS for two Inputs in one Java session. The model spans still come from
the official automatic instrumentation. The custom-tool supplement surrounds
actual Math.multiplyExact execution. The second question uses the prior result:
391, then 782. Each step should retain one model and one tool observation.

## Connect your project

Start with your framework or SDK's supported OTel instrumentation. This sample
wraps an existing OpenAI client once per step with the step's OpenTelemetry object:

```java
OpenAIClient client = OpenAITelemetry.builder(trace.telemetry())
    .setCaptureMessageContent(true).build().wrap(rawClient);
```

The normal client call then records its own model span. The library emits message
bodies as OTel log events. ModelMessageBridge attaches those observed events to
the same model span for the pinned Kuma trace receiver. Keep this shared bridge;
you do not need to hand-write model input/output spans for supported calls.
This tested configuration covers Chat Completions with OpenAI SDK 2.20.1. Check
other SDK versions, APIs, streaming and frameworks with their own instrumentation
and preflight. Unsupported operations need a compatible integration or an optional targeted
supplement. Avoid recording the same operation twice.
For example, a project that implements its own OpenAiClient using JDK HttpClient
does not use the com.openai Java SDK. This wrapper cannot accept that custom
client. Choose its compatible integration or supplement the missing model
observations around its actual LLM call.

Run your own local question sequence and inspect the saved Evidence. If a model
or tool input/output is missing, evaluation continues. If useful, add that missing observation around the
actual call. DemoCalculator shows the custom-tool supplement. If the framework
already records executed tool arguments and results, use its records directly.

Create your Agent/session outside EvalMain's input loop. Replace agent.answer(...)
with the real service/facade call. Keep state across the Case. Each step uses
fresh OTLP export settings and reports the actual export outcome with its answer. KUMA credentials
stay in Python. This library-based route uses the invocation-owned SDK; it does
not register an additional global provider. With an existing Java agent or global
provider, reuse that provider and its export integration for the per-step routing.

PREFLIGHT_INPUTS and PREFLIGHT_EXPECTED are local self-check settings. Optional
sample data belongs to self-check. KUMA generates formal questions and judges
actual results, with KUMA_MAX_STEPS defaulting to 3. Disable PREFLIGHT_MOCK_MODEL
for your own model, and supply its actual configuration instead.

Official references:
- https://opentelemetry.io/docs/zero-code/java/agent/supported-libraries/
- https://github.com/open-telemetry/opentelemetry-java-instrumentation/blob/v2.34.0/instrumentation/openai/openai-java-1.1/library/README.md

Missing Trace/model/tool data is diagnostic. The runner still submits the actual
answer to KUMA, which may report gaps or insufficient evidence. Agent crashes,
invalid response JSON or a mismatched Input id still stop the execution.
