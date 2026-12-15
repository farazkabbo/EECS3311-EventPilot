Read-only code review for EECS3311 Stage 3 (KUMA evaluation entry point). Do NOT modify files.

The working tree (see `git diff` and the new untracked files under src/main/java/com/eventpilot/eval and
src/main/java/com/eventpilot/session, plus ToolInterceptor.java) adds `java -jar eventpilot.jar --eval-session`:
- Main.java intercepts --eval-session before anything prints, uses an in-memory repository and a temp data dir.
- eval/EvalMain.java implements the JSON-line protocol from the KUMA template
  (C:/Users/Administrator/Downloads/Stage3-Instruction/KUMA-Java/course-demo/java_session.py and java-example/EvalMain.java).
- eval/OtlpInputTrace.java exports spans per Input using the otlp settings in each line; TracingLLMProvider and
  TracingToolInterceptor record `chat` and `execute_tool` spans (the project uses the Anthropic SDK, so the template's
  OpenAI auto-instrumentation cannot be used).
- session/EventAssistant.java routes free text to the existing EventPlannerFacade, keeping one session per Case
  (selected event, pending proposal awaiting yes/no, pending clarification, recent turns).

Review for: (1) protocol correctness - exactly one JSON line per Input with the matching id, stdout never polluted,
flush, exit codes at EOF / on protocol errors; (2) state really persisting across Inputs in one Case and not leaking
across Cases; (3) whether telemetry_export_ok can ever be true when export did not happen; (4) secrets: could the
OTLP bearer token or API keys reach stdout, the model, or spans; (5) safety: can an AI proposal, sending invitations,
or cancelling an event happen without an explicit organizer approval; (6) any bug you can point to with file:line.
List findings ordered by severity, each with file:line and a concrete fix. Under 700 words.
