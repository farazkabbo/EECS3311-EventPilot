# EventPilot — Stage 2 Implementation Report
### EECS 3311 Software Design · Fall 2026 · Course Project — AI-Human Collaborative Implementation

| | |
|---|---|
| **Student** | Mohammed Faraz Kabbo |
| **Student ID** | 219937101 |
| **Repository** | https://github.com/farazkabbo/EECS3311-EventPilot |
| **Stage 1 report** | `docs/stage1/Stage1_Design_Report.pdf` |
| **Date** | November 2026 |

> Fields marked **[TO FILL]** (video links/timestamps, live-run API cost) must be completed by the student before submission.

**Contents**
1. Project overview and implementation status
2. Feature to implementation mapping
3. Implemented design patterns
4. Changes and rationale
5. AI tools and collaboration log
6. Development and verification summary
7. Demonstration index

---

## 1. Project Overview and Implementation Status

### 1.1 Application

**EventPilot** is a Java desktop application that helps small organizers (student clubs, community groups, small businesses) plan an event from a plain-language idea to a confirmed, consistent plan. It combines a **deterministic event-management core** (data model, lifecycle rules, conflict detection, budget arithmetic, task rules, storage) with an **AI planning agent** that reasons over the real event, calls the core's functions as **tools**, and returns **proposals** made of typed commands. The organizer reviews every proposal; approved changes are applied as one undoable step.

**Users:** event organizer (primary), co-organizer (task board), attendee (FAQ agent), power user/TA (CLI).

**Interfaces:** a JavaFX **GUI** (8 tabs + agent chat panel) and a picocli **CLI** (14 command groups + interactive shell). Both call only `EventPlannerFacade`, so they offer the same functions.

### 1.2 AI / LLM integration

| Role | Model | Configured by |
|---|---|---|
| Planning agent with tool use (F01, F03–F09, F12) | **Claude Sonnet 5.5** (`claude-sonnet-5-5`) through the official **Anthropic Java SDK** | `LLM_PROVIDER=claude`, `LLM_MODEL` |
| Lightweight tasks (F10 invitations, F11 FAQ answers) | **Claude Haiku 5.5** (`claude-haiku-5-5`) | `LLM_LIGHT_MODEL` |
| Free / offline alternative | Any **Ollama** model (default `llama3.1:8b`) | `LLM_PROVIDER=ollama` |
| Tests and offline demo | `MockLLMProvider` + `OfflinePlanner` (deterministic, rule-based) | `LLM_PROVIDER=mock` (automatic when no key is set) |

The model is chosen in `.env` (git-ignored) and created by `LLMProviderFactory` — no code change is needed to switch.

**Agent behaviour (not a prompt forwarder):**
* **Multi-step tool use:** `AgentOrchestrator` runs a loop of up to 8 steps (think → call tool → observe). 6 read-only tools: `venue_search`, `budget_calculator`, `conflict_check`, `speaker_availability`, `catering_calculator`, `attendee_query`. Tool arguments are validated against a JSON schema before running; invalid calls are returned to the model as errors.
* **Planning:** agenda, speaker schedule, budget split, catering menus and task plans.
* **Decision making:** ranking venues with trade-offs; choosing fixes for conflicts; deciding when an FAQ question must be escalated.
* **Retrieval (RAG):** `KnowledgeBase` indexes the event's information as cited chunks; the FAQ agent answers only from retrieved sources and citations are verified.
* **Memory:** conversation memory per event (resolves "it", "the keynote") and organizer preference memory (e.g. `break_minutes`, `default_city`), persisted in SQLite.
* **Self-correction:** invalid JSON is sent back for repair (max 2), and blocking guardrail findings are sent back once for a corrected answer.
* **Human in control:** every change is a `PlanProposal` of `EventCommand`s; nothing is applied without approval; every approved proposal can be undone.

### 1.3 Current working functionality

All 12 Stage 1 features (F01–F12) and the three supporting use cases (UC13 review & approve, UC14 undo/redo, UC15 lifecycle) are implemented and work in both the GUI and the CLI. 106 JUnit tests pass (`mvnw test`). The jar also runs as a standalone CLI agent on a task file: `java -jar target/eventpilot.jar --llm claude --input samples/task.txt` (C17). Every AI feature has been run end-to-end through the real agent loop, tools, parsers, guardrails, facade, persistence and both front-ends using the offline planner, and again with live Claude (`claude-sonnet-5-5`, light model `claude-haiku-5-5`) on 2026-11-14.

### 1.4 Limitations and incomplete functionality (honest status)

| # | Limitation |
|---|---|
| L1 | **Live Claude was tested on 2026-11-14** with `claude-sonnet-5-5` (light model `claude-haiku-5-5`): every feature F01–F12 and UC15, including the error cases (non-event text declined, confirm refused without a venue, CSV rejects/duplicates, conflict fix, ambiguous change → question, guardrail block, dependency block, invitations refused in DRAFT, FAQ escalation, undo/redo), worked end to end in the GUI and CLI. The first live run exposed a Jackson version conflict with the SDK (fixed, §6.3). The Ollama adapter was tested only against a local stub HTTP server, not a real Ollama install. |
| L2 | The **offline planner** is a rule-based stand-in, not an LLM. Its language understanding is limited to simple patterns (e.g. "move X to 2pm", "add a 15-minute break after X", dates like "December 12", "next Friday"). Free-form requests need a real model. It is used for tests and key-less demos and is labelled "AI: mock" in both interfaces. |
| L3 | E-mail delivery writes `.eml` files to an outbox folder (`data/outbox`); no SMTP. Addresses on the reserved `.invalid` domain fail on purpose to demonstrate error handling. |
| L4 | The venue catalog is a small fictional dataset (17 venues, Toronto/Mississauga/Ottawa/Waterloo). |
| L5 | Agenda times are entered as times of day and assumed to be on the event's (first) day; multi-day agendas are not supported. |
| L6 | There is no form for manually editing a single agenda item; agenda edits go through the AI (F12) or generation. Undo/redo always works. |
| L7 | The overdue-task check runs at start-up, on every change, on `eventpilot alerts`, and hourly while the GUI is open (Stage 1 said "every morning"). |
| L8 | Full deterministic testing and KUMA agent validation are Stage 3 work. |

---

## 2. Feature to Implementation Mapping

Package prefix `com.eventpilot` is omitted. Every AI feature ends with the same **review & apply** step: controller/CLI → `ProposalReviewer.review()` (`GuiProposalReviewer`/`ProposalReviewDialog` or `ConsoleProposalReviewer`) → `EventPlannerFacade.applyProposal()` → `GuardrailValidator.checkCommands()` re-check → `CommandHistory.execute(MacroCommand)` → `EventRepository.save()` + `saveHistory()` → `EventBus.publish()` → views, `AlertService`, `KnowledgeBaseIndexer`.

Every AI workflow follows the same template: `PlanningWorkflow.execute()` → `gatherContext()` → `shortCircuit()` → `buildTask()` → `AgentOrchestrator.run()` → parse (+repair) → `validate()` (+one corrective retry).

### F01 — Create Event from a Description

| Field | Entry |
|---|---|
| Stage 1 reference | F01 / UC01 / SD01 |
| Original requirement (Stage 1) | The organizer describes the event in plain language. The agent extracts the name, type, date/time, expected attendance, budget and city, and asks follow-up questions if something required is missing. Once complete, the event is created in the *Draft* state. |
| Changes from Stage 1 and why | No change to the requirement. The model's own follow-up questions are shown when it gives them (otherwise the guardrail's list of missing fields), so a question is never asked twice (§6.3). Stated habits ("I like 10-minute breaks") are saved as preferences. The CLI can also take the description from a file: `--input task.txt` (C17). |
| Status | **Implemented** |
| Classes / files | `gui/ChatPanel` (input in *Create event* mode), `gui/AgentChatController` (async call, follow-up handling), `cli/EventCliCommand.Create/Answer`, `application/EventPlannerFacade` (`createEventFromDescription`, `answerClarification`, pending description in SQLite), `agent/workflow/EventExtractionWorkflow` (prompt, JSON parser, preference capture), `agent/memory/MemoryManager` (preferences, default city), `agent/GuardrailValidator.validateDraft` (missing fields, contradictions → questions), `domain/EventDraft` (`missingFields`, `contradictions`, `toEvent`), `infra/SqliteEventRepository` |
| Key methods | `submitMessage()`, `createEventFromDescription()`, `answerClarification()`, `PlanningWorkflow.execute()`, `validateDraft()`, `EventDraft.toEvent()`, `EventRepository.save()` |
| Design patterns | Facade, Template Method, Strategy, Observer (dashboard refresh) |
| Type | **AI + deterministic validation** |
| Video | [`EventPilot_demo_final.mp4`](../EventPilot_demo_final.mp4) at **0:35** · online link: **[TO FILL]** |

*Collaboration:* the chat text goes to the facade, which stores it as the pending description and runs `EventExtractionWorkflow`. The LLM returns JSON; unknown values stay `null` (never guessed). `validateDraft` turns gaps and contradictions into questions, which go back to the chat; the answer is appended to the pending description and extraction runs again. A complete draft becomes an `Event` in DRAFT state, is saved, and `EVENT_CREATED` refreshes the views. Stated habits ("I like 10-minute breaks") are saved as preferences. Non-event requests are declined. Manual alternative: *New event…* dialog / `event new`.

![F01 screenshot](screenshots/features/F01_create_event.png)
*F01 in the GUI: the agent asks for the missing details, then creates the event from the answers.*

### F02 — Attendee & RSVP Management

| Field | Entry |
|---|---|
| Stage 1 reference | F02 / UC02 / SD06 |
| Original requirement (Stage 1) | Add, edit and remove attendees; import a CSV with row-by-row validation and duplicate detection; record role, dietary restrictions and accessibility needs; track RSVP status. |
| Changes from Stage 1 and why | No change to the requirement. Attendees can also be removed from the GUI table ("Remove selected"), and the CSV import report gives line numbers for every rejected row. |
| Status | **Implemented** |
| Classes / files | `gui/AttendeeView` (table, RSVP combo per row, pie chart, add form), `gui/AttendeeController` (`onImportCsv`, `onUpdateRsvp`), `cli/AttendeeCliCommand`, `EventPlannerFacade` (`addAttendee`, `importAttendees`, `updateRsvp`, `removeAttendee`), `infra/AttendeeCsvImporter` (row-by-row validation, duplicates, line numbers), `domain/Attendee` (`updateRsvp`, e-mail and diet normalisation), `application/event/EventBus`, `agent/rag/KnowledgeBaseIndexer` |
| Key methods | `onImportCsv()`, `importAttendees()`, `AttendeeCsvImporter.parse()`, `updateRsvp()`, `Attendee.updateRsvp()`, `EventBus.publish()` |
| Design patterns | Facade, Observer, State (`ensureEditable`) |
| Type | **Deterministic** |
| Video | [`EventPilot_demo_final.mp4`](../EventPilot_demo_final.mp4) at **1:35** · online link: **[TO FILL]** |

*Collaboration:* the facade checks the event is editable (state object), the importer returns an `ImportReport` (imported / rejected with line numbers / duplicates), valid attendees are added, the event is saved and `ATTENDEES_CHANGED` refreshes views and the FAQ index. `samples/attendees.csv` contains a missing e-mail, an unknown role and a duplicate to demonstrate the error flows.

![F02 screenshot](screenshots/features/F02_attendees.png)
*F02: attendee table with editable RSVP, dietary needs and the RSVP chart.*

### F03 — Venue Recommendation

| Field | Entry |
|---|---|
| Stage 1 reference | F03 / UC03 / SD02 |
| Original requirement (Stage 1) | The agent searches the venue dataset with the `venue_search` tool (capacity, city, accessibility, price), checks the venue budget with `budget_calculator`, and returns the top 3 venues with a score, a reason and trade-offs. The organizer picks one. |
| Changes from Stage 1 and why | No change to the requirement. Tools work on a private deep copy of the event (C8), which also lets the guardrails reject a venue that `venue_search` never returned. |
| Status | **Implemented** |
| Classes / files | `gui/VenueView`, `gui/EventController.onRecommendVenues`, `cli/PlanningCliCommands.Venue`, `EventPlannerFacade.recommendVenues`, `agent/workflow/VenueRecommendationWorkflow`, `agent/AgentOrchestrator`, `agent/tools/ToolRegistry` + `SchemaValidator`, `agent/tools/VenueSearchTool`, `agent/tools/BudgetCalculatorTool`, `infra/JsonVenueCatalogAdapter` + `VenueDatasetReader`, `application/command/SetVenueCommand`, `agent/GuardrailValidator` |
| Key methods | `recommendVenues()`, `Event.ensureEditable()`, `AgentOrchestrator.run()`, `LLMClient.complete()`, `ToolRegistry.execute()`, `VenueCatalog.search()`, `validateProposal()`, `PlanProposal.select()`, `applyProposal()` |
| Design patterns | Template Method, Strategy, Adapter, Command, State, Facade |
| Type | **Hybrid** (search deterministic, ranking AI, checks deterministic) |
| Video | [`EventPilot_demo_final.mp4`](../EventPilot_demo_final.mp4) at **2:50** · online link: **[TO FILL]** |

*Collaboration:* the agent calls `venue_search` (city, capacity, accessibility, features) and `budget_calculator` (remaining venue budget), then ranks up to 3 venues. The parser maps ids to catalog venues (unknown ids → repair); `validate()` blocks venues not returned by the tool, venues too small, outside the city or over budget. The proposal is a set of **alternatives**; the organizer picks one and `SetVenueCommand` sets the venue and its rooms (undoable).

![F03 screenshot](screenshots/features/F03_venue.png)
*F03: review dialog with the top 3 venues, each with a score, reasons and trade-offs.*

### F04 — Agenda Generation

| Field | Entry |
|---|---|
| Stage 1 reference | F04 / UC04 / SD03 |
| Original requirement (Stage 1) | Creates a full agenda (sessions, keynote, breaks, meals) inside the event hours, using the organizer's preferences (number of tracks, session length, lunch time). |
| Changes from Stage 1 and why | No change to the requirement. Added an *extend* option (keep the current agenda and add to it) and a saved break-length preference. In *replace* mode the tools see an empty agenda through the new `toolEvent()` hook (C7). |
| Status | **Implemented** |
| Classes / files | `gui/AgendaView` (preferences dialog, timeline table), `gui/AgendaController.onGenerateAgenda`, `cli/PlanningCliCommands.Agenda.Generate`, `EventPlannerFacade.generateAgenda`, `agent/workflow/AgendaGenerationWorkflow` + `AgendaPreferences`, `agent/workflow/ProposalParser`, `agent/CommandMapper`, `agent/tools/ConflictCheckTool`, `agent/GuardrailValidator`, `gui/ProposalReviewDialog`, `application/command/AddAgendaItemCommand`, `RemoveAgendaItemCommand`, `MacroCommand`, `CommandHistory`, `domain/Agenda` |
| Key methods | `onGenerateAgenda()`, `generateAgenda()`, `CommandMapper.toCommand()`, `validateProposal()`, `review()`, `applyProposal()`, `CommandHistory.execute()`, `Agenda.add()`, `publish()` |
| Design patterns | Template Method, Command, Observer, Facade |
| Type | **Hybrid** |
| Video | [`EventPilot_demo_final.mp4`](../EventPilot_demo_final.mp4) at **3:31** · online link: **[TO FILL]** |

*Collaboration:* preferences (tracks, session/break length — default from preference memory — lunch time, topics, replace/extend) go into the prompt. The agent tests its draft with `conflict_check`; each item becomes an `AddAgendaItemCommand`. In *replace* mode the parser prepends `RemoveAgendaItemCommand`s for the old items (and `toolEvent()` shows the tools an empty agenda). Guardrails apply everything to a deep copy and flag new conflicts (HIGH blocks approval). The approved proposal is one `MacroCommand`.

![F04 screenshot](screenshots/features/F04_agenda.png)
*F04: the generated agenda in the review dialog; every item has a reason, and nothing changes until *Apply*.*

### F05 — Speaker Scheduling

| Field | Entry |
|---|---|
| Stage 1 reference | F05 / UC05 / SD04 |
| Original requirement (Stage 1) | Assigns speakers to sessions and times so that each speaker is only scheduled when available and never double-booked. |
| Changes from Stage 1 and why | No change to the requirement. Stage 1 had no way to enter speakers from the CLI, so a `speaker` command group was added (C10). Availability is entered as time windows, e.g. `09:00-12:00, 14:00-16:00`. |
| Status | **Implemented** |
| Classes / files | `gui/AgendaView` (Speakers panel, *Auto-schedule speakers*), `gui/AgendaController.onScheduleSpeakers/onAddSpeaker`, `cli/SpeakerCliCommand`, `cli/PlanningCliCommands.Agenda.Schedule`, `EventPlannerFacade.scheduleSpeakers/addSpeaker`, `agent/workflow/SpeakerSchedulingWorkflow`, `agent/tools/SpeakerAvailabilityTool`, `ConflictCheckTool`, `domain/service/ConflictDetector`, `application/command/AssignSpeakerCommand`, `MoveSessionCommand`, `domain/Speaker`, `AgendaItem` |
| Key methods | `onScheduleSpeakers()`, `scheduleSpeakers()`, `ToolRegistry.execute()`, `Speaker.isAvailable()`, `ConflictDetector.detect()`, `AgendaItem.assignSpeaker()`, `AgendaItem.reschedule()` |
| Design patterns | Template Method, Command, Facade |
| Type | **Hybrid** |
| Video | [`EventPilot_demo_final.mp4`](../EventPilot_demo_final.mp4) at **4:17** · online link: **[TO FILL]** |

*Collaboration:* the workflow constructor refuses (before any AI call) when there are no speakers or sessions. The agent reads availability with `speaker_availability`, proposes `assign_speaker`/`move` operations and tests them with `conflict_check`. Guardrails block assignments outside availability or double-bookings.

![F05 screenshot](screenshots/features/F05_speakers.png)
*F05: the agent's speaker schedule, with each assignment checked against availability.*

### F06 — Conflict Detection & Resolution

| Field | Entry |
|---|---|
| Stage 1 reference | F06 / UC06 / SD04 |
| Original requirement (Stage 1) | `ConflictDetector` (plain code) finds room overlaps, speaker double-bookings, speakers outside their availability, rooms that are too small, and items outside event hours. On request, the agent proposes a fix, which is tested on a copy of the event so it cannot create new conflicts. |
| Changes from Stage 1 and why | No change to the requirement. Conflicting agenda rows are highlighted in red in the GUI. Room capacities can be changed (`event rooms`) to create or remove conflicts. |
| Status | **Implemented** |
| Classes / files | `gui/AgendaView` (conflicts list, conflicting rows in red), `gui/AgendaController.onDetectConflicts/onResolveConflicts`, `cli/PlanningCliCommands.Agenda.Conflicts/Resolve`, `EventPlannerFacade.detectConflicts/resolveConflicts`, `domain/service/ConflictDetector`, `domain/Conflict`, `agent/workflow/ConflictResolutionWorkflow` (overrides `validate()`), `domain/Event.deepCopy`, `application/event/AlertService` |
| Key methods | `detectConflicts()`, `ConflictDetector.detect()`, `resolveConflicts()`, `ConflictResolutionWorkflow.validate()`, `Event.deepCopy()` |
| Design patterns | Template Method (hook override), Command, Observer |
| Type | **Hybrid** (detection deterministic, fix AI, fix checked deterministically) |
| Video | [`EventPilot_demo_final.mp4`](../EventPilot_demo_final.mp4) at **5:22** · online link: **[TO FILL]** |

*Collaboration:* `ConflictDetector` finds room overlaps, speaker double-bookings, unavailable speakers, small rooms and items outside event hours (no AI). `AlertService` re-runs detection after every change and shows CRITICAL alerts. On *Ask agent to fix*, the workflow (which refuses when there are no conflicts) asks for minimal moves; its overridden `validate()` applies the fix to `deepCopy()` and blocks any remaining serious conflict; one corrective retry follows.

![F06 screenshot](screenshots/features/F06_conflicts.png)
*F06: rooms too small for 80 people; the conflicting items are highlighted in red.*

### F07 — Budget Planning & Expense Tracking

| Field | Entry |
|---|---|
| Stage 1 reference | F07 / UC07 / SD05 |
| Original requirement (Stage 1) | The agent proposes how to split the total budget across categories (venue, catering, AV, decor, marketing, contingency) and explains why. `BudgetTracker` does all the math. The organizer then records real expenses, sees planned vs. spent, and gets alerts. |
| Changes from Stage 1 and why | No change to the requirement. Over-plan categories are flagged in the table and raise a Dashboard alert. |
| Status | **Implemented** |
| Classes / files | `gui/BudgetView` (table, bar chart, expense form, alerts), `gui/BudgetController`, `cli/ResourceCliCommands.BudgetCmd`, `EventPlannerFacade.setBudgetLimit/generateBudget/recordExpense/budgetStatus`, `agent/workflow/BudgetPlanningWorkflow`, `agent/tools/BudgetCalculatorTool`, `domain/service/BudgetTracker`, `application/command/SetBudgetLineCommand`, `domain/Budget`, `application/event/AlertService`, `gui/DashboardView` |
| Key methods | `onGenerateBudget()`, `generateBudget()`, `BudgetTracker.allocate()`, `onRecordExpense()`, `recordExpense()`, `BudgetTracker.computeStatus()`, `AlertService.onEventChanged()` |
| Design patterns | Template Method, Command, Observer |
| Type | **Hybrid** (AI chooses percentages; all arithmetic deterministic) |
| Video | [`EventPilot_demo_final.mp4`](../EventPilot_demo_final.mp4) at **6:30** · online link: **[TO FILL]** |

*Collaboration:* the LLM returns only percentages and reasons; the parser calls `BudgetTracker.allocate()` for the amounts (rounding remainder to the last line). Over 100 % → repair; total over limit → HIGH. Expenses are validated and recorded deterministically; `AlertService` raises alerts when a category is over plan or ≥ 90 % of the limit is spent.

![F07 screenshot](screenshots/features/F07_budget.png)
*F07: planned vs. spent per category; the venue category is over plan and raises an alert.*

### F08 — Dietary-Aware Catering Plan

| Field | Entry |
|---|---|
| Stage 1 reference | F08 / UC08 / SD06 |
| Original requirement (Stage 1) | Code computes the confirmed headcount and dietary counts from RSVPs. The agent then designs meals that line up with agenda breaks, menus that cover every dietary need, portions (from the `catering_calculator` tool) and an estimated cost. |
| Changes from Stage 1 and why | Stage 1 placed catering in a sub-panel of the Attendees tab; it is now its own *Catering* page (C9), because the meal cards need more room. |
| Status | **Implemented** (now its own *Catering* tab — see §4) |
| Classes / files | `gui/CateringView`, `gui/AttendeeController.onPlanCatering`, `cli/ResourceCliCommands.Catering`, `EventPlannerFacade.cateringSummary/planCatering`, `agent/workflow/CateringPlanningWorkflow`, `domain/service/CateringCalculator`, `agent/tools/CateringCalculatorTool`, `AttendeeQueryTool`, `agent/GuardrailValidator`, `application/command/SetCateringPlanCommand`, `domain/CateringPlan` |
| Key methods | `onPlanCatering()`, `planCatering()`, `computeHeadcount()`, `summarizeDiets()`, `computePortions()`, `validateProposal()` |
| Design patterns | Template Method, Command |
| Type | **Hybrid** |
| Video | [`EventPilot_demo_final.mp4`](../EventPilot_demo_final.mp4) at **7:46** · online link: **[TO FILL]** |

*Collaboration:* headcount (confirmed RSVPs, or expected attendance with a warning) and dietary counts are computed in code and given to the agent as facts together with the meal/break slots of the agenda. The agent designs menus tagged with the diets they satisfy; the parser computes portions (+5 %) and cost; guardrails block any meal that lacks an option for a recorded diet and warn when cost exceeds the catering line.

![F08 screenshot](screenshots/features/F08_catering.png)
*F08: catering plan with meals at the agenda breaks; every dietary need is covered.*

### F09 — Task Plan & Tracking

| Field | Entry |
|---|---|
| Stage 1 reference | F09 / UC09 / SD07 |
| Original requirement (Stage 1) | The agent breaks the event into tasks with owners, deadlines and dependencies, planning backwards from the event date. `TaskScheduler` checks for circular dependencies and orders the tasks. Co-organizers update task status on a board, and overdue tasks raise alerts. |
| Changes from Stage 1 and why | Stage 1 said the overdue check runs "at start-up and every morning". It runs at start-up, after every change, on `alerts`, and hourly while the GUI is open (C11, L7), which is simpler than a wall-clock scheduler and still catches the change of day. |
| Status | **Implemented** |
| Classes / files | `gui/TaskBoardView` (To do / In progress / Done with drag-and-drop, overdue in red), `gui/TaskController`, `cli/ResourceCliCommands.Task`, `EventPlannerFacade.generateTasks/updateTaskStatus/addTask/orderedTasks`, `agent/workflow/TaskDecompositionWorkflow`, `domain/service/TaskScheduler`, `application/command/AddTaskCommand`, `domain/EventTask`, `application/event/AlertService` |
| Key methods | `onGenerateTasks()`, `generateTasks()`, `detectCycles()`, `orderByDependencies()`, `onUpdateTaskStatus()`, `updateTaskStatus()`, `checkOverdueTasks()`, `findOverdue()` |
| Design patterns | Template Method, Command, Observer |
| Type | **Hybrid** |
| Video | [`EventPilot_demo_final.mp4`](../EventPilot_demo_final.mp4) at **8:41** · online link: **[TO FILL]** |

*Collaboration:* the agent plans tasks backwards from the event date (given today's date, the team and what is already done). The parser orders them with `TaskScheduler` (cycles → repair); guardrails block deadlines after the event and unknown dependencies. Marking a task DONE is refused while a dependency is open ("blocked by …"). Overdue tasks become alerts.

![F09 screenshot](screenshots/features/F09_tasks.png)
*F09: task board; completing a task whose dependency is still open is refused.*

### F10 — Invitation Drafting & Sending

| Field | Entry |
|---|---|
| Stage 1 reference | F10 / UC10, UC15 / SD08 |
| Original requirement (Stage 1) | Drafts invitations in a chosen tone (formal / friendly / playful), personalised per attendee group (speakers, VIPs, guests). Each draft is checked to contain the real date, time and venue, can be edited, and is then sent to the e-mail outbox. Allowed only when the event is in *Planning* or *Confirmed*. |
| Changes from Stage 1 and why | Stage 1 placed invitations in a sub-panel of the Attendees tab; it is now its own *Invitations* page (C9). Sending writes `.eml` files to `data/outbox` instead of using SMTP (L3); `.invalid` addresses fail on purpose to show the failure path. |
| Status | **Implemented** (now its own *Invitations* tab) |
| Classes / files | `gui/InvitationView`, `gui/AttendeeController.onDraftInvitations/onEditInvitation/onSendInvitations`, `gui/EventController.onAction`, `cli/CommunicationCliCommands.Invite`, `cli/EventCliCommand.Status`, `EventPlannerFacade.transitionEvent/draftInvitations/editInvitation/sendInvitations`, `domain/Event`, `domain/state/*State`, `agent/workflow/InvitationDraftingWorkflow`, `domain/Invitation`, `application/MessageGateway`, `infra/OutboxFileGateway` |
| Key methods | `transitionEvent()`, `Event.transition()`, `EventState.onAction()`, `Event.setState()`, `draftInvitations()`, `Event.ensureCanInvite()`, `sendInvitations()`, `MessageGateway.send()` |
| Design patterns | **State**, Template Method, Facade |
| Type | **AI writing + deterministic fact checks and delivery** |
| Video | [`EventPilot_demo_final.mp4`](../EventPilot_demo_final.mp4) at **9:52** · online link: **[TO FILL]** |

*Collaboration:* `ensureCanInvite()` is answered by the current state object (Draft/Completed/Cancelled refuse). The light model writes one template per attendee group in the chosen tone; code personalises `{name}`, skips declined attendees and checks each template contains the real date, start time and venue (missing facts → regenerated once; still missing → refused). Drafts are editable; sending continues past individual failures and returns a delivery report.

![F10 screenshot](screenshots/features/F10_invitations.png)
*F10: delivery report after sending; one address fails on purpose and the rest are sent.*

### F11 — Attendee FAQ Agent (RAG)

| Field | Entry |
|---|---|
| Stage 1 reference | F11 / UC11 / SD09 |
| Original requirement (Stage 1) | Attendees ask questions in plain language. The system retrieves the most relevant pieces of the event's information (agenda, venue, catering, organizer notes), and the agent answers **only** from them, naming its sources. If nothing relevant is found, the question goes to the organizer instead of being guessed. |
| Changes from Stage 1 and why | Stage 1 did not fix the retrieval method: it is BM25-style keyword ranking with planning synonyms, with no embedding API (C14). When nothing relevant is found, the question is escalated without an LLM call through the new `shortCircuit()` hook (C7). |
| Status | **Implemented** |
| Classes / files | `gui/ChatPanel` (*Ask FAQ* mode), `gui/AgentChatController.onAskFaq`, `cli/CommunicationCliCommands.Ask`, `EventPlannerFacade.askFaq` (escalations persisted), `agent/workflow/FaqAnswerWorkflow` + `FaqAnswer`, `agent/rag/KnowledgeBase`, `agent/rag/KnowledgeBaseIndexer`, `application/event/AlertService` |
| Key methods | `onAskFaq()`, `askFaq()`, `FaqAnswerWorkflow.gatherContext()`, `shortCircuit()`, `KnowledgeBase.search()`, `KnowledgeBase.index()`, parser citation check |
| Design patterns | Template Method (hooks `gatherContext`, `shortCircuit`), Observer, Strategy |
| Type | **AI with deterministic retrieval** |
| Video | [`EventPilot_demo_final.mp4`](../EventPilot_demo_final.mp4) at **11:03** · online link: **[TO FILL]** |

*Collaboration:* `KnowledgeBaseIndexer` re-indexes the event after each change (overview, venue, agenda items, speakers, meals, organizer notes). The workflow retrieves the top 5 chunks (BM25-style keyword ranking with planning synonyms). Nothing relevant → escalated **without calling the LLM**, with a Dashboard alert. Prompt-injection phrases are declined. The light model answers only from the sources; citing a source that was not retrieved triggers repair and finally a safe escalated reply.

![F11 screenshot](screenshots/features/F11_faq.png)
*F11: an answer with its sources, and an unknown question escalated to a Dashboard alert.*

### F12 — Plain-Language Plan Changes with Undo/Redo

| Field | Entry |
|---|---|
| Stage 1 reference | F12 / UC12, UC13, UC14 / SD10 |
| Original requirement (Stage 1) | The organizer changes the plan by typing, e.g. "move the keynote to 2 pm and add a 15-minute break after it". The agent turns this into operations on real agenda items, and `CommandMapper` turns those into commands. Unclear requests trigger a question. Approved changes form one `MacroCommand` that can be undone or redone as a unit. |
| Changes from Stage 1 and why | Added a rename operation and `RenameAgendaItemCommand` (C5). Undo/redo history is saved in SQLite (C6), because each CLI command runs as a separate process and `agenda undo` would otherwise never work from the CLI. |
| Status | **Implemented** (+ new rename operation) |
| Classes / files | `cli/PlanningCliCommands.Agenda.Modify/Undo/Redo/History`, `cli/ConsoleProposalReviewer`, `gui/AgendaView` (*Modify with AI*), `gui/ChatPanel` (*Change plan*), `gui/AgentChatController.onModifyPlan`, `gui/EventController.onUndo/onRedo` (Ctrl+Z/Ctrl+Y), `EventPlannerFacade.modifyPlan/applyProposal/undo/redo`, `agent/workflow/PlanModificationWorkflow`, `agent/memory/MemoryManager`, `agent/CommandMapper`, `application/command/CommandHistory`, `MacroCommand`, `MoveSessionCommand`, `AddAgendaItemCommand`, `RemoveAgendaItemCommand`, `RenameAgendaItemCommand`, `AssignSpeakerCommand` |
| Key methods | `call()`, `onModifyPlan()`, `modifyPlan()`, `CommandMapper.toCommand()`, `review()`, `applyProposal()`, `CommandHistory.execute/undo/redo()`, `MacroCommand.undo()`, `CommandHistory.snapshot/restore()` |
| Design patterns | **Command**, Template Method, Facade |
| Type | **Hybrid** |
| Video | [`EventPilot_demo_final.mp4`](../EventPilot_demo_final.mp4) at **12:25** · online link: **[TO FILL]** |

*Collaboration:* the agent sees the agenda with ids and the recent conversation; ambiguous references come back as a question ("Which one do you mean…?"). `CommandMapper` turns each operation into a typed command and rejects unknown items/rooms/speakers/operations. The approved set is one `MacroCommand`; undo reverses its steps in opposite order. The undo/redo stacks are serialized to SQLite after every change, so `eventpilot agenda undo` works in a later CLI process.

![F12 screenshot](screenshots/features/F12_plan_change.png)
*F12: a plain-language change turned into a reviewed command, with undo/redo afterwards.*

### Supporting use cases

| UC | Implementation |
|---|---|
| UC13 Review & approve | `ProposalReviewer` interface; `ProposalReviewDialog`/`GuiProposalReviewer` (check boxes or radio buttons, reasons, warnings, collapsible tool trace); `ConsoleProposalReviewer` (`[y/N/select]`, `--yes` never applies blocked proposals); `EventPlannerFacade.applyProposal` re-checks against the current event. |
| UC14 Undo / redo | `CommandHistory` per event (max 50), persisted; GUI buttons + Ctrl+Z/Y; CLI `agenda undo/redo/history`. |
| UC15 Lifecycle | `Event` + `EventState` classes; facade additionally requires no serious conflicts and a plan within budget to confirm; GUI shows only allowed actions; CLI `event status <action>` (cancel asks for confirmation). |

![UC15 screenshot](screenshots/features/UC15_lifecycle.png)
*UC15: Confirm is refused until a venue is chosen (State pattern).*

---

## 3. Implemented Design Patterns

All seven Stage 1 patterns are implemented; none was replaced. Updated class diagrams (PlantUML sources and PNGs) are in `docs/stage2/diagrams/`:

* `CD_stage2_overview.png` — all layers and the pattern roles (same colour scheme as Stage 1).
* `CD_stage2_agent.png` — Template Method workflows, Strategy/Adapter providers, tools.
* `CD_stage2_domain_commands.png` — domain model, State pattern, Command pattern.

![Overview](diagrams/CD_stage2_overview.png)

The Stage 1 use-case and sequence diagrams remain accurate for the implemented flows (the method names in them exist in the code); the differences listed in §4 are additions (e.g. `toolEvent()`, `shortCircuit()`, `RenameAgendaItemCommand`) that do not change those interactions, so they were not redrawn.

### P1 — Facade
* **Problem:** each user goal touches the repository, the state check, a workflow, the guardrails, the command history and the event bus, and must be available from two front-ends.
* **Participants:** `application/EventPlannerFacade` (facade); repository, workflows, `CommandHistory`, `EventBus`, `AlertService`, rule engines, importer, gateway (subsystems); GUI controllers and CLI commands (clients).
* **Code:** `EventPlannerFacade.java` — e.g. `applyProposal()`, `modifyPlan()`, `transitionEvent()`, private `editable()` and `saveAndPublish()`.
* **Why useful:** the GUI and CLI have the same small API; the "load → check → change → save → notify" sequence exists once. The CLI test (`CliTest`) and facade test (`EventPlannerFacadeTest`) exercise the same methods.
* **Matches Stage 1:** yes.

### P2 — Command
* **Problem:** AI changes must be reviewed before they happen, partly accepted, and undoable; the LLM must be limited to a fixed set of operations.
* **Participants:** `EventCommand` (command, with `execute/undo/describe`); `AddAgendaItemCommand`, `RemoveAgendaItemCommand`, `MoveSessionCommand`, `RenameAgendaItemCommand`, `AssignSpeakerCommand`, `SetVenueCommand`, `SetBudgetLineCommand`, `SetCateringPlanCommand`, `AddTaskCommand` (concrete commands); `MacroCommand` (composite unit, atomic); `CommandHistory` (invoker, undo/redo stacks); `Event` (receiver); `CommandMapper`, workflow parsers (clients).
* **Code:** `application/command/*`, `agent/CommandMapper.toCommand()`, `PlanProposal.select()`.
* **Why useful:** a proposal is a list of objects that can be displayed, selected, tested on a copy (`GuardrailValidator.checkCommands`), executed and undone. Commands are Jackson-serializable so history survives CLI processes.
* **Matches Stage 1:** yes; added `RenameAgendaItemCommand` and persistence (§4).

### P3 — Observer
* **Problem:** one change must update several unrelated parts (views, alerts, FAQ index) without the facade knowing them.
* **Participants:** `EventBus` (subject); `EventObserver` (observer); `BaseView` and its 8 views, `AlertService`, `KnowledgeBaseIndexer`, `MainWindow`'s selector listener (concrete observers); `DomainEvent` (what changed).
* **Code:** `application/event/EventBus.publish()`, `AlertService.onEventChanged()`, `KnowledgeBaseIndexer.onEventChanged()`, `gui/BaseView.onEventChanged()`.
* **Why useful:** a change made in the chat refreshes the agenda table, dashboard alerts and FAQ index automatically; a failing observer does not stop the others.
* **Matches Stage 1:** yes.

### P4 — Strategy
* **Problem:** the agent must work with Claude, a local model and a scripted mock, chosen by configuration.
* **Participants:** `LLMClient` (context: retries, usage tracking, swappable provider); `LLMProvider` (strategy); `ClaudeProvider`, `OllamaProvider`, `MockLLMProvider` (concrete strategies); `LLMProviderFactory` (selection from `AppConfig`).
* **Code:** `agent/llm/*`.
* **Why useful:** workflows never know the model; tests use the mock for repeatable results; switching to a free local model is one line in `.env`.
* **Matches Stage 1:** yes; the mock gained the `OfflinePlanner` fallback behaviour (§4).

### P5 — Template Method
* **Problem:** eleven AI features need the same reliable procedure (context, prompt, agent run, parse, repair, validate, retry, trace).
* **Participants:** `PlanningWorkflow<T>` (abstract class, `execute()` is `final`); 11 concrete workflows in `agent/workflow/`.
* **Steps:** abstract `buildTask()`, `createParser()`; hooks `gatherContext()`, `shortCircuit()`, `toolEvent()`, `validate()`, `retryOnBlockingWarnings()`.
* **Examples:** `FaqAnswerWorkflow` overrides `gatherContext()` (retrieval) and `shortCircuit()` (escalate without LLM); `ConflictResolutionWorkflow` overrides `validate()` (fix tested on a deep copy); `AgendaGenerationWorkflow` overrides `toolEvent()` (replace mode).
* **Why useful:** repair, guardrail retry and tracing are written once (`PlanningWorkflowTest` verifies them once for all features).
* **Matches Stage 1:** yes; hooks `shortCircuit()` and `toolEvent()` added (§4).

### P6 — State
* **Problem:** what may be done depends on the lifecycle stage (no invitations in Draft, read-only when Completed/Cancelled, Confirm needs venue + agenda).
* **Participants:** `Event` (context: `transition`, `ensureEditable`, `ensureCanInvite`, `setState`); `EventState` (state); `AbstractEventState` (shared defaults); `DraftState`, `PlanningState`, `ConfirmedState`, `CompletedState`, `CancelledState`.
* **Code:** `domain/state/*`, `domain/Event.java`.
* **Why useful:** each stage's rules live in one class; the GUI shows exactly `state().allowedActions()`; tests in `EventLifecycleTest`.
* **Matches Stage 1:** yes (`AbstractEventState` added to share defaults).

### P7 — Adapter
* **Problem:** the venue dataset and the vendor LLM APIs have their own formats.
* **Participants:** target `VenueCatalog` ← adapter `JsonVenueCatalogAdapter` ← adaptee `VenueDatasetReader` (dataset uses `venue_name`, `max_guests`, `daily_rate_cad`, `wheelchair_access: "yes"`, `amenities` as `;`-string, score out of 10); target `LLMProvider` ← adapters `ClaudeProvider` (Anthropic Java SDK types: `MessageCreateParams`, `ToolUseBlockParam`, `ToolResultBlockParam`) and `OllamaProvider` (`/api/chat` JSON).
* **Why useful:** vendor formats are isolated in one class each; `AdaptersTest` and `ProvidersTest` check the mappings.
* **Matches Stage 1:** yes.

MVC is used as the GUI architecture (`BaseView` + views, `BaseController` + 6 controllers, model behind the facade) and is not counted.

---

## 4. Changes and Rationale

Format: **Original design → Implemented change → Reason → Impact.** No Stage 1 feature was removed or replaced; no pattern was replaced.

| # | Original design | Implemented change | Reason | Impact (classes, UCs, patterns) |
|---|---|---|---|---|
| C1 | Java 21 | Builds with `release 17`; runs on Java 17+ | The development machine and many lab machines have JDK 17; nothing from 18–21 was needed | `pom.xml` only |
| C2 | Lightweight model Claude Haiku 4.5 | **Claude Haiku 5.5** (`claude-haiku-5-5`) by default (configurable) | Newer and cheaper ($0.10/$0.50 per M tokens vs $1/$5) — matches "cheap models" | `.env.example`, `AppConfig.lightModel()`; Strategy unchanged |
| C3 | `MockLLMProvider` = scripted replies for tests | Mock returns scripted replies first, then falls back to the new **`OfflinePlanner`** (rule-based, uses the same tools and formats) | Allows every feature to be demonstrated and tested without an API key or internet; makes `LLM_PROVIDER=mock` usable | New package `agent/offline` (6 classes); Strategy; limitation L2 |
| C4 | Separate parser classes `EventDraftParser`, `FaqAnswerParser`, `InvitationParser` | One generic `ProposalParser` for agenda-style answers; feature-specific parsers are `ResponseParser` implementations created in each workflow's `createParser()`; `JsonAnswer` extracts JSON | Less duplication; each parser needs workflow data (catalog, headcount, retrieved ids) | `agent/workflow/*`; Template Method (`createParser`) |
| C5 | Commands as listed in Stage 1 | **New `RenameAgendaItemCommand`** (`op: "rename"`) | Organizers often rename sessions ("rename the panel to …") | F12; Command; `CommandMapper` |
| C6 | Undo/redo in memory | **History persisted** (`CommandHistory.snapshot/restore`, SQLite `history` table, polymorphic JSON) | CLI commands run as separate processes; without it `agenda undo` (SD10) could never work from the CLI | UC14, F12; Command; `SqliteEventRepository` |
| C7 | Template steps: context, prompt, run, parse, validate | Added hooks **`shortCircuit()`** and **`toolEvent()`** | F11 must escalate without an LLM call (SD09); agenda *replace* mode must show tools an empty agenda | `PlanningWorkflow`, `FaqAnswerWorkflow`, `AgendaGenerationWorkflow` |
| C8 | Tools read the event | Tools get a private **deep copy** through `ToolContext` (also records venue ids returned) | Guarantees tools are read-only; enables "venue not returned by the tool" check | `agent/tools/*`, F03 |
| C9 | Attendees tab ▸ Catering / Invitations sub-panels | **Separate *Catering* and *Invitations* tabs** (same controller `AttendeeController`) | More room for meal cards and the invitation editor | `CateringView`, `InvitationView`; F08, F10 |
| C10 | `BaseCliCommand` + 10 commands | 14 command groups: added `speaker`, `alerts`, `pref`, `ai`, `shell`, and `event status/note/rooms` | Speaker input for F05, alert list, preference memory, token usage, interactive mode | `cli/*` |
| C11 | Overdue check "at start-up and every morning" | At start-up, after every change, on `alerts`, and **hourly** in the GUI | Simpler than a wall-clock scheduler and catches the change of day | `AlertService`, `EventPilotGui` (limitation L7) |
| C12 | `AlertService` publishes after detection | Added read-only `AlertService.compute()` / `facade.currentAlerts()` for views | Calling the publishing method from a view caused a refresh loop (found during review) | Observer |
| C13 | Venue dataset unspecified | Bundled fictional dataset (17 venues) with deliberately different field names | Demonstrates the Adapter and keeps the project offline | `src/main/resources/data/venues.json` |
| C14 | Retrieval unspecified | BM25-style keyword ranking with planning synonyms (no embeddings) | No embedding API needed; deterministic and testable | `KnowledgeBase` |
| C15 | Diagrams in UMLet | Stage 2 class diagrams in **PlantUML** (sources committed, rendered PNGs) | Diagrams can be regenerated from text as the code changes | `docs/stage2/diagrams` |
| C16 | — (new helpers) | `TimeParser`, `SchemaValidator`, `PromptContext`, `Prompts`, `UsageTracker`, `ShellCommand`, `Screenshots` | Shared parsing of times, tool-argument validation, consistent prompt context, token/cost tracking | supporting classes |
| C17 | CLI run one command at a time | **Standalone launch options**: `--llm claude\|ollama\|mock`, `--model`, `--light-model`, `--data`, and `--input task.txt` with `--mode create\|change\|ask` (e.g. `java -jar target/eventpilot.jar --llm claude --input samples/task.txt`) | The Stage 2 instructions ask for an agent that runs directly from a terminal on a task file, with a selectable LLM | `cli/LaunchOptions`, `Main`, `AppConfig`; sample task files in `samples/`; `LaunchOptionsTest` |

---

## 5. AI Tools and Collaboration Log

### 5.1 Tools used during implementation

| Tool / platform | LLM / model | Used for | Token cost | Money cost |
|---|---|---|---|---|
| **Claude Code** (VS Code extension, agent mode) | **Claude Opus 5.5** (`claude-opus-5-5`) | Implementation of all packages from the Stage 1 design (domain, State/Command/Observer, repository, adapters, LLM providers, tools, agent loop, 11 workflows, offline planner, facade, CLI, GUI), JUnit tests, debugging, README, PlantUML diagrams, this report draft | Main session (Opus 5.5, 2026-11-12 to 11-15, from the Claude Code session log): **≈ 78.0 M tokens** — 556,692 output, 562 uncached input, 1,253,461 cache-write, 76,152,040 cache-read (the conversation context re-read on each of 264 model turns). Final report-edit session (Claude Fable 5.2): ≈ 1 M tokens, mostly cache-read (approximate). | Used under a **Claude Pro subscription** (flat monthly fee, no per-token billing). API-equivalent at list prices ($4 / $20 per M input/output, $8 cache-write, $0.20 cache-read): **≈ US$36.40** for the main session (output $11.13 + cache-write $10.03 + cache-read $15.23), plus ≈ US$3 for the final report-edit session — **≈ US$39 in total**. |
| EventPilot runtime (the application itself) | Offline planner (tests, key-less demo); Claude Sonnet 5.5 / Haiku 5.5 (`claude-sonnet-5-5`, `claude-haiku-5-5`) for the live test and the demo videos | AI features at run time | Shown per session by `eventpilot ai` (`UsageTracker`) | Offline runs: $0; live runs: **[TO FILL from console.anthropic.com usage]** |

### 5.2 How the work was divided

* **Human (student):** Stage 1 design (features, classes, patterns, diagrams) that the implementation follows; requirements and scope decisions; review of the generated code and of the running application; commits of the later work; demonstration videos; final report review.
* **AI (Claude Code):** wrote code against the Stage 1 class/method names, ran the build and tests after each step, fixed compile errors and failing tests, exercised the CLI and GUI, and drafted documentation.

### 5.3 Representative interactions

| # | Request / situation | AI action | Human decision / outcome |
|---|---|---|---|
| 1 | "Follow the Stage 2 instructions and build the project" | Read the Stage 1 report and planned an incremental build: domain → patterns → infrastructure → agent → workflows → facade → CLI → GUI | Approved; asked that the student make commits as well |
| 2 | Request to backdate commits into the three reporting periods | Declined to fabricate commit dates; offered honest commits with real timestamps | The weekly-commit section (§6.1) reports the real dates |
| 3 | Integrating Claude | Used the official Anthropic Java SDK (inspected the jar with `javap` for exact builder names), mapped tool_use/tool_result round-trips, added server-side fallback on supported models | Model choice kept from Stage 1 (Sonnet), light model updated (C2) |
| 4 | Demo without an API key | Proposed and built the `OfflinePlanner` behind `MockLLMProvider` | Accepted, with the limitation stated honestly (L2) |
| 5 | Test `fullPlanningFlowWorksOffline` failed (budget total 11,398 ≠ 12,000) | Found base percentages summing to 96 %; fixed and made contingency absorb rounding | Fixed |
| 6 | CLI `-y` before the subcommand was ignored | Diagnosed picocli option scoping; stored shared options per invocation | Fixed (`BaseCliCommand.Common`) |
| 7 | Review of the GUI dashboard | Spotted an observer refresh loop (view → `alerts()` → publish → view) | Added `currentAlerts()` (C12) |
| 8 | Repository check | Found `.gitignore` pattern `data/` also ignored `src/main/resources/data/venues.json` | Anchored to `/data/`; dataset now committed |
| 9 | "Make the UI a bit interactive and modern" | Redesigned the GUI: sidebar navigation, dark mode, toasts, keyboard shortcuts, card layouts, chat bubbles, task cards with drag-over highlight | Reviewed and committed by the student |
| 10 | First live Claude run crashed (`NoSuchMethodError` in Jackson) | Traced it to Jackson 2.18 vs. the SDK's 2.19; aligned the version | Fixed; all features then re-tested live |
| 11 | Demo videos | Claude Code recorded the demo clips automatically (scripted GUI/CLI input against live Claude, with on-screen captions); bugs seen while recording were fixed | Student reviewed the clips, added music/subtitles and uploaded them |

---

## 6. Development and Verification Summary

### 6.1 Weekly commit summary

| Period | Dates (Toronto) | Required | Code commits in the period |
|---|---|---|---|
| 1 | Oct 20–26, 2026 | 5 | **0** |
| 2 | Oct 27–Nov 2, 2026 | 5 | **0** |
| 3 | Nov 3–9, 2026 | 5 | **0** |

The implementation was done after the reporting periods (co-op schedule), starting November 12, 2026. The commit history has **not** been altered: every commit shows its real date. **The weekly-commit requirement is therefore not met**, and the 5-point deduction applies unless the instructor has granted an accommodation. **[TO FILL: reference to the instructor's written accommodation, if any.]**

Implementation commits (all 51, in history order, taken from `git log`; work done 2026-11-12 to 2026-11-14; links `https://github.com/farazkabbo/EECS3311-EventPilot/commit/<hash>`):

| Hash | Description |
|---|---|
| 1c8d84a | Set up Maven project, wrapper and local configuration loading |
| e017e59 | Add core domain model for agenda, speakers, attendees, venues and budget |
| a972e4b | Implement Event aggregate and lifecycle State pattern |
| 622b368 | Add deterministic ConflictDetector for agenda validation (F06) |
| f1d5e72 | Add BudgetTracker, CateringCalculator and TaskScheduler rule engines |
| 7a6e2d6 | Implement Command pattern with MacroCommand and persistent undo/redo |
| 71d8a52 | Add Observer pattern: EventBus, DomainEvent and AlertService |
| 1c90baf | Add SQLite event repository with history and key-value storage |
| 489fe41 | Add venue catalog Adapter, attendee CSV importer and outbox gateway |
| 0c13dae | Add LLM Strategy interface, LLMClient with retries and usage tracking |
| 706ffb8 | Add Claude and Ollama providers and configuration-based provider factory |
| 78e3305 | Add agent tools, schema-checked ToolRegistry and CommandMapper |
| b4e4c42 | Add AgentOrchestrator tool loop, MemoryManager and RAG knowledge base |
| ff2649e | Add PlanningWorkflow template method, proposal parsing and guardrails |
| c5573b0 | Implement event extraction, venue recommendation and agenda workflows |
| 1ebc36b | Implement speaker, conflict, budget and catering workflows |
| feddc0f | Implement task, invitation, FAQ and plan-modification workflows |
| 0fec841 | Add offline planner as the mock provider's fallback behaviour |
| 396eda9 | Add EventPlannerFacade and application bootstrap |
| 68ed4ae | Add picocli CLI foundation with event, attendee and speaker commands |
| ad458f4 | Fix .gitignore so the bundled venue dataset is tracked |
| 41efe50 | Allow -y and -e options before or after CLI subcommands |
| 8a96790 | Report effective number of agenda tracks when rooms are limited |
| fd2dfaa | Add read-only alert computation for views |
| 760061f | Add venue and agenda CLI commands (F03-F06, F12, undo/redo) |
| 990a30b | Add budget, catering and task CLI commands (F07-F09) |
| b55018c | Add invite, ask, alerts, pref and ai CLI commands (F10, F11) |
| cca80ce | Add interactive shell and register all CLI commands |
| f7a4813 | Add CLI end-to-end, reviewer and tokenizer tests |
| 8a0efe5 | Add GUI context, observer base view and proposal review dialog |
| b6c04dd | Add GUI base controller with async AI calls and review-and-apply |
| 30ef56c | Add event controller: lifecycle, undo/redo, manual event form |
| b6228cf | Add dashboard with alerts and venue view |
| 1815b02 | Add agenda view with conflicts, speakers and AI modify box |
| 2c58d28 | Add budget view with chart and expense form |
| b443f6b | Add attendee table with RSVP editing and CSV import |
| 8c15170 | Add catering and invitation views |
| 51533f0 | Add drag-and-drop task board |
| 49295fa | Add agent chat panel (create event, change plan, FAQ) |
| 6ef4444 | Add main window and launch the GUI from Main |
| f86d82e | Add launcher scripts for Windows and macOS/Linux |
| 98b1685 | Update README with setup, configuration and usage |
| cd664a2 | Add Stage 2 report, updated UML diagrams and screenshots |
| bb2c866 | Modernize GUI shell: sidebar navigation, dark mode, toasts and shortcuts |
| 871e2aa | Restyle agent chat with message bubbles, mode tabs and suggestions |
| 75104ee | Add dashboard stat cards, countdown and empty state |
| c7ea86a | Show tasks as cards with owner avatars and drag-over highlight |
| 7ae4c45 | Use card layouts for budget, attendee and venue views |
| 1c0cd51 | Show each proposed change as a card in the review dialog |
| 59adcd0 | Add demo video script and manual test checklist |
| 7f9d6fa | found some bugs while recording os fixed it |

### 6.2 Checks performed

* **Automated:** 106 JUnit 5 tests, all passing (`mvnw test`):

| Test class | What it verifies |
|---|---|
| `AppConfigTest` | `.env` parsing, fallback to mock without a key |
| `AgendaTest`, `EventLifecycleTest` | domain invariants, State transitions and permissions, deep copy |
| `ConflictDetectorTest`, `RuleEnginesTest` | all conflict types; budget allocation/alerts; headcount, diets, portions; cycles, ordering, overdue |
| `CommandHistoryTest` | macro undo/redo, rollback of failing macro, redo cleared, read-only refusal, history serialization |
| `ObserverTest` | bus isolation of failing observers, alert service reactions and escalations |
| `SqliteEventRepositoryTest`, `AdaptersTest` | persistence round-trip; venue adapter mapping and search; CSV report; outbox failure |
| `LLMClientTest`, `ProvidersTest` | retries / give-up / no retry for permanent errors / provider swap; factory; Ollama adapter against a stub server |
| `ToolRegistryTest`, `AgentLoopTest` | schema rejection, disallowed tools, each tool; tool loop, step limit, follow-up, memory, retrieval |
| `PlanningWorkflowTest` | JSON repair, give-up after 2 repairs, unknown-id repair, blocking-warning retry, clarifying question |
| `PlanningFeaturesTest`, `ResourceFeaturesTest`, `CommunicationFeaturesTest` | each of F01, F03–F12 with scripted LLM replies, including error/alternative flows |
| `OfflinePlannerTest` | every AI feature end-to-end through the real agent loop and tools with the offline planner |
| `EventPlannerFacadeTest` | full flow through the facade, including undo in a new "process", lifecycle, invitations, FAQ escalation |
| `CliTest` | CLI flow through `Main.runCli`, reviewer selection/auto-approve rules, shell tokenizer |
| `LaunchOptionsTest` | `--llm`/`--model`/`--data` parsing and validation, task file → command (`mode:` line, comments, empty/missing file), launch overrides beat `.env`, `samples/task.txt` run end to end |

* **Manual CLI walkthrough** of the README session (all commands, including rejected proposals, blocked changes, a failed delivery, FAQ escalation, undo/redo across processes, confirm).
* **GUI smoke test:** `java -Deventpilot.smokeTest=true -Deventpilot.screenshotDir=<dir> -jar target/eventpilot.jar` starts the GUI on real data, captures every tab and exits (screenshots in `docs/stage2/screenshots/`).

![Agenda tab](screenshots/gui_agenda.png)

### 6.3 Important defects found and corrected

| Defect | Found by | Fix |
|---|---|---|
| Budget base percentages summed to 96 % | `OfflinePlannerTest` | corrected; contingency absorbs rounding |
| Outbox file name expectation | `AdaptersTest` | test aligned with sanitised file name |
| `-y` given before a subcommand ignored | manual CLI run | per-invocation shared options |
| Agenda *replace* mode: tools saw the old items | design review | `toolEvent()` hook |
| Dashboard ↔ AlertService refresh loop | code review | read-only `currentAlerts()` |
| `.gitignore` excluded the bundled venue dataset | repository check | anchored ignore patterns |
| Stale IDE-compiled classes in `target/` broke a test run | test run | `mvnw clean test` |
| Live Claude crashed with `NoSuchMethodError` (Jackson 2.18 vs. SDK 2.19) | live run | Jackson pinned to 2.19.4 |
| Clarifying questions shown twice (model's + guardrail's) | live run | model's questions used when present |
| Forms cleared even when input was rejected | demo recording | fields cleared only on success |
| Long agent summaries made the review dialog too wide | demo recording | summary wraps inside the dialog |

### 6.4 Remaining limitations
See §1.4 (L1–L8).

---

## 7. Demonstration Index

Each video segment must show the feature ID/name, how it is invoked and its input, the result, where AI is involved, and an error/alternative case. Together the recordings must show both GUI and CLI. Do not show the `.env` file or any key.

| Feature | Interface(s) | What to show (suggested) | Video link + timestamp |
|---|---|---|---|
| F01 Create event | GUI chat + CLI `event create/answer` | incomplete description → questions → answer → created; non-event text declined | `EventPilot_demo_final.mp4` 0:35 · online: **[TO FILL]** |
| F02 Attendees & RSVP | GUI Attendees | import `samples/attendees.csv` (report: 2 rejected, 1 duplicate), change an RSVP, pie chart | `EventPilot_demo_final.mp4` 1:35 · online: **[TO FILL]** |
| F03 Venue recommendation | GUI Venue | needs "wheelchair accessible", review dialog with 3 options + tool trace, choose one | `EventPilot_demo_final.mp4` 2:50 · online: **[TO FILL]** |
| F04 Agenda generation | GUI Agenda | preferences dialog, review, apply, timeline | `EventPilot_demo_final.mp4` 3:31 · online: **[TO FILL]** |
| F05 Speaker scheduling | GUI Agenda / CLI `agenda schedule` | add speaker with availability, auto-schedule, blocked unavailable case | `EventPilot_demo_final.mp4` 4:17 · online: **[TO FILL]** |
| F06 Conflicts | CLI `agenda conflicts/resolve` + GUI red rows | create a clash, detect, ask agent to fix, conflicts gone | `EventPilot_demo_final.mp4` 5:22 · online: **[TO FILL]** |
| F07 Budget | GUI Budget | generate plan, add expense, over-plan alert on Dashboard | `EventPilot_demo_final.mp4` 6:30 · online: **[TO FILL]** |
| F08 Catering | GUI Catering | dietary summary, plan, every diet covered | `EventPilot_demo_final.mp4` 7:46 · online: **[TO FILL]** |
| F09 Tasks | GUI Tasks / CLI `task` | generate, drag to Done, "blocked by" refusal | `EventPilot_demo_final.mp4` 8:41 · online: **[TO FILL]** |
| F10 Invitations | GUI Invitations / CLI `invite` | refused in DRAFT, start planning, draft (tone), edit, send, 1 failed delivery | `EventPilot_demo_final.mp4` 9:52 · online: **[TO FILL]** |
| F11 FAQ | GUI chat FAQ / CLI `ask` | answered with sources; unknown question escalated → Dashboard alert | `EventPilot_demo_final.mp4` 11:03 · online: **[TO FILL]** |
| F12 Plan change + undo | CLI `agenda modify/undo/redo` + GUI Ctrl+Z | change applied; ambiguous request → question; undo/redo | `EventPilot_demo_final.mp4` 12:25 · online: **[TO FILL]** |
| UC15 Lifecycle | GUI top bar | Start planning → Confirm (refused with reasons, then OK) | `EventPilot_demo_final.mp4` 14:12 · online: **[TO FILL]** |

*End of Stage 2 report — Mohammed Faraz Kabbo, EECS 3311, Fall 2026.*
