package com.eventpilot.session;

import java.util.List;

/**
 * What the router needs to know about the conversation so far.
 *
 * @param pendingApproval      a proposal or a risky action is waiting for yes/no
 * @param pendingApprovalText  short description of it (for the LLM classifier)
 * @param pendingClarification the agent asked follow-up questions about a new event
 * @param currentEvent         one-line summary of the selected event, or "" if none
 * @param events               one line per known event
 * @param recentTurns          the last few user/agent turns, oldest first
 */
public record RoutingContext(boolean pendingApproval, String pendingApprovalText, boolean pendingClarification,
                             String currentEvent, List<String> events, List<String> recentTurns) {

    public RoutingContext {
        pendingApprovalText = pendingApprovalText == null ? "" : pendingApprovalText;
        currentEvent = currentEvent == null ? "" : currentEvent;
        events = events == null ? List.of() : List.copyOf(events);
        recentTurns = recentTurns == null ? List.of() : List.copyOf(recentTurns);
    }

    public static RoutingContext empty() {
        return new RoutingContext(false, "", false, "", List.of(), List.of());
    }
}
