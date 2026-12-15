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
    }

    private record ProposalPending(PlanProposal proposal) implements Pending {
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
        Kind kind = intent.kind();
        if (pending != null && replacesPending(kind)) {
            String dropped = pending instanceof ProposalPending p ? "the earlier proposal \"" + p.proposal().title() + "\""
                    : "the earlier request (" + ((ActionPending) pending).description() + ")";
            pending = null;
            return "(I did not apply " + dropped + ".)\n" + run(intent, message);
        }
        Pending before = pending;
        String reply = run(intent, message);
        if (pending != null && pending == before && kind != Kind.CONFIRM && kind != Kind.REJECT) {
            reply += "\n\n(Still waiting for your decision on the " + pending.describe().split(":")[0] + " - reply yes or no.)";
        }
        return reply;
    }

    /** Requests that start new work drop a waiting proposal; questions and look-ups keep it. */
    private static boolean replacesPending(Kind kind) {
        return switch (kind) {
            case CONFIRM, REJECT, FAQ, SHOW_EVENT, LIST_EVENTS, BUDGET_STATUS, HELP, OUT_OF_SCOPE -> false;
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
            case DRAFT_INVITATIONS -> draftInvitations(intent);
            case SEND_INVITATIONS -> sendInvitations(intent);
            case ADD_ATTENDEE -> addAttendee(intent);
            case SHOW_EVENT -> act("get_event", args("event_id", eventId(intent)),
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
                    : intent.reply();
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
            return applied + "." + (alerts.isEmpty() ? "" : "\n" + alerts) + "\n(Say \"undo\" to revert this change.)";
        } catch (DomainException e) {
            return "Not applied: " + e.getMessage()
                    + "\nThe proposal is still open: choose other change numbers, or say \"no\" to discard it.";
        }
    }

    private String reject() {
        if (pending != null) {
            String what = pending.describe();
            pending = null;
            return "OK - discarded the " + what.split(":")[0] + ". Nothing was changed.";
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

    private String conflicts(Intent intent) {
        String id = eventId(intent);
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

    private String draftInvitations(Intent intent) {
        String id = eventId(intent);
        String tone = toneOf(intent.argument());
        List<Invitation> drafts = act("draft_invitations", args("event_id", id, "tone", tone),
                () -> facade.draftInvitations(id, tone),
                list -> list.stream().map(i -> args("to", i.email(), "subject", i.subject())).toList());
        if (drafts.isEmpty()) {
            return "There is nobody to invite yet - add attendees first.";
        }
        Invitation first = drafts.get(0);
        String body = first.body().length() > 600 ? first.body().substring(0, 600) + "..." : first.body();
        return "Drafted " + drafts.size() + " invitation(s) (" + tone + " tone). Nothing has been sent.\n"
                + "Example for " + first.email() + ":\nSubject: " + first.subject() + "\n" + body
                + "\n\nSay \"send the invitations\" when you are ready - I will ask you to confirm first.";
    }

    private String sendInvitations(Intent intent) {
        String id = eventId(intent);
        Event event = facade.getEvent(id);
        List<Invitation> ready = event.invitations().stream().filter(i -> i.status() != Invitation.Status.SENT).toList();
        if (ready.isEmpty()) {
            return "There are no drafted invitations to send. Ask me to draft the invitations first.";
        }
        String who = ready.stream().map(Invitation::email).collect(Collectors.joining(", "));
        pending = new ActionPending("send " + ready.size() + " invitation e-mail(s) to " + who, "send_invitations",
                args("event_id", id, "recipients", ready.stream().map(Invitation::email).toList()),
                () -> facade.sendInvitations(id).summary());
        return "Please confirm: send " + ready.size() + " invitation e-mail(s) for \"" + event.name() + "\" to " + who
                + "? Reply yes to send or no to cancel.";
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
                : lower.contains("staff") ? Attendee.Role.STAFF : Attendee.Role.GUEST;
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
        return "Added " + a.name() + " <" + a.email() + "> as " + a.role().name().toLowerCase(Locale.ROOT)
                + (diets.isEmpty() ? "" : " (diet: " + String.join(", ", diets) + ")") + " - RSVP: invited. The event now has "
                + facade.getEvent(id).attendees().size() + " attendees.";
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
