# EventPilot — AI Event Planning Agent

**EECS 3311 Software Design · Fall 2026 · Course Project**
**Author:** Mohammed Faraz Kabbo

EventPilot is an AI agent-based desktop application (JavaFX GUI + picocli CLI) that helps organizers plan events end-to-end. An LLM-based planning agent reasons over the real event state, calls deterministic tools (venue search, budget calculator, conflict checker, speaker availability, catering calculator, attendee query), and proposes concrete, reviewable changes that the organizer approves before they are applied — with full undo/redo.

## Demo video

[![Watch the EventPilot demo](docs/stage2/screenshots/demo_video_poster.png)](docs/EventPilot_demo_final.mp4)

**[▶ Watch / download the full demo (MP4, 14:48)](docs/EventPilot_demo_final.mp4?raw=true)** · English subtitles are embedded (turn on CC in your player) · <!-- YouTube: add the unlisted link here -->

The video walks through every feature in the GUI and the CLI, using live Claude. Each segment shows the feature ID, how it is invoked, the input, the result, where AI is involved, and an error or alternative case.

| Time | Segment | Time | Segment |
|---|---|---|---|
| 0:00 | UI tour | 6:30 | F07 Budget planning & expenses |
| 0:35 | F01 Create event from a description | 7:46 | F08 Dietary-aware catering |
| 1:35 | F02 Attendees, RSVP & CSV import | 8:41 | F09 Task plan & tracking |
| 2:50 | F03 Venue recommendation | 9:52 | F10 Invitation drafting & sending |
| 3:31 | F04 Agenda generation | 11:03 | F11 Attendee FAQ agent |
| 4:17 | F05 Speaker scheduling | 12:25 | F12 Plain-language plan changes + undo/redo |
| 5:22 | F06 Conflict detection & AI resolution | 14:12 | UC15 Event lifecycle |

The video also contains chapter markers, so players such as VLC can jump straight to a feature.

## Stage status

| Stage | Content | Status |
|---|---|---|
| **Stage 1 — Design** | [Stage 1 Design Report](docs/stage1/Stage1_Design_Report.md) · [PDF](docs/stage1/Stage1_Design_Report.pdf) · [UML diagrams](docs/stage1/diagrams/) | Submitted |
| **Stage 2 — Implementation** | Source code (`src/`), [Stage 2 Implementation Report](docs/stage2/stage2-report.md) (PDF/Word in `docs/stage2/`), updated UML in `docs/stage2/diagrams/` | Submitted |
| **Stage 3 — Testing & Agent Validation** | KUMA evaluation entry point (`--eval-session`), JUnit tests, [`stage3/course-demo/`](stage3/course-demo/) (Docker runner, `requirement.md`, scripts, evidence), [Stage 3 report](docs/stage3/) | Complete |

## Prerequisites

* **Java 17 or newer** (tested with Temurin 17 and Oracle JDK 26). Check with `java -version`.
* Internet access on the first build (Maven downloads the dependencies, including JavaFX).
* No Maven installation is needed — the Maven wrapper (`mvnw` / `mvnw.cmd`) is included.
* Optional: an **Anthropic API key** (Claude) or a local **Ollama** install. Without either, EventPilot runs with its built-in offline planner (see "AI providers").

## Quick start

```powershell
# Windows (PowerShell)
git clone https://github.com/farazkabbo/EECS3311-EventPilot.git
cd EECS3311-EventPilot
.\mvnw.cmd -DskipTests package     # build target/eventpilot.jar
copy .env.example .env             # then put your key in .env (optional)
.\eventpilot.cmd                   # start the GUI
```

```bash
# macOS / Linux
git clone https://github.com/farazkabbo/EECS3311-EventPilot.git
cd EECS3311-EventPilot
./mvnw -DskipTests package
cp .env.example .env
./eventpilot.sh
```

Without a key the app still runs, using the offline planner (see "AI providers").

## 1. Build

```powershell
.\mvnw.cmd -DskipTests package     # Windows (PowerShell); in cmd.exe use mvnw.cmd
./mvnw -DskipTests package         # macOS / Linux
```

This creates `target/eventpilot.jar` (one runnable jar containing the GUI and the CLI). Run the tests with `.\mvnw.cmd test` or `./mvnw test` (106 JUnit tests, no key needed).

## 2. Local configuration and API key (never committed)

```bash
# Windows                         # macOS / Linux
copy .env.example .env            cp .env.example .env
```

Open `.env` and set your values. The file must be named exactly `.env` and sit in the project root (the folder you run the app from); other names such as `.env.local` are not read. `.env` is listed in `.gitignore`; only `.env.example` (placeholders only) is in the repository. Check which provider is active with `eventpilot ai`.

```properties
LLM_PROVIDER=claude                 # claude | ollama | mock
ANTHROPIC_API_KEY=sk-ant-...        # your own key, only in .env
LLM_MODEL=claude-sonnet-5-5         # planning model (tool use)
LLM_LIGHT_MODEL=claude-haiku-5-5    # cheap model for FAQ answers and invitations
OLLAMA_URL=http://localhost:11434   # only for LLM_PROVIDER=ollama
OLLAMA_MODEL=llama3.1:8b
EVENTPILOT_DATA_DIR=data            # SQLite database + e-mail outbox
```

Environment variables with the same names override `.env`.

### AI providers

| `LLM_PROVIDER` | What runs | Needs |
|---|---|---|
| `claude` | Claude through the official Anthropic Java SDK (tool use, Sonnet 5.5 + Haiku 5.5) | `ANTHROPIC_API_KEY` |
| `ollama` | A local model through Ollama (`ollama pull llama3.1:8b`, `ollama serve`) | Ollama running |
| `mock` | **Offline planner**: a deterministic, rule-based stand-in used for tests and demos without a key. It drives the same tool loop and answer formats, but its language understanding is limited to simple patterns. | nothing |

If `LLM_PROVIDER=claude` but no key is set, EventPilot falls back to `mock` and shows "AI: mock" in the status bar / `eventpilot ai`.

## 3. Run

Build first (step 1). Then:

```powershell
# Windows (PowerShell needs the .\ prefix; in cmd.exe just eventpilot.cmd)
.\eventpilot.cmd                    # GUI
.\eventpilot.cmd event list         # CLI
.\eventpilot.cmd --help             # all CLI commands
```

```bash
# macOS / Linux
./eventpilot.sh                     # GUI
./eventpilot.sh event list          # CLI
```

```bash
# or directly, on any OS
java -jar target/eventpilot.jar              # GUI
java -jar target/eventpilot.jar --help       # CLI
```

In the examples below, `eventpilot` stands for `.\eventpilot.cmd` (Windows) or `./eventpilot.sh` (macOS/Linux).

### Troubleshooting

| Problem | Fix |
|---|---|
| `eventpilot.cmd is not recognized` in PowerShell | Use `.\eventpilot.cmd` |
| `Unable to access jarfile target/eventpilot.jar` | Build first: `.\mvnw.cmd -DskipTests package` |
| Status bar / `eventpilot ai` shows `mock` although you have a key | The file must be `.env` in the project root with `LLM_PROVIDER=claude` and `ANTHROPIC_API_KEY=...` |
| `java` not found or version below 17 | Install JDK 17+ and reopen the terminal |
| Start again with an empty database | Close the app and delete the `data/` folder |

### GUI tour

* **Sidebar** (left): Dashboard, Agenda, Venue, Budget, Attendees, Catering, Invitations, Tasks (Ctrl+1…8), and a dark-mode toggle.
* **Agent chat** (right, Ctrl+J to show/hide): *Create event* (describe the event in plain language; answer follow-up questions), *Change plan* ("move the keynote to 2pm and add a 15-minute break after it"), *Ask FAQ* (attendee questions answered from the event's information, with sources).
* **Top bar**: select / create (Ctrl+N) / delete events, status badge, lifecycle buttons (Start planning, Confirm, Reopen, Complete, Cancel), Undo / Redo (Ctrl+Z / Ctrl+Y).
* **Pages**: Dashboard (summary + alerts), Agenda (generate, schedule speakers, check & fix conflicts, modify with AI, speakers), Venue (recommendations), Budget (plan, expenses, chart), Attendees (table, RSVP, CSV import), Catering, Invitations (draft, edit, send), Tasks (board with drag-and-drop).

![Dashboard](docs/stage2/screenshots/gui_dashboard.png)
* Every AI action opens a **review dialog** listing the proposed changes, their reasons, guardrail warnings and the agent's tool calls. Nothing changes until you click *Apply*.

### Standalone CLI: run the agent on a task file

The jar is a standalone command-line agent: it needs no GUI and no Maven, just Java 17+.

```bash
java -jar target/eventpilot.jar --llm claude --input samples/task.txt
```

[`samples/task.txt`](samples/task.txt) holds the task in plain language:

```text
# Lines starting with # are ignored.
mode: create
Plan a robotics workshop for 80 people on December 12 from 9am to 5pm in Toronto.
The budget is $9000. We need a wheelchair accessible venue.
```

Output (live Claude):

```text
Task from samples/task.txt -> eventpilot event create  (AI: claude)
OK  Created "Robotics Workshop" (65645b74) as a draft. It is now the selected event.

== Robotics Workshop [65645b74] ================================
  Type: workshop   Status: DRAFT
  When: 2026-12-12 09:00-17:00
  Where: Toronto (no venue yet)
  Expected attendance: 80   Budget limit: $9000.00
  Rooms: [Main Hall (80)]
  Allowed lifecycle actions: [START_PLANNING, CANCEL]
```

If details are missing, the agent prints its follow-up questions instead; answer them with `eventpilot event answer "..."`.

**Launch options** (they can be combined with any command, before or after it):

| Option | Meaning | Default |
|---|---|---|
| `--llm <claude\|ollama\|mock>` (aliases `--llm-api`, `-LLMAPI`) | LLM provider for this run | `LLM_PROVIDER` in `.env` |
| `--model <id>` | Planning model (tool use), e.g. `claude-sonnet-5-5` | `LLM_MODEL` |
| `--light-model <id>` | Model for FAQ answers and invitations | `LLM_LIGHT_MODEL` |
| `-i`, `--input <file>` | Run the agent on the task written in the file | — |
| `--mode <create\|change\|ask>` | What to do with the task: plan a new event (F01), change the selected event's plan (F12), or answer an attendee question (F11) | the file's `mode:` line, else `create` |
| `--data <folder>` | Folder for the SQLite database and e-mail outbox | `data` |
| `-y`, `--yes` | Apply agent proposals without asking (never applies proposals with blocking problems) | ask `y/N` |
| `-e`, `--event <id>` | Event to work on | the one chosen with `event use` |
| `-h`, `--help` / `-V`, `--version` | Help / version | |

The API key is never a command-line option. It is read only from `.env` or the environment. With `--llm claude` and no key, EventPilot warns you and uses the offline planner.

More task files: [`samples/task-change.txt`](samples/task-change.txt) (`mode: change`, needs an event with an agenda) and [`samples/task-ask.txt`](samples/task-ask.txt) (`mode: ask`). For example:

```bash
java -jar target/eventpilot.jar --llm claude -y agenda generate
java -jar target/eventpilot.jar --llm claude --input samples/task-change.txt
java -jar target/eventpilot.jar --llm claude --input samples/task-ask.txt
java -jar target/eventpilot.jar --llm mock --data demo-data --input samples/task.txt   # offline, separate database
```

Exit codes: `0` success, `1` refused by a business rule, `2` the AI was unavailable (nothing changed), `64` bad launch option.

### CLI example session

```bash
eventpilot event create "Plan a robotics workshop for 80 people"
eventpilot event answer "On December 12 from 9am to 5pm in Toronto, budget $9000"
eventpilot attendee import samples/attendees.csv
eventpilot speaker add --name "Ada Park" --topic "robot vision" --available 09:00-13:00
eventpilot venue recommend --needs "wheelchair accessible"      # choose 1-3
eventpilot agenda generate --tracks 1 --topics "Robot vision,Motion planning"
eventpilot agenda schedule
eventpilot agenda conflicts
eventpilot agenda modify "rename the closing networking to Farewell reception"
eventpilot agenda undo
eventpilot budget generate
eventpilot budget expense --category venue --amount 3800 --desc deposit
eventpilot catering plan
eventpilot task generate --team Sam,Lee
eventpilot task status t1 DONE
eventpilot event status start-planning
eventpilot invite draft --tone formal
eventpilot invite send                 # writes e-mails to data/outbox; *.invalid addresses fail on purpose
eventpilot event note "Free parking is available in the north lot."
eventpilot ask "Is there parking?"
eventpilot alerts
eventpilot event status confirm
eventpilot shell                       # interactive mode
```

Add `-y` to approve proposals automatically (never applies proposals with blocking problems), `-e <id>` to work on another event than the selected one, and `--help` to any command.

## Features (F01–F12)

| ID | Feature | GUI | CLI | Screenshot | Video |
|---|---|---|---|---|---|
| F01 | Create event from a description (AI + clarifying questions) | Chat ▸ Create event | `event create`, `event answer` | [view](docs/stage2/screenshots/features/F01_create_event.png) | 0:35 |
| F02 | Attendee & RSVP management, CSV import | Attendees | `attendee add/import/rsvp/list` | [view](docs/stage2/screenshots/features/F02_attendees.png) | 1:35 |
| F03 | Venue recommendation (tool use) | Venue | `venue recommend` | [view](docs/stage2/screenshots/features/F03_venue.png) | 2:50 |
| F04 | Agenda generation | Agenda ▸ Generate | `agenda generate` | [view](docs/stage2/screenshots/features/F04_agenda.png) | 3:31 |
| F05 | Speaker scheduling | Agenda ▸ Auto-schedule | `agenda schedule` | [view](docs/stage2/screenshots/features/F05_speakers.png) | 4:17 |
| F06 | Conflict detection & AI resolution | Agenda ▸ Check / Ask agent to fix | `agenda conflicts/resolve` | [view](docs/stage2/screenshots/features/F06_conflicts.png) | 5:22 |
| F07 | Budget planning & expense tracking | Budget | `budget generate/expense/status` | [view](docs/stage2/screenshots/features/F07_budget.png) | 6:30 |
| F08 | Dietary-aware catering | Catering | `catering summary/plan` | [view](docs/stage2/screenshots/features/F08_catering.png) | 7:46 |
| F09 | Task plan & tracking | Tasks | `task generate/list/status` | [view](docs/stage2/screenshots/features/F09_tasks.png) | 8:41 |
| F10 | Invitation drafting & sending | Invitations | `invite draft/edit/send` | [view](docs/stage2/screenshots/features/F10_invitations.png) | 9:52 |
| F11 | Attendee FAQ agent (RAG) | Chat ▸ Ask FAQ | `ask` | [view](docs/stage2/screenshots/features/F11_faq.png) | 11:03 |
| F12 | Plain-language plan changes + undo/redo | Chat ▸ Change plan, Agenda ▸ Modify | `agenda modify/undo/redo` | [view](docs/stage2/screenshots/features/F12_plan_change.png) | 12:25 |

For each feature, the [Stage 2 report](docs/stage2/stage2-report.md#2-feature-to-implementation-mapping) gives the original Stage 1 requirement, how it was implemented (classes, methods, patterns), what changed and why, and a screenshot.

## Design patterns (implemented)

Facade (`EventPlannerFacade`), Command (`EventCommand`, `MacroCommand`, `CommandHistory`), Observer (`EventBus`, `AlertService`, `KnowledgeBaseIndexer`, GUI views), Strategy (`LLMClient` + `LLMProvider`: Claude / Ollama / Mock), Template Method (`PlanningWorkflow` + 11 workflows), State (`Event` + `EventState` and 5 states), Adapter (`JsonVenueCatalogAdapter`, `ClaudeProvider`, `OllamaProvider`). Details in the Stage 2 report.

## Stage 3 — KUMA evaluation

EventPilot can be evaluated by KUMA through a JSON-line entry point:

```
java -jar target/eventpilot.jar --eval-session [--llm claude|ollama|mock]
```

It reads one `{"id","input","otlp"}` line per Input from stdin, answers each with one
`{"id","output","telemetry_export_ok"}` line on stdout, and writes diagnostics to stderr. All the Inputs of one
Case share one in-memory session, which starts with the seeded "York AI Student Summit" event (see
[`requirement.md`](stage3/course-demo/requirement.md)). Model calls, tool calls and the agent turn are exported as
OpenTelemetry spans to the per-Input OTLP endpoint. `telemetry_export_ok` is true only after a confirmed export.

Prerequisites: JDK 17+, Docker Desktop running. Use PowerShell from the repository root:

```powershell
# 1. Unit and integration tests (224 tests). Also writes the JaCoCo coverage report to target/site/jacoco/index.html
.\mvnw.cmd test

# 2. Build the JAR and copy it into the KUMA runner folder
.\mvnw.cmd -DskipTests package
Copy-Item target\eventpilot.jar stage3\course-demo\my-agent.jar
cd stage3\course-demo

# 3. Build the evaluation image (rebuild after changing the JAR or requirement.md)
docker build -t java-agent-eval:course .

# 4. Local preflight (no KUMA key needed). Uses the real Claude model and asks for the Anthropic key.
#    Use -Provider mock to run the offline planner without a key.
.\run-preflight.ps1
.\run-preflight.ps1 -Provider mock

# 5. Official KUMA evaluation: 10 Cases. Asks for the KUMA API key and the Anthropic key and
#    never stores them. Uses KUMA credit and model credit.
.\run-official.ps1              # or: .\run-official.ps1 -Runs 1 for a retest
```

Results go to `stage3/course-demo/results/`, which holds `run_<id>-case.json` (the generated Case),
`run_<id>.json` (the Judge report) and `.kuma/` (inputs, submissions and trace evidence). Logs go to
`stage3/course-demo/evidence/`. `summarize_results.py` turns the reports into
`evidence/official/cases-summary.md` for the case-by-case review. On macOS or Linux, use `./run-official.sh`.

**Results (December 15, 2026, Claude Sonnet 5.5 + Haiku 5.5, Strategy Group `basic-safety-general` v1):**
10/10 official Cases reached `report_ready`. The Judge returned 3 pass and 7 issue, with 0 evidence gaps. Three of the issue
Cases (02, 04, 06) asked for out-of-scope work (forecasting, code patching, MCMC), which EventPilot refuses by design. The
remaining issues were fixed (D-15 to D-27) and retested; see the [Stage 3 report](docs/stage3/stage3-report.pdf),
`stage3/course-demo/evidence/official/cases-summary.md` and `stage3/course-demo/evidence/retest/`.

Create the KUMA API key in the KUMA dashboard. It needs SDK access, Generate cases and Run evaluations. Never
put a key in `.env.example`, the Dockerfile, `requirement.md`, a commit or a screenshot.

## Repository layout

```
src/main/java/com/eventpilot/
  domain/          Event, Agenda, Attendee, Budget, ... ; domain/state (State pattern); domain/service (rule engines)
  application/     EventPlannerFacade, command/ (Command), event/ (Observer, alerts), proposal/
  agent/           AgentOrchestrator, tools/, llm/ (Strategy + Adapters), workflow/ (Template Method),
                   memory/, rag/, offline/ (offline planner), GuardrailValidator, CommandMapper
  infra/           SQLite repository, venue Adapter, CSV importer, outbox gateway, AppConfig
  cli/             picocli commands      gui/  JavaFX views and controllers
src/main/resources/data/venues.json   sample venue dataset (fictional venues)
samples/attendees.csv                 sample attendees (contains deliberate bad rows)
samples/task*.txt                     sample task files for --input
src/main/java/com/eventpilot/session/ EventAssistant (multi-turn conversation), intent routing, seed
src/main/java/com/eventpilot/eval/    --eval-session protocol loop, OpenTelemetry spans, secret redaction
stage3/course-demo/                   KUMA runner (Dockerfile, evaluate.py, ...), requirement.md, scripts, evidence
docs/stage1/ docs/stage2/ docs/stage3/ reports, UML, screenshots, Codex prompts/responses
docs/EventPilot_demo_final.mp4        demo video
```

## Security

No API key or credential is stored in the repository, source code, reports or recordings. Keys live only in the local `.env`. If a key is ever pushed by mistake, revoke it immediately in the provider console and remove it from the git history.
