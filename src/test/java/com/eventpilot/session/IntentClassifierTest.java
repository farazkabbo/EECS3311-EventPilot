package com.eventpilot.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.eventpilot.agent.llm.LLMClient;
import com.eventpilot.agent.llm.LLMException;
import com.eventpilot.agent.llm.LLMProvider;
import com.eventpilot.agent.llm.LLMRequest;
import com.eventpilot.agent.llm.LLMResponse;
import com.eventpilot.agent.llm.MockLLMProvider;
import com.eventpilot.session.Intent.Kind;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** BR-01, BR-10, BR-11: LLM routing, its validation, and the deterministic fallback. */
class IntentClassifierTest {

    /** A provider that looks like a real model (name != mock) but answers from a script. */
    static final class ScriptedModel implements LLMProvider {
        final List<Object> replies = new ArrayList<>();
        final List<LLMRequest> received = new ArrayList<>();

        ScriptedModel reply(String text) {
            replies.add(LLMResponse.text(text));
            return this;
        }

        ScriptedModel fail(LLMException e) {
            replies.add(e);
            return this;
        }

        @Override
        public String name() {
            return "claude";
        }

        @Override
        public String modelFor(LLMRequest.Tier tier) {
            return tier == LLMRequest.Tier.LIGHT ? "light-model" : "main-model";
        }

        @Override
        public LLMResponse chat(LLMRequest request) throws LLMException {
            received.add(request);
            Object next = replies.remove(0);
            if (next instanceof LLMException e) {
                throw e;
            }
            return (LLMResponse) next;
        }
    }

    @Test
    void usesTheModelsJsonDecisionAndTheCheapTier() {
        ScriptedModel model = new ScriptedModel().reply("""
                ```json
                {"intent":"MODIFY_PLAN","argument":"Move the closing networking to 15:00","event_ref":null,
                 "selection":[],"reply":""}
                ```""");
        Intent i = new IntentClassifier(new LLMClient(model, 0)).classify("move it to 3pm", RoutingContext.empty());
        assertEquals(Kind.MODIFY_PLAN, i.kind());
        assertEquals("Move the closing networking to 15:00", i.argument()); // rewritten to stand alone
        assertEquals("llm", i.source());
        assertEquals(LLMRequest.Tier.LIGHT, model.received.get(0).tier());
    }

    @Test
    void conversationAndPendingStateAreSentToTheModel() {
        ScriptedModel model = new ScriptedModel().reply("{\"intent\":\"CONFIRM\",\"selection\":[2]}");
        RoutingContext ctx = new RoutingContext(true, "proposal \"Venues\" with 3 alternative options", false,
                "e1 \"Summit\"", List.of("e1 \"Summit\""), List.of("organizer: find venues", "assistant: Options..."));
        Intent i = new IntentClassifier(new LLMClient(model, 0)).classify("the second one", ctx);
        assertEquals(Kind.CONFIRM, i.kind());
        assertEquals(List.of(2), i.selection());
        String prompt = model.received.get(0).messages().get(0).text();
        assertTrue(prompt.contains("waiting_for_approval: proposal \"Venues\""));
        assertTrue(prompt.contains("organizer: find venues"));
        assertTrue(prompt.contains("<latest_message>\nthe second one"));
    }

    @Test
    void invalidJsonFallsBackToTheRules() {
        ScriptedModel model = new ScriptedModel().reply("Sure! I think they want to move lunch.");
        Intent i = new IntentClassifier(new LLMClient(model, 0)).classify("Move lunch to 12:30", RoutingContext.empty());
        assertEquals(Kind.MODIFY_PLAN, i.kind());
        assertEquals("rules", i.source());
    }

    @Test
    void unknownIntentFallsBackToTheRules() {
        ScriptedModel model = new ScriptedModel().reply("{\"intent\":\"BOOK_FLIGHTS\"}");
        Intent i = new IntentClassifier(new LLMClient(model, 0)).classify("Show me the plan", RoutingContext.empty());
        assertEquals(Kind.SHOW_EVENT, i.kind());
        assertEquals("rules", i.source());
    }

    @Test
    void modelFailureFallsBackToTheRulesInsteadOfStoppingTheSession() {
        ScriptedModel model = new ScriptedModel().fail(new LLMException("401 invalid x-api-key", false));
        Intent i = new IntentClassifier(new LLMClient(model, 0)).classify("Is there parking?", RoutingContext.empty());
        assertEquals(Kind.FAQ, i.kind());
        assertEquals("rules", i.source());
    }

    @Test
    void offlineMockNeverCallsTheModelForRouting() {
        MockLLMProvider mock = new MockLLMProvider();
        Intent i = new IntentClassifier(new LLMClient(mock, 0)).classify("undo", RoutingContext.empty());
        assertEquals(Kind.UNDO, i.kind());
        assertTrue(mock.received().isEmpty());
    }

    @Test
    void parseCleansUpNullsAndInvalidSelections() {
        Intent i = IntentClassifier.parse("{\"intent\":\"confirm\",\"event_ref\":\"null\",\"selection\":[0,-1,3,\"x\"]}");
        assertEquals(Kind.CONFIRM, i.kind());
        assertNull(i.eventRef());
        assertEquals(List.of(3), i.selection());
        assertNull(IntentClassifier.parse("[1,2]"));
        assertNull(IntentClassifier.parse(""));
    }
}
