You are helping with EECS3311 Stage 3 (KUMA agent evaluation). Do NOT modify any files; this is a read-only analysis.

Repository: the current directory (EventPilot, a Java 17 Maven project - an AI event-planning agent built in Stages 1-2).
KUMA course template (read it too): C:/Users/Administrator/Downloads/Stage3-Instruction/KUMA-Java/course-demo
(READ-ME-FIRST.txt, java-example/src/main/java/EvalMain.java, EvalTrace.java, DemoCalculator.java, java_session.py, evaluate.py, preflight.py).

Please identify and explain, citing file paths and line numbers:
1. The real agent entry point(s): where a plain-language user request enters the agent (GUI chat, CLI, task files) and which facade/workflow methods do the work.
2. Session state: what state the agent keeps across requests (events, pending clarification, proposals awaiting review, memory, undo history) and where it is stored (SQLite / in-memory / .env).
3. Model configuration: which LLM SDK and models are used, how the provider is chosen (env vars / .env / launch options), and what happens without an API key.
4. The build command and how the runnable JAR is produced (main class, shading).
5. What must change so that `java -jar my-agent.jar --eval-session` reads one JSON line per input on stdin and writes one JSON line per response on stdout with the same id, keeping one agent session per KUMA Case.
6. Risks: anything that writes to stdout and would corrupt the JSON-line protocol; the template's OpenAI OpenTelemetry auto-instrumentation vs. this project's SDK; persistence that would leak state between Cases.
Keep the answer under 900 words.
