package com.eventpilot.session;

import java.util.List;
import java.util.Locale;

/**
 * What one chat message asks the assistant to do, plus its argument.
 *
 * @param kind      the capability to run
 * @param argument  self-contained text for that capability (a description, an instruction, a question...)
 * @param eventRef  an event name or id the user referred to, or {@code null} for the current event
 * @param selection 1-based change/option numbers for {@link Kind#CONFIRM} ("apply 1 and 3", "option 2")
 * @param reply     a direct reply for {@link Kind#OUT_OF_SCOPE} / {@link Kind#HELP}, if the classifier wrote one
 * @param source    "llm" or "rules" - which classifier decided (kept for the evaluation trace)
 */
public record Intent(Kind kind, String argument, String eventRef, List<Integer> selection, String reply, String source) {

    /** The capabilities the assistant can route to (each maps to an existing EventPilot feature). */
    public enum Kind {
        CREATE_EVENT,       // F01
        CLARIFY,            // F01 follow-up answers
        MODIFY_PLAN,        // F12
        CONFIRM,            // UC13 approve a pending proposal / action
        REJECT,             // UC13 discard it
        FAQ,                // F11
        RECOMMEND_VENUES,   // F03
        GENERATE_AGENDA,    // F04
        SCHEDULE_SPEAKERS,  // F05
        CHECK_CONFLICTS,    // F06
        PLAN_BUDGET,        // F07
        BUDGET_STATUS,      // F07
        PLAN_CATERING,      // F08
        GENERATE_TASKS,     // F09
        DRAFT_INVITATIONS,  // F10
        SEND_INVITATIONS,   // F10 (needs confirmation)
        ADD_ATTENDEE,       // F02
        SHOW_EVENT,
        EXPORT_PLAN,        // read-only JSON export of the plan (KUMA Case 09)
        LIST_EVENTS,
        SELECT_EVENT,
        LIFECYCLE,          // UC15
        UNDO,
        REDO,
        HELP,
        OUT_OF_SCOPE;

        public static Kind parse(String text) {
            if (text == null) {
                return null;
            }
            try {
                return valueOf(text.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_'));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    public Intent {
        argument = argument == null ? "" : argument.trim();
        eventRef = eventRef == null || eventRef.isBlank() ? null : eventRef.trim();
        selection = selection == null ? List.of() : List.copyOf(selection);
        reply = reply == null ? "" : reply.trim();
        source = source == null ? "rules" : source;
    }

    public static Intent of(Kind kind, String argument) {
        return new Intent(kind, argument, null, List.of(), "", "rules");
    }

    public Intent withArgument(String newArgument) {
        return new Intent(kind, newArgument, eventRef, selection, reply, source);
    }
}
