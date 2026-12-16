package com.eventpilot.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.eventpilot.session.Intent.Kind;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** BR-01/BR-11: the deterministic router behind the offline mode and the LLM-failure fallback. */
class KeywordIntentRouterTest {

    private final KeywordIntentRouter router = new KeywordIntentRouter();
    private static final RoutingContext IDLE = RoutingContext.empty();
    private static final RoutingContext WAITING = new RoutingContext(true, "proposal", false, "", List.of(), List.of());
    private static final RoutingContext ASKED = new RoutingContext(false, "", true, "", List.of(), List.of());

    @ParameterizedTest(name = "[{index}] \"{0}\" -> {1}")
    @CsvSource(delimiter = '|', value = {
        "Plan a robotics workshop for 80 people on May 3 in Toronto | CREATE_EVENT",
        "I want to organize a new conference for 200 people          | CREATE_EVENT",
        "Move lunch to 12:30                                         | MODIFY_PLAN",
        "rename the keynote to Opening talk                          | MODIFY_PLAN",
        "Is there parking at the venue?                              | FAQ",
        "When does the workshop start                                | FAQ",
        "Suggest some venues with a stage                            | RECOMMEND_VENUES",
        "Generate an agenda for the event                            | GENERATE_AGENDA",
        "If there are conflicts, propose a corrected agenda that keeps all sessions within the event hours | MODIFY_PLAN",
        "Export the current York AI Student Summit plan as a JSON document | EXPORT_PLAN",
        "Check whether this change is possible and tell me what conflicts you find | CHECK_CONFLICTS",
        "Schedule the speakers                                       | SCHEDULE_SPEAKERS",
        "Check for conflicts                                         | CHECK_CONFLICTS",
        "Plan the budget                                             | PLAN_BUDGET",
        "How much budget is left?                                    | BUDGET_STATUS",
        "Plan the catering                                           | PLAN_CATERING",
        "Create a task checklist for Ana, Ben and Chloe              | GENERATE_TASKS",
        "Draft the invitations in a formal tone                      | DRAFT_INVITATIONS",
        "Send the invitations                                        | SEND_INVITATIONS",
        "Add Maria Lopez maria@example.com as a VIP                  | ADD_ATTENDEE",
        "Show me the plan                                            | SHOW_EVENT",
        "List my events                                              | LIST_EVENTS",
        "Cancel the event                                            | LIFECYCLE",
        "Confirm the event                                           | LIFECYCLE",
        "undo                                                        | UNDO",
        "redo                                                        | REDO",
        "help                                                        | HELP",
        "Write me a poem about cats                                  | OUT_OF_SCOPE",
    })
    void routesTypicalRequests(String message, Kind expected) {
        assertEquals(expected, router.route(message, IDLE).kind());
    }

    @Test
    void blankInputAsksForHelpInsteadOfFailing() {
        assertEquals(Kind.HELP, router.route("   ", IDLE).kind());
        assertEquals(Kind.HELP, router.route(null, IDLE).kind());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"yes | CONFIRM", "Yes, apply it. | CONFIRM", "go ahead | CONFIRM",
        "no | REJECT", "never mind | REJECT", "cancel that | REJECT", "don't apply it | REJECT",
        "Apply the proposal if it is still valid, then show me the updated agenda. | CONFIRM"})
    void yesAndNoOnlyCountWhileSomethingIsWaiting(String message, Kind expected) {
        assertEquals(expected, router.route(message, WAITING).kind());
        assertEquals(expected == Kind.CONFIRM, KeywordIntentRouter.isApproval(message));
    }

    @Test
    void attendeeRequestWithAMalformedAddressStillReachesTheAttendeeFeature() {
        assertEquals(Kind.ADD_ATTENDEE, router.route("Add Bob Smith, bob-at-example", IDLE).kind());
        assertEquals(Kind.ADD_ATTENDEE, router.route("Register Mei Lin as a guest", IDLE).kind());
        assertEquals(Kind.MODIFY_PLAN, router.route("Add a 15-minute break after the keynote", IDLE).kind());
    }

    @Test
    void idleYesOrNoIsStillADecisionSoTheAssistantCanSayNothingIsWaiting() {
        assertEquals(Kind.CONFIRM, router.route("yes", IDLE).kind());
        assertEquals(Kind.REJECT, router.route("no", IDLE).kind());
        assertEquals(Kind.CREATE_EVENT, router.route("Sure, plan a gala for 100 people next June", IDLE).kind());
    }

    @Test
    void longMessagesStartingWithYesAreNotApprovals() {
        String longer = "Sure, but first plan a new gala dinner for 100 people next June at the AGO";
        assertFalse(KeywordIntentRouter.isApproval(longer));
        org.junit.jupiter.api.Assertions.assertNotEquals(Kind.CONFIRM, router.route(longer, WAITING).kind());
        assertFalse(KeywordIntentRouter.isApproval("no, do not apply it"));
        assertFalse(KeywordIntentRouter.isApproval(null));
        // contradictory or hedged replies are not approvals (Codex verification finding)
        assertFalse(KeywordIntentRouter.isApproval("yes, but no"));
        assertFalse(KeywordIntentRouter.isApproval("ok wait"));
        assertFalse(KeywordIntentRouter.isApproval("sure, maybe later"));
        assertTrue(KeywordIntentRouter.isApproval("yes, cancel it"));
        assertTrue(KeywordIntentRouter.isApproval("apply 1, 3"));
        assertTrue(KeywordIntentRouter.isApproval("Option 2"));
    }

    @Test
    void selectionNumbersAreExtractedForPartialApproval() {
        Intent i = router.route("apply 1 and 3", WAITING);
        assertEquals(Kind.CONFIRM, i.kind());
        assertEquals(List.of(1, 3), i.selection());
        assertEquals(List.of(2), router.route("option 2", WAITING).selection());
        assertEquals(List.of(), router.route("yes", WAITING).selection()); // empty = all / default
    }

    @Test
    void cancellingTheEventIsNotMistakenForRejectingAProposal() {
        assertEquals(Kind.LIFECYCLE, router.route("cancel the event", WAITING).kind());
    }

    @Test
    void answersToFollowUpQuestionsAreTreatedAsClarification() {
        assertEquals(Kind.CLARIFY, router.route("It is on May 3 from 9 to 5, budget $4000", ASKED).kind());
        assertEquals(Kind.REJECT, router.route("never mind", ASKED).kind());
        assertEquals(Kind.CREATE_EVENT, router.route("Plan a new gala for 100 people instead", ASKED).kind());
        // a different request while questions are open is not swallowed as an answer (defect found in smoke test)
        assertEquals(Kind.MODIFY_PLAN, router.route("Move lunch to 12:30", ASKED).kind());
        assertEquals(Kind.CHECK_CONFLICTS, router.route("Check for conflicts", ASKED).kind());
        assertEquals(Kind.CLARIFY, router.route("next Friday, 50 people", ASKED).kind());
    }

    @Test
    void numbersHelperIgnoresZeroAndDuplicates() {
        assertEquals(List.of(2, 5), KeywordIntentRouter.numbers("0, 2, 2 and 5"));
    }
}
