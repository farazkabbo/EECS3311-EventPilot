You are reviewing fixes in the EventPilot Java project (repository root = current directory). Do not modify files.

Your earlier review (docs/stage3/codex/02-review-integration.response.md) reported:
1. High: an LLM-produced CONFIRM intent could approve pending proposals / send invitations / cancel the event.
2. Medium: blank stdin lines in --eval-session were skipped without a response.
3. Medium: secrets pasted by the user were copied into exported OpenTelemetry spans.

Fixes made:
- src/main/java/com/eventpilot/session/KeywordIntentRouter.java: new public static isApproval(String) (short, at most 8 words, yes/apply/option-number grammar, not a "no"); EventAssistant.confirm(intent, message) now refuses to apply anything unless isApproval(raw organizer message) is true.
- src/main/java/com/eventpilot/eval/EvalMain.java: a blank Input line is now a protocol error (stderr message, exit 1).
- src/main/java/com/eventpilot/eval/SecretRedactor.java: masks credential-shaped text; used by TracingLLMProvider, TracingToolInterceptor and EvalSession for every free-text span attribute.
- Tests: KeywordIntentRouterTest, EventAssistantTest.aModelLabelledConfirmCannotApproveWithoutTheOrganizersOwnYes, EvalMainTest.blankInputLineIsAProtocolErrorNotSilentlySkipped and secretsPastedByTheOrganizerAreMaskedInExportedSpans, SecretRedactorTest.

Verify each fix by reading the code and tests. For each of the 3 findings answer: resolved / partially resolved / not resolved, with file:line evidence. Then list any NEW defect the fixes introduced (e.g. legitimate approvals now refused, redaction regexes that over- or under-match, ReDoS risk). Be concise; under 400 words.
