package com.eventpilot.eval;

import com.eventpilot.EventPilotApp;
import com.eventpilot.agent.llm.LLMProvider;
import com.eventpilot.agent.llm.LLMProviderFactory;
import com.eventpilot.agent.offline.OfflinePlanner;
import com.eventpilot.infra.AppConfig;
import com.eventpilot.infra.InMemoryEventRepository;
import com.eventpilot.session.EventAssistant;
import com.eventpilot.session.IntentClassifier;
import com.eventpilot.session.SessionSeed;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import java.time.Clock;

/**
 * One EventPilot agent session for one KUMA Case. Everything is created once - the application,
 * an in-memory repository (so Cases never share data), the seeded sample event and the
 * conversational {@link EventAssistant} - and every Input of the Case goes through the same
 * instance, so the selected event, pending proposals and conversation carry over between Inputs.
 */
public final class EvalSession {

    private final EventPilotApp app;
    private final EventAssistant assistant;
    private final TraceScope scope = new TraceScope();
    private final String providerName;
    private final String mainModel;

    public EvalSession(AppConfig config) {
        this(config, LLMProviderFactory.create(config, new OfflinePlanner()), true);
    }

    public EvalSession(AppConfig config, LLMProvider provider, boolean seed) {
        TracingLLMProvider traced = new TracingLLMProvider(provider, scope);
        InMemoryEventRepository repository = new InMemoryEventRepository();
        this.app = EventPilotApp.bootstrap(config, repository, traced, Clock.systemDefaultZone(),
                new TracingToolInterceptor(scope));
        String seeded = seed ? SessionSeed.seed(repository, app.facade().venueCatalog()) : null;
        this.assistant = new EventAssistant(app.facade(), new IntentClassifier(app.llm()),
                new TracingToolInterceptor(scope), seeded);
        this.providerName = provider.name();
        this.mainModel = provider.modelFor(com.eventpilot.agent.llm.LLMRequest.Tier.MAIN);
    }

    /** Handles one Input; when a tracer is given, the whole turn is one {@code invoke_agent} span. */
    public String answer(String input, Tracer tracer) {
        if (tracer == null) {
            return assistant.handle(input);
        }
        scope.set(tracer);
        Span span = tracer.spanBuilder("invoke_agent EventPilot").startSpan();
        span.setAttribute("gen_ai.operation.name", "invoke_agent");
        span.setAttribute("gen_ai.provider.name", providerName.equals("claude") ? "anthropic" : providerName);
        span.setAttribute("gen_ai.request.model", mainModel);
        try (Scope ignored = span.makeCurrent()) {
            String answer = assistant.handle(input);
            span.setAttribute("gen_ai.output.messages", com.eventpilot.infra.Json.write(java.util.List.of(
                    java.util.Map.of("role", "assistant", "content", SecretRedactor.redact(answer)))));
            span.setStatus(StatusCode.OK);
            return answer;
        } catch (RuntimeException e) {
            span.setStatus(StatusCode.ERROR, e.getClass().getSimpleName());
            throw e;
        } finally {
            span.end();
            scope.clear();
        }
    }

    public EventAssistant assistant() {
        return assistant;
    }

    public EventPilotApp app() {
        return app;
    }

    public String describeModel() {
        return providerName + " / " + mainModel;
    }
}
