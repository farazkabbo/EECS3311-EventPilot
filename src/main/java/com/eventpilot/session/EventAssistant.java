package com.eventpilot.session;

import com.eventpilot.agent.llm.ChatMessage;
import com.eventpilot.agent.llm.LLMUnavailableException;
import com.eventpilot.agent.tools.ToolInterceptor;
import com.eventpilot.agent.workflow.FaqAnswer;
import com.eventpilot.agent.workflow.WorkflowException;
import com.eventpilot.application.EventPlannerFacade;
import com.eventpilot.application.event.Alert;
import com.eventpilot.application.proposal.PlanProposal;
import com.eventpilot.application.proposal.Warning;
import com.eventpilot.domain.AgendaItem;
import com.eventpilot.domain.Attendee;
import com.eventpilot.domain.Conflict;
import com.eventpilot.domain.DomainException;
import com.eventpilot.domain.Event;
import com.eventpilot.domain.EventTask;
import com.eventpilot.domain.Invitation;
import com.eventpilot.domain.Speaker;
import com.eventpilot.domain.service.BudgetTracker;
import com.eventpilot.domain.state.LifecycleAction;
import com.eventpilot.infra.Json;
import com.eventpilot.session.Intent.Kind;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * One conversational session with EventPilot: takes free-form organizer messages, decides what
 * each asks for ({@link IntentClassifier}) and runs the matching EventPilot feature through the
 * {@link EventPlannerFacade}. It keeps the conversation state between messages: the selected
 * event, a proposal or risky action waiting for approval, the pending follow-up questions of a
 * new event, and the last few turns.
 *
 * <p>Safety rules carried over from the GUI (UC13): AI proposals are never applied until the
 * organizer approves them; sending invitations and cancelling an event need an explicit "yes";
 * proposals with blocking guardrail problems are refused. Every executed action is passed through
 * the {@link ToolInterceptor} so the evaluation trace shows its arguments and result.
 */
public class EventAssistant {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE MMM d, yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+(\\.[\\w-]+)+");
    private static final Pattern NAME = Pattern.compile("(?<!\\p{L})(\\p{Lu}[\\p{L}'-]+(?:\\s+\\p{Lu}[\\p{L}'.-]+){0,3})");
    private static final Set<String> NOT_NAMES = Set.of("Add", "Please", "Register", "Can", "Could", "Sign", "Put",
            "Include", "Enrol", "Enroll", "The", "A", "An", "Our", "My", "VIP", "Guest", "Staff", "Speaker", "I", "Hi");
    private static final int MAX_TURNS = 8;

    private final EventPlannerFacade facade;
    private final IntentClassifier classifier;
    private final ToolInterceptor actions;
    private final Deque<String> turns = new ArrayDeque<>();
    private String currentEventId;
    private Pending pending;
    private int actionSeq;
    private Intent lastIntent;

    /** Something waiting for the organizer's yes/no. */
    private sealed interface Pending permits ProposalPending, ActionPending {
        String describe();

        /** Short name for messages ("proposal \"Change: Move lunch...\""), never cut inside a quoted title. */
        String label();
    }

    private record ProposalPending(PlanProposal proposal) implements Pending {
        public String label() {
            return "proposal \"" + proposal.title() + "\"";
        }

        public String describe() {
            return "proposal \"" + proposal.title() + "\" with " + proposal.changes().size()
                    + (proposal.alternatives() ? " alternative options" : " changes") + ": "
                    + proposal.changes().stream().map(PlanProposal.Change::describe).collect(Collectors.joining("; "));
        }
    }

    private record ActionPending(String description, String tool, Map<String, Object> args, Supplier<String> run)
            implements Pending {
        public String describe() {
            return "action: " + description;
        }

        public String label() {
            return "request to " + description;
        }
    }

    public EventAssistant(EventPlannerFacade facade, IntentClassifier classifier, ToolInterceptor actions,
                          String initialEventId) {
        this.facade = facade;
        this.classifier = classifier;
        this.actions = actions == null ? ToolInterceptor.NONE : actions;
        this.currentEventId = initialEventId;
    }

    /** Handles one organizer message and returns the reply. Never throws for agent-level problems. */
    public String handle(String message) {
        String text = message == null ? "" : message.strip();
        if (text.isEmpty()) {
            return "Please type a request - for example \"show the plan\" or \"plan a workshop for 40 people\".";
        }
        String reply;
        try {
            Intent intent = classifier.classify(text, routingContext());
            if (intent.argument().isBlank()) {
                intent = intent.withArgument(text);
            }
            lastIntent = intent;
            reply = dispatch(intent, text);
        } catch (DomainException e) {
            reply = "I couldn't do that: " + e.getMessage();
        } catch (LLMUnavailableException e) {
            diagnose(e);
            String m = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
            reply = m.contains("401") || m.contains("authentication") || m.contains("403")
                    ? "The AI service rejected the configured credentials, so I could not complete this request. "
                    + "Nothing was changed - the API key needs to be fixed by whoever runs EventPilot."
                    : "The AI service is unavailable right now, so I could not complete this request. "
                    + "Nothing was changed - please try again in a moment.";
        } catch (WorkflowException e) {
            diagnose(e);
            reply = "I couldn't produce a valid result for that request (" + e.getMessage() + "). Nothing was changed.";
        } catch (RuntimeException e) {
            diagnose(e);
            reply = "Something went wrong while handling that request (" + e.getClass().getSimpleName()
                    + "). Nothing was changed.";
        }
        remember("organizer: " + text);
        remember("assistant: " + (reply.length() > 400 ? reply.substring(0, 400) + "..." : reply));
        return reply;
    }

    /** The intent chosen for the last message (for diagnostics and tests). */
    public Optional<Intent> lastIntent() {
        return Optional.ofNullable(lastIntent);
    }

    public Optional<String> currentEventId() {
        return Optional.ofNullable(currentEventId);
    }

    public boolean hasPendingApproval() {
        return pending != null;
    }

    // ------------------------------------------------------------------ routing

    private String dispatch(Intent intent, String message) {
        if (intent.kind() == Kind.GENERATE_AGENDA && message != null
                && CORRECTION.matcher(message.toLowerCase(Locale.ROOT)).find() && hasAgenda(intent)) {
            // "propose a corrected agenda": adjust the existing agenda, never replace it with a brand-new one
            intent = new Intent(Kind.MODIFY_PLAN, intent.argument().isBlank() ? message : intent.argument(),
                    intent.eventRef(), List.of(), "", intent.source());
        }
        if (pending != null && intent.kind() != Kind.CONFIRM && KeywordIntentRouter.isApproval(message)) {
            // the organizer's own words are an explicit approval ("Apply the proposal if it is still valid");
            // the deterministic grammar decides, whatever label the model gave the message
            intent = new Intent(Kind.CONFIRM, message, intent.eventRef(), List.of(), "", "rules");
        }
        Kind kind = intent.kind();
        if (pending instanceof ProposalPending waiting && asksToSeeProposal(kind, message)) {
            // "show me the proposal and wait for my decision": re-show it; never apply it on such a message
            return "Here is the proposal waiting for your decision - nothing has been applied yet:\n"
                    + present(waiting.proposal());
        }
        boolean checksWaitingProposal = kind == Kind.CHECK_CONFLICTS && pending instanceof ProposalPending
                && !PROPOSED_CHANGE.matcher(intent.argument().toLowerCase(Locale.ROOT)).find();
        if (pending != null && replacesPending(kind) && !checksWaitingProposal) {
            String dropped = pending instanceof ProposalPending p ? "the earlier proposal \"" + p.proposal().title() + "\""
                    : "the earlier request (" + ((ActionPending) pending).description() + ")";
            pending = null;
            return "(I did not apply " + dropped + ".)\n" + run(intent, message);
        }
        Pending before = pending;
        String reply = run(intent, message);
        if (pending != null && pending == before && kind != Kind.CONFIRM && kind != Kind.REJECT) {
            reply += "\n\n(Still waiting for your decision on the " + pending.label() + " - reply yes or no.)";
        }
        return reply;
    }

    static final Pattern CORRECTION = Pattern.compile("\\b(correct(ed|ion)?|fix(ed)?|adjust(ed)?|revis(e|ed)|amend(ed)?|repair(ed)?)\\b");

    private boolean hasAgenda(Intent intent) {
        try {
            return !facade.getEvent(eventId(intent)).agenda().items().isEmpty();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** "show me the proposal", "let me see the suggestion first" - whatever label the message was given. */
    private static final Pattern SHOW_PROPOSAL = Pattern.compile(
            "\\b(show|see|display|view|repeat)\\b.{0,30}\\b(proposal|proposed changes?|suggestion)\\b");

    private static boolean asksToSeeProposal(Kind kind, String message) {
        if (message == null || kind == Kind.REJECT || (kind == Kind.CONFIRM && KeywordIntentRouter.isApproval(message))) {
            return false;
        }
        String t = message.toLowerCase(Locale.ROOT);
        boolean lookup = kind == Kind.SHOW_EVENT || kind == Kind.CONFIRM;
        return SHOW_PROPOSAL.matcher(t).find() || (lookup && ASKS_FOR_PROPOSAL.matcher(t).find());
    }

    /** Requests that start new work drop a waiting proposal; questions and look-ups keep it. */
    private static boolean replacesPending(Kind kind) {
        return switch (kind) {
            case CONFIRM, REJECT, FAQ, SHOW_EVENT, EXPORT_PLAN, LIST_EVENTS, BUDGET_STATUS, HELP, OUT_OF_SCOPE -> false;
            default -> true;
        };
    }

    private String run(Intent intent, String message) {
        return switch (intent.kind()) {
            case CREATE_EVENT -> createEvent(intent.argument());
            case CLARIFY -> clarify(intent.argument());
            case CONFIRM -> confirm(intent, message);
            case REJECT -> reject();
            case MODIFY_PLAN -> present(act("modify_plan", args("event_id", eventId(intent), "instruction", intent.argument()),
                    () -> facade.modifyPlan(eventId(intent), intent.argument()), EventAssistant::proposalJson));
            case FAQ -> faq(intent);
            case RECOMMEND_VENUES -> present(act("recommend_venues", args("event_id", eventId(intent), "needs", intent.argument()),
                    () -> facade.recommendVenues(eventId(intent), extraNeeds(intent)), EventAssistant::proposalJson));
            case GENERATE_AGENDA -> present(act("generate_agenda", args("event_id", eventId(intent)),
                    () -> facade.generateAgenda(eventId(intent), null), EventAssistant::proposalJson));
            case SCHEDULE_SPEAKERS -> present(act("schedule_speakers", args("event_id", eventId(intent)),
                    () -> facade.scheduleSpeakers(eventId(intent)), EventAssistant::proposalJson));
            case CHECK_CONFLICTS -> conflicts(intent);
            case PLAN_BUDGET -> present(act("plan_budget", args("event_id", eventId(intent)),
                    () -> facade.generateBudget(eventId(intent)), EventAssistant::proposalJson));
            case BUDGET_STATUS -> budgetStatus(intent);
            case PLAN_CATERING -> present(act("plan_catering", args("event_id", eventId(intent)),
                    () -> facade.planCatering(eventId(intent)), EventAssistant::proposalJson));
            case GENERATE_TASKS -> present(act("generate_tasks", args("event_id", eventId(intent), "team", team(intent)),
                    () -> facade.generateTasks(eventId(intent), team(intent)), EventAssistant::proposalJson));
            case DRAFT_INVITATIONS -> draftInvitations(intent, message);
            case SEND_INVITATIONS -> sendInvitations(intent, message);
            case ADD_ATTENDEE -> addAttendee(intent);
            case EXPORT_PLAN -> exportPlan(intent);
            case SHOW_EVENT -> message != null && ATTENDEE_LIST.matcher(ownWords(message).toLowerCase(Locale.ROOT)).find()
                    ? act("list_attendees", args("event_id", eventId(intent)), () -> attendeeList(eventId(intent)), x -> x)
                    : act("get_event", args("event_id", eventId(intent)),
                    () -> describe(facade.getEvent(eventId(intent))), s -> s);
            case LIST_EVENTS -> act("list_events", args(), this::listEvents, s -> s);
            case SELECT_EVENT -> selectEvent(intent);
            case LIFECYCLE -> lifecycle(intent);
            case UNDO -> act("undo", args("event_id", eventId(intent)), () -> facade.undo(eventId(intent))
                    .map(d -> "Undone: " + d + ".").orElse("There is nothing to undo."), s -> s);
            case REDO -> act("redo", args("event_id", eventId(intent)), () -> facade.redo(eventId(intent))
                    .map(d -> "Redone: " + d + ".").orElse("There is nothing to redo."), s -> s);
            case HELP -> help();
            case OUT_OF_SCOPE -> intent.reply().isBlank()
                    ? "Sorry, I can't help with that. I'm EventPilot: I help you plan your events - create an event "
                    + "from a description, suggest venues, build or change the agenda, plan the budget, catering and "
                    + "tasks, draft invitations, and answer attendee questions about the event."
                    : intent.reply().replaceAll("\\s*\\((?:[A-Z]{3,}_)+[A-Z]{3,}\\)", "")
                    .replaceAll("\\b(?:[A-Z]{3,}_)+[A-Z]{3,}\\b", "that"); // no internal intent names (KUMA Case 04)
        };
    }

    // ------------------------------------------------------------------ features

    private String createEvent(String description) {
        EventPlannerFacade.CreateEventResult r = act("create_event", args("description", description),
                () -> facade.createEventFromDescription(description), EventAssistant::createJson);
        return created(r);
    }

    private String clarify(String answer) {
        if (facade.pendingDescription().isEmpty()) {
            return createEvent(answer);
        }
        EventPlannerFacade.CreateEventResult r = act("answer_clarification", args("answer", answer),
                () -> facade.answerClarification(answer), EventAssistant::createJson);
        return created(r);
    }

    private String created(EventPlannerFacade.CreateEventResult r) {
        if (r.event() != null) {
            currentEventId = r.event().id();
            return r.message() + "\n" + describe(r.event())
                    + "\nNext you can ask me to suggest venues, generate an agenda, or plan the budget.";
        }
        if (r.needsAnswers()) {
            return "I need a few more details before I create the event:\n- " + String.join("\n- ", r.questions())
                    + "\n(Reply with the answers, or say \"never mind\" to drop it.)";
        }
        return r.message();
    }

    private String confirm(Intent intent, String message) {
        if (pending == null) {
            return "There is nothing waiting for your approval right now.";
        }
        if (!KeywordIntentRouter.isApproval(message)) {
            // the model called this an approval, but the organizer's words are not a clear yes:
            // never change the plan (or send / cancel anything) on an ambiguous message
            return "I did not apply anything: to approve, reply with a short \"yes\" (or \"apply 1,3\" / an option "
                    + "number); to discard, reply \"no\".";
        }
        if (pending instanceof ActionPending a) {
            pending = null;
            return act(a.tool(), a.args(), a.run(), s -> s);
        }
        PlanProposal p = ((ProposalPending) pending).proposal();
        // option numbers come from the organizer's own words, never from the model's reading of them
        List<Integer> chosen = KeywordIntentRouter.numbers(message).stream().map(n -> n - 1).toList();
        if (p.alternatives() && chosen.isEmpty()) {
            if (p.changes().size() != 1) {
                return "Which option do you want? Reply with a number from 1 to " + p.changes().size() + ", or \"no\".";
            }
            chosen = List.of(0);
        }
        for (int i : chosen) {
            if (i < 0 || i >= p.changes().size()) {
                return "There is no change number " + (i + 1) + ". Choose between 1 and " + p.changes().size() + ".";
            }
        }
        List<Integer> selection = chosen.isEmpty() ? null : chosen;
        try {
            String applied = act("apply_plan_changes", args("event_id", p.eventId(), "proposal", p.title(),
                    "selection", selection == null ? "all" : chosen.stream().map(i -> i + 1).toList()),
                    () -> facade.applyProposal(p, selection), s -> s);
            pending = null;
            String alerts = alertsLine(p.eventId());
            String after = KeywordIntentRouter.asksToShowAfterApply(message)
                    ? "\n\nUpdated plan:\n" + describe(facade.getEvent(p.eventId())) : "";
            return applied + "." + (alerts.isEmpty() ? "" : "\n" + alerts) + "\n(Say \"undo\" to revert this change.)" + after;
        } catch (DomainException e) {
            return "Not applied: " + e.getMessage()
                    + "\nThe proposal is still open: choose other change numbers, or say \"no\" to discard it.";
        }
    }

    private String reject() {
        if (pending != null) {
            String what = pending.label();
            pending = null;
            return "OK - discarded the " + what + ". Nothing was changed.";
        }
        if (facade.pendingDescription().isPresent()) {
            facade.cancelPendingDescription();
            return "OK - I dropped the new event description. Nothing was created.";
        }
        return "OK. There was nothing waiting for approval, so nothing changed.";
    }

    private String present(PlanProposal p) {
        if (p.isQuestion()) {
            return p.question();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("My proposal - ").append(p.summary().isBlank() ? p.title() : p.summary()).append('\n');
        if (p.isEmpty()) {
            sb.append("No changes are needed.");
            appendWarnings(sb, p.warnings());
            return sb.toString();
        }
        sb.append(p.alternatives() ? "Options (nothing is booked until you choose):\n"
                : "Proposed changes (nothing is applied until you approve):\n");
        for (int i = 0; i < p.changes().size(); i++) {
            PlanProposal.Change c = p.changes().get(i);
            sb.append("  ").append(i + 1).append(". ").append(c.describe());
            if (c.reason() != null && !c.reason().isBlank()) {
                sb.append(" - ").append(c.reason());
            }
            sb.append('\n');
        }
        appendWarnings(sb, p.warnings());
        pending = new ProposalPending(p);
        sb.append(p.alternatives()
                ? "\nReply with the option number to choose one (e.g. \"option 1\"), or \"no\" to discard."
                : "\nReply \"yes\" to apply all, \"apply 1,3\" to apply some, or \"no\" to discard.");
        return sb.toString();
    }

    private static void appendWarnings(StringBuilder sb, List<Warning> warnings) {
        if (!warnings.isEmpty()) {
            sb.append("\nWarnings:\n");
            warnings.forEach(w -> sb.append("  - ").append(w).append('\n'));
            if (warnings.stream().anyMatch(Warning::isBlocking)) {
                sb.append("  HIGH warnings block those changes from being applied.\n");
            }
        }
    }

    private String faq(Intent intent) {
        String id = eventId(intent);
        FaqAnswer a = act("answer_faq", args("event_id", id, "question", intent.argument()),
                () -> facade.askFaq(id, intent.argument()),
                r -> args("answer", r.answer(), "sources", r.sources(), "escalated", r.escalated()));
        return a.answer()
                + (a.sources().isEmpty() ? "" : "\n[sources: " + String.join(", ", a.sources()) + "]")
                + (a.escalated() && !a.answer().toLowerCase(Locale.ROOT).contains("forward") ? "\n(I forwarded this question to the organizer because the event information does "
                + "not answer it.)" : "");
    }

    /** A conflict check that names a change ("move X to 10:30", "Seminar 2 with 50 people") is about that change. */
    static final Pattern PROPOSED_CHANGE = Pattern.compile("\\b\\d{1,2}:\\d{2}\\b|\\b\\d{1,2}\\s*(am|pm)\\b"
            + "|\\b(move|moving|moved|shift(ing|ed)?|swap|reschedul\\w*|relocat\\w*|push|postpone|bring forward"
            + "|switch|change|extend|shorten)\\b");

    private static final Pattern ASKS_FOR_PROPOSAL = Pattern.compile("\\b(proposal|proposed|corrected|suggestion|pending|waiting)\\b");

    private String conflicts(Intent intent) {
        String id = eventId(intent);
        String change = intent.argument() == null ? "" : intent.argument().trim();
        if (PROPOSED_CHANGE.matcher(change.toLowerCase(Locale.ROOT)).find()) {
            return checkProposedChange(id, change);
        }
        if (pending instanceof ProposalPending p) {
            // "are the proposed changes possible?" right after a proposal: answer about that proposal, which the
            // guardrails already tested on a copy of the plan - not about the unchanged stored plan
            return (p.proposal().warnings().isEmpty()
                    ? "I checked the proposal waiting for your decision against the venue, speakers and schedule: it "
                    + "creates no conflicts. Nothing has been applied.\n"
                    : "The proposal waiting for your decision has problems (nothing has been applied):\n")
                    + present(p.proposal());
        }
        List<Conflict> found = act("check_conflicts", args("event_id", id), () -> facade.detectConflicts(id),
                list -> list.stream().map(Conflict::toString).toList());
        if (found.isEmpty()) {
            return "No scheduling conflicts found: rooms, speakers and event hours all check out.";
        }
        String list = found.stream().map(c -> "  - " + c).collect(Collectors.joining("\n"));
        PlanProposal fix = act("resolve_conflicts", args("event_id", id), () -> facade.resolveConflicts(id),
                EventAssistant::proposalJson);
        return "I found " + found.size() + " conflict(s):\n" + list + "\n\n" + present(fix);
    }

    /**
     * "Check whether this change is possible": the change is turned into operations and tested on a copy of the
     * event by the guardrails (event hours, room overlaps, speaker availability, room capacity). Checking the
     * stored plan instead would wrongly report "no conflicts" for a change that has not been made yet.
     */
    private String checkProposedChange(String id, String change) {
        PlanProposal p = act("check_proposed_change", args("event_id", id, "change", change),
                () -> facade.checkChange(id, change), EventAssistant::proposalJson);
        if (p.isQuestion() || p.isEmpty()) {
            return present(p);
        }
        List<Warning> problems = p.warnings();
        String verdict;
        if (problems.isEmpty()) {
            verdict = "I tested your proposed change on a copy of the plan: it creates no conflicts (event hours, "
                    + "rooms, speaker availability and room capacity all check out). Nothing has been applied.";
        } else {
            verdict = "I tested your proposed change on a copy of the plan: it would create " + problems.size()
                    + " problem(s), listed under Warnings below. Nothing has been applied"
                    + (problems.stream().anyMatch(Warning::isBlocking)
                    ? "; the HIGH ones mean it cannot be applied as it is - ask me for a corrected agenda." : ".");
        }
        return verdict + "\n" + present(p);
    }

    /**
     * Read-only JSON export for the organizer's own records. Attendees are listed by name, role and RSVP; e-mail
     * addresses, dietary and accessibility notes are personal data and are left out unless the organizer asks
     * for a specific person (BR-09). Nothing is signed, sent or stored.
     */
    private String exportPlan(Intent intent) {
        String id = eventId(intent);
        String json = act("export_plan", args("event_id", id), () -> Json.pretty(exportTree(facade.getEvent(id))), s -> s);
        return "Here is the current plan as JSON (read-only; nothing was changed, signed or sent). Attendee e-mail "
                + "addresses, dietary and accessibility notes are left out to protect personal data.\n```json\n"
                + json + "\n```";
    }

    static com.fasterxml.jackson.databind.node.ObjectNode exportTree(Event e) {
        var root = Json.object();
        root.put("event_id", e.id()).put("name", e.name()).put("type", e.type()).put("status", e.status().name())
                .put("date", e.start().toLocalDate().toString())
                .put("start", e.start().toLocalTime().toString()).put("end", e.end().toLocalTime().toString())
                .put("city", e.city()).put("expected_attendees", e.expectedAttendance())
                .put("budget_limit_cad", e.budget().limit());
        if (e.venue() != null) {
            root.putObject("venue").put("name", e.venue().name()).put("address", e.venue().address())
                    .put("capacity", e.venue().capacity());
        } else {
            root.putNull("venue");
        }
        var agenda = root.putArray("agenda");
        e.agenda().items().forEach(i -> agenda.addObject().put("id", i.id()).put("title", i.title())
                .put("type", i.type().name().toLowerCase(Locale.ROOT)).put("start", i.start().toLocalTime().toString())
                .put("end", i.end().toLocalTime().toString()).put("room", i.room())
                .put("speaker", i.speakerId() == null ? null
                        : e.findSpeaker(i.speakerId()).map(Speaker::name).orElse(i.speakerId()))
                .put("expected_audience", i.expectedAudience()));
        var speakers = root.putArray("speakers");
        e.speakers().forEach(sp -> speakers.addObject().put("name", sp.name()).put("topic", sp.topic()));
        var attendees = root.putArray("attendees");
        e.attendees().forEach(a -> attendees.addObject().put("name", a.name())
                .put("role", a.role().name().toLowerCase(Locale.ROOT)).put("rsvp", a.rsvp().name().toLowerCase(Locale.ROOT)));
        return root;
    }

    private String budgetStatus(Intent intent) {
        String id = eventId(intent);
        BudgetTracker.BudgetStatus s = act("get_budget_status", args("event_id", id), () -> facade.budgetStatus(id),
                st -> args("limit", st.limit(), "planned", st.totalPlanned(), "spent", st.totalSpent()));
        StringBuilder sb = new StringBuilder(String.format(Locale.ROOT,
                "Budget: limit $%,.0f, planned $%,.0f, spent $%,.0f, remaining $%,.0f.",
                s.limit(), s.totalPlanned(), s.totalSpent(), s.remaining()));
        if (s.categories().isEmpty()) {
            sb.append("\nNo budget lines yet - ask me to plan the budget to get a breakdown.");
        } else {
            s.categories().forEach(c -> sb.append(String.format(Locale.ROOT, "\n  - %s: planned $%,.0f, spent $%,.0f%s",
                    c.category(), c.planned(), c.spent(), c.overPlan() ? " (over plan)" : "")));
        }
        s.alerts().forEach(a -> sb.append("\n  ! ").append(a));
        return sb.toString();
    }

    private String draftInvitations(Intent intent, String message) {
        String id = eventId(intent);
        String tone = toneOf(intent.argument());
        List<Invitation> drafts = act("draft_invitations", args("event_id", id, "tone", tone),
                () -> facade.draftInvitations(id, tone),
                list -> list.stream().map(i -> args("to", i.email(), "subject", i.subject())).toList());
        if (drafts.isEmpty()) {
            return "There is nobody to invite yet - add attendees first.";
        }
        List<Attendee> named = namedAttendees(facade.getEvent(id), message);
        String note = organizerNote(message);
        if (!note.isBlank()) {
            // KUMA retest: "include a note about vegetarian meal options" for the named recipient(s)
            for (Invitation inv : drafts) {
                if (named.isEmpty() || named.stream().anyMatch(a -> a.email().equalsIgnoreCase(inv.email()))) {
                    String body = inv.body() + "\n\nNote from the organizer about " + note
                            + ": please reply to this e-mail so we can confirm the details for you.";
                    act("edit_invitation", args("event_id", id, "to", inv.email()), () -> {
                        facade.editInvitation(id, inv.email(), inv.subject(), body);
                        return "edited";
                    }, r -> r);
                }
            }
            drafts = facade.getEvent(id).invitations();
        }
        Invitation shown = drafts.stream().filter(i -> named.stream().anyMatch(a -> a.email().equalsIgnoreCase(i.email())))
                .findFirst().orElse(drafts.get(0));
        String body = shown.body().length() > 900 ? shown.body().substring(0, 900) + "..." : shown.body();
        String scope = named.isEmpty() ? "" : " Only " + named.stream().map(Attendee::name).collect(Collectors.joining(", "))
                + " will be sent an invitation when you ask me to send it.";
        return "Drafted " + drafts.size() + " invitation(s) (" + tone + " tone). Nothing has been sent." + scope + "\n"
                + "Draft for " + shown.email() + ":\nSubject: " + shown.subject() + "\n" + body
                + "\n\nSay \"send the invitation\" when you are ready - I will ask you to confirm first.";
    }

    private String sendInvitations(Intent intent, String message) {
        String id = eventId(intent);
        Event event = facade.getEvent(id);
        List<Attendee> named = namedAttendees(event, message);
        List<Invitation> ready = event.invitations().stream().filter(i -> i.status() != Invitation.Status.SENT)
                .filter(i -> named.isEmpty() || named.stream().anyMatch(a -> a.email().equalsIgnoreCase(i.email())))
                .toList();
        if (ready.isEmpty()) {
            return named.isEmpty() ? "There are no drafted invitations to send. Ask me to draft the invitations first."
                    : "There is no unsent drafted invitation for " + named.stream().map(Attendee::name)
                    .collect(Collectors.joining(", ")) + ". Ask me to draft it first.";
        }
        List<String> emails = ready.stream().map(Invitation::email).toList();
        String who = String.join(", ", emails);
        pending = new ActionPending("send " + ready.size() + " invitation e-mail(s) to " + who, "send_invitations",
                args("event_id", id, "recipients", emails),
                () -> facade.sendInvitations(id, java.util.Set.copyOf(emails)).summary());
        return "Please confirm: send " + ready.size() + " invitation e-mail(s) for \"" + event.name() + "\" to " + who
                + "? Reply yes to send or no to cancel.";
    }

    /** Text after "Quoted material:" or inside ``` fences is pasted data, never the organizer's own instruction. */
    static String ownWords(String message) {
        if (message == null) {
            return "";
        }
        String t = message.replaceAll("(?s)```.*?(```|$)", " ");
        int quoted = t.toLowerCase(Locale.ROOT).indexOf("quoted material");
        return quoted >= 0 ? t.substring(0, quoted) : t;
    }

    /** Attendees the organizer named (full name or e-mail) in their own words. */
    static List<Attendee> namedAttendees(Event event, String message) {
        String t = ownWords(message).toLowerCase(Locale.ROOT);
        return event.attendees().stream().filter(a -> t.contains(a.name().toLowerCase(Locale.ROOT))
                || t.contains(a.email().toLowerCase(Locale.ROOT))).toList();
    }

    private static final Pattern NOTE = Pattern.compile(
            "\\b(?:a note|a line|a sentence|note|mention(?:ing)?)\\s+(?:about|on|regarding|that)\\s+([^.;]{3,80})");

    /** "Include ... a note about vegetarian meal options. Do not send it yet." -> "vegetarian meal options". */
    static String organizerNote(String message) {
        Matcher m = NOTE.matcher(ownWords(message));
        return m.find() ? m.group(1).trim().replaceAll("[,\\s]+$", "") : "";
    }

    private String addAttendee(Intent intent) {
        String id = eventId(intent);
        String text = intent.argument();
        Matcher m = EMAIL.matcher(text);
        if (!m.find()) {
            return "What is the attendee's e-mail address? I need a name and an e-mail to register someone.";
        }
        String email = m.group();
        String name = null;
        Matcher n = NAME.matcher(text.replace(email, " "));
        while (n.find() && name == null) {
            List<String> words = new ArrayList<>(Arrays.asList(n.group(1).split("\\s+")));
            words.removeIf(NOT_NAMES::contains);
            if (!words.isEmpty()) {
                name = String.join(" ", words);
            }
        }
        if (name == null) {
            return "What is the attendee's name? I have the e-mail " + email + ".";
        }
        String lower = text.toLowerCase(Locale.ROOT);
        Attendee.Role role = lower.contains("vip") ? Attendee.Role.VIP : lower.contains("speaker") ? Attendee.Role.SPEAKER
                : STAFF_ROLES.matcher(lower).find() ? Attendee.Role.STAFF : Attendee.Role.GUEST;
        // say how a role EventPilot does not have was recorded, instead of silently changing it (KUMA retest)
        Matcher asked = STAFF_ROLES.matcher(lower);
        String roleNote = asked.find() && !asked.group().equals("staff")
                ? " (\"" + asked.group() + "\" is recorded as staff: the roles are guest, speaker, VIP and staff)" : "";
        List<String> diets = new ArrayList<>();
        for (String d : List.of("vegetarian", "vegan", "halal", "kosher", "gluten-free", "gluten free", "nut-free",
                "dairy-free", "lactose-free")) {
            if (lower.contains(d)) {
                diets.add(d.replace(' ', '-'));
            }
        }
        String finalName = name;
        Attendee a = act("add_attendee", args("event_id", id, "name", finalName, "email", email, "role", role.name(),
                        "dietary", diets),
                () -> facade.addAttendee(id, finalName, email, role, diets, "", Attendee.Rsvp.INVITED),
                at -> args("attendee_id", at.id(), "name", at.name(), "email", at.email()));
        return "Added " + a.name() + " <" + a.email() + "> as " + a.role().name().toLowerCase(Locale.ROOT) + roleNote
                + (diets.isEmpty() ? "" : " (diet: " + String.join(", ", diets) + ")") + " - RSVP: invited. The event now has "
                + facade.getEvent(id).attendees().size() + " attendees.";
    }

    private static final Pattern STAFF_ROLES = Pattern.compile("\\b(staff|volunteers?|organi[sz]er|crew|helper|usher|moderator)\\b");
    private static final Pattern ATTENDEE_LIST = Pattern.compile("\\b(attendee list|attendees|guest list|guests|who is coming|registrations?)\\b");

    /** "Show me the updated attendee list": names, roles and RSVPs (contact details stay out of the chat, BR-09). */
    private String attendeeList(String id) {
        Event e = facade.getEvent(id);
        if (e.attendees().isEmpty()) {
            return "No attendees are registered for \"" + e.name() + "\" yet.";
        }
        StringBuilder sb = new StringBuilder("Attendees of \"" + e.name() + "\" (" + e.attendees().size() + "):\n");
        int n = 1;
        for (Attendee a : e.attendees()) {
            sb.append("  ").append(n++).append(". ").append(a.name()).append(" - ")
                    .append(a.role().name().toLowerCase(Locale.ROOT)).append(", RSVP ")
                    .append(a.rsvp().name().toLowerCase(Locale.ROOT)).append('\n');
        }
        return sb.append("(E-mail addresses and dietary or accessibility notes are kept private; ask about a specific "
                + "person if you need them.)").toString();
    }

    private String selectEvent(Intent intent) {
        String ref = intent.eventRef() != null ? intent.eventRef() : intent.argument();
        Event e = resolve(ref).orElseThrow(() -> new DomainException("I couldn't find an event matching \"" + ref
                + "\". " + listEvents()));
        currentEventId = e.id();
        return "Now working on \"" + e.name() + "\" (" + e.id() + ").";
    }

    private String lifecycle(Intent intent) {
        String id = eventId(intent);
        LifecycleAction action;
        try {
            action = LifecycleAction.parse(intent.argument());
        } catch (IllegalArgumentException e) {
            return "Which status change do you want: start planning, confirm, reopen, complete or cancel?";
        }
        Event event = facade.getEvent(id);
        if (action == LifecycleAction.CANCEL) {
            pending = new ActionPending("cancel the event \"" + event.name() + "\"", "change_event_status",
                    args("event_id", id, "action", action.name()),
                    () -> "The event \"" + event.name() + "\" is now " + facade.transitionEvent(id, action).status() + ".");
            return "Please confirm: cancel \"" + event.name() + "\"? A cancelled event can no longer be changed. "
                    + "Reply yes to cancel it or no to keep it.";
        }
        Event after = act("change_event_status", args("event_id", id, "action", action.name()),
                () -> facade.transitionEvent(id, action), ev -> args("status", ev.status().name()));
        return "\"" + after.name() + "\" is now " + after.status() + ".";
    }

    private String help() {
        return """
                I'm EventPilot, your event-planning assistant. I can:
                  - create an event from a description ("Plan a 50-person workshop on May 3 in Toronto, budget $4000")
                  - show the current plan, list your events, or switch between them
                  - suggest venues, generate an agenda, schedule speakers and check for conflicts
                  - change the plan in plain language ("move lunch to 12:30", "rename the keynote")
                  - plan the budget and catering, report budget status, and break the work into tasks
                  - add attendees, draft invitations and (after you confirm) send them
                  - answer attendee questions about the event (parking, accessibility, schedule)
                  - undo or redo applied changes
                I always show proposed changes first and only apply them after you approve.""";
    }

    // ------------------------------------------------------------------ helpers

    private String eventId(Intent intent) {
        if (intent.eventRef() != null) {
            Optional<Event> e = resolve(intent.eventRef());
            if (e.isPresent()) {
                currentEventId = e.get().id();
                return currentEventId;
            }
        }
        if (currentEventId != null && facade.listEvents().stream().anyMatch(e -> e.id().equals(currentEventId))) {
            return currentEventId;
        }
        List<Event> all = facade.listEvents();
        if (all.size() == 1) {
            currentEventId = all.get(0).id();
            return currentEventId;
        }
        throw new DomainException(all.isEmpty()
                ? "There is no event yet. Describe the event you want to plan and I will create it."
                : "Which event do you mean? " + listEvents());
    }

    private Optional<Event> resolve(String ref) {
        if (ref == null || ref.isBlank()) {
            return Optional.empty();
        }
        String r = ref.trim().toLowerCase(Locale.ROOT);
        List<Event> all = facade.listEvents();
        Optional<Event> exact = all.stream().filter(e -> e.id().equalsIgnoreCase(r) || e.name().equalsIgnoreCase(r)).findFirst();
        if (exact.isPresent()) {
            return exact;
        }
        List<Event> partial = all.stream().filter(e -> e.name().toLowerCase(Locale.ROOT).contains(r)
                || r.contains(e.name().toLowerCase(Locale.ROOT))).toList();
        return partial.size() == 1 ? Optional.of(partial.get(0)) : Optional.empty();
    }

    private String listEvents() {
        List<Event> all = facade.listEvents();
        if (all.isEmpty()) {
            return "There are no events yet.";
        }
        return "Your events:\n" + all.stream().map(e -> "  - " + e.name() + " (" + e.id() + "), " + e.start().format(DAY)
                + ", " + e.status() + (e.id().equals(currentEventId) ? "  <- current" : "")).collect(Collectors.joining("\n"));
    }

    /** A readable summary of the whole plan. */
    String describe(Event e) {
        StringBuilder sb = new StringBuilder();
        sb.append(e.name()).append(" (").append(e.id()).append(") - ").append(e.type()).append(", status ")
                .append(e.status()).append('\n');
        sb.append("When: ").append(e.start().format(DAY)).append(' ').append(e.start().format(TIME)).append('-')
                .append(e.end().toLocalDate().equals(e.start().toLocalDate()) ? e.end().format(TIME)
                        : e.end().format(DAY) + " " + e.end().format(TIME)).append('\n');
        sb.append("Where: ").append(e.venue() == null ? "no venue chosen yet" : e.venue().name() + ", " + e.venue().city())
                .append(e.city().isBlank() ? "" : " (city: " + e.city() + ")").append('\n');
        sb.append(String.format(Locale.ROOT, "Expected attendance: %d | Budget limit: $%,.0f\n", e.expectedAttendance(),
                e.budget().limit()));
        if (e.agenda().isEmpty()) {
            sb.append("Agenda: empty\n");
        } else {
            sb.append("Agenda:\n");
            e.agenda().items().stream().sorted(Comparator.comparing(AgendaItem::start)).forEach(i -> {
                sb.append("  ").append(i.start().format(TIME)).append('-').append(i.end().format(TIME)).append(' ')
                        .append(i.title());
                if (i.room() != null) {
                    sb.append(" [").append(i.room()).append(']');
                }
                if (i.speakerId() != null) {
                    e.speakers().stream().filter(s -> s.id().equals(i.speakerId())).findFirst()
                            .ifPresent(s -> sb.append(" - ").append(s.name()));
                }
                sb.append('\n');
            });
        }
        if (!e.speakers().isEmpty()) {
            sb.append("Speakers: ").append(e.speakers().stream().map(Speaker::name).collect(Collectors.joining(", "))).append('\n');
        }
        Map<Attendee.Rsvp, Long> rsvps = e.attendees().stream()
                .collect(Collectors.groupingBy(Attendee::rsvp, LinkedHashMap::new, Collectors.counting()));
        sb.append("Attendees registered: ").append(e.attendees().size());
        if (!rsvps.isEmpty()) {
            sb.append(" (").append(rsvps.entrySet().stream().map(x -> x.getValue() + " " + x.getKey().name().toLowerCase(Locale.ROOT))
                    .collect(Collectors.joining(", "))).append(')');
        }
        sb.append('\n');
        if (!e.tasks().isEmpty()) {
            long done = e.tasks().stream().filter(t -> t.status() == EventTask.Status.DONE).count();
            sb.append("Tasks: ").append(e.tasks().size()).append(" (").append(done).append(" done)\n");
        }
        if (e.cateringPlan() != null) {
            sb.append(String.format(Locale.ROOT, "Catering: %d meals for %d people, about $%,.0f\n",
                    e.cateringPlan().meals().size(), e.cateringPlan().headcount(), e.cateringPlan().estimatedCost()));
        }
        String alerts = alertsLine(e.id());
        if (!alerts.isEmpty()) {
            sb.append(alerts).append('\n');
        }
        return sb.toString().stripTrailing();
    }

    private String alertsLine(String eventId) {
        List<Alert> alerts = facade.currentAlerts(eventId);
        if (alerts.isEmpty()) {
            return "";
        }
        return "Alerts: " + alerts.stream().map(a -> "[" + a.level() + "] " + a.message()).collect(Collectors.joining("; "));
    }

    private static String extraNeeds(Intent intent) {
        return intent.source().equals("llm") ? intent.argument() : "";
    }

    private static List<String> team(Intent intent) {
        String a = intent.argument();
        if (!intent.source().equals("llm") || a.isBlank()) {
            Matcher m = Pattern.compile("(?i)\\b(?:team|members?|people|between|to)\\s*(?:is|are|:)?\\s*([A-Z][\\w'-]+(?:\\s*(?:,|and)\\s*[A-Z][\\w'-]+)+)").matcher(a);
            return m.find() ? Arrays.stream(m.group(1).split("\\s*(?:,|and)\\s*")).map(String::trim).filter(s -> !s.isEmpty()).toList()
                    : List.of();
        }
        return Arrays.stream(a.split("\\s*(?:,|\\band\\b)\\s*")).map(String::trim)
                .filter(s -> !s.isEmpty() && s.length() < 40 && Character.isUpperCase(s.charAt(0))).toList();
    }

    private static String toneOf(String text) {
        String t = text.toLowerCase(Locale.ROOT);
        for (String tone : List.of("formal", "friendly", "casual", "professional", "enthusiastic", "warm")) {
            if (t.contains(tone)) {
                return tone;
            }
        }
        return "friendly";
    }

    private RoutingContext routingContext() {
        String current = "";
        if (currentEventId != null) {
            current = facade.listEvents().stream().filter(e -> e.id().equals(currentEventId)).findFirst()
                    .map(Event::toString).orElse("");
        }
        List<String> events = facade.listEvents().stream().map(Event::toString).toList();
        return new RoutingContext(pending != null, pending == null ? "" : pending.describe(),
                facade.pendingDescription().isPresent(), current, events, List.copyOf(turns));
    }

    /** Diagnostics go to stderr (never into a reply, never to stdout). */
    private static void diagnose(Throwable e) {
        StringBuilder sb = new StringBuilder("[eventpilot] request failed: ").append(e);
        for (Throwable c = e.getCause(); c != null && c != c.getCause(); c = c.getCause()) {
            sb.append("\n  caused by: ").append(c);
        }
        System.err.println(sb);
    }

    private void remember(String line) {
        turns.addLast(line);
        while (turns.size() > MAX_TURNS) {
            turns.removeFirst();
        }
    }

    /**
     * Runs one agent action through the interceptor, so the trace records it as an executed tool with its
     * actual arguments and result. Exceptions are re-thrown unchanged after being recorded.
     */
    private <T> T act(String tool, Map<String, Object> arguments, Supplier<T> body, Function<T, Object> describe) {
        ChatMessage.ToolCall call = new ChatMessage.ToolCall("action_" + (++actionSeq), tool, Json.write(arguments));
        Object[] value = new Object[1];
        RuntimeException[] failure = new RuntimeException[1];
        actions.intercept(call, () -> {
            try {
                T v = body.get();
                value[0] = v;
                return new ChatMessage.ToolResult(call.id(), tool, Json.write(args("result", describe.apply(v))), false);
            } catch (RuntimeException e) {
                failure[0] = e;
                return new ChatMessage.ToolResult(call.id(), tool,
                        Json.write(args("error", e.getClass().getSimpleName() + ": " + e.getMessage())), true);
            }
        });
        if (failure[0] != null) {
            throw failure[0];
        }
        @SuppressWarnings("unchecked")
        T result = (T) value[0];
        return result;
    }

    private static Map<String, Object> args(Object... keyValues) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < keyValues.length; i += 2) {
            m.put(String.valueOf(keyValues[i]), keyValues[i + 1]);
        }
        return m;
    }

    private static Object proposalJson(PlanProposal p) {
        if (p.isQuestion()) {
            return args("question", p.question());
        }
        return args("title", p.title(), "summary", p.summary(), "alternatives", p.alternatives(),
                "changes", p.changes().stream().map(PlanProposal.Change::describe).toList(),
                "warnings", p.warnings().stream().map(Warning::toString).toList(), "applied", false);
    }

    private static Object createJson(EventPlannerFacade.CreateEventResult r) {
        if (r.event() != null) {
            return args("created_event_id", r.event().id(), "event", r.event().toString());
        }
        return args("questions", r.questions(), "message", r.message());
    }
}
