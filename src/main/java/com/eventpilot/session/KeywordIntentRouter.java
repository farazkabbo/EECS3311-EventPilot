package com.eventpilot.session;

import com.eventpilot.session.Intent.Kind;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic intent router. It is used when no real LLM is configured (the offline
 * mock), and as the fallback when the LLM classifier fails or returns something
 * unusable - so the session never stops because the model misbehaved. It only
 * recognises plain patterns; the LLM classifier handles free-form wording.
 */
public class KeywordIntentRouter {

    private static final Pattern NUMBER = Pattern.compile("\\b(\\d{1,2})\\b");
    private static final Pattern EMAIL = Pattern.compile("[\\w.+-]+@[\\w-]+(\\.[\\w-]+)+");

    private static final Pattern YES = Pattern.compile(
            "^(yes|y|yep|yeah|yup|sure|ok|okay|confirm(ed)?|approve[d]?|apply|accept|go ahead|do it|please do|"
                    + "sounds good|looks good|proceed|send (them|it)|lgtm)\\b.*");
    private static final Pattern PICK = Pattern.compile(
            "^(apply|option|choose|pick|select|take|use|go with|#)?\\s*(number\\s*)?\\d{1,2}([\\s,]+(and\\s+)?\\d{1,2})*\\b.*");
    private static final Pattern NO = Pattern.compile(
            "^(no|n|nope|nah|reject|discard|don'?t|do not|never ?mind|forget (it|that)|not now|skip( it)?)\\b.*|"
                    + "^cancel( (that|this|it|the (proposal|change|changes|request)))?[.! ]*$");

    private static final String EVENT_WORDS = "(event|conference|workshop|meetup|meet-up|party|summit|seminar|hackathon|"
            + "gala|wedding|webinar|reception|ceremony|festival|retreat|offsite|off-site|banquet|fair|symposium|"
            + "launch|fundraiser|bootcamp|training|lecture|talk|celebration|dinner|luncheon|orientation)";
    private static final Pattern CREATE = Pattern.compile(
            "\\b(plan|organi[sz]e|create|set up|setup|host|throw|arrange|run|hold|book)\\b.{0,40}\\b(a|an|new|our|my)\\b.{0,60}"
                    + EVENT_WORDS + "|\\bnew event\\b|\\bcreate (an |a )?event\\b");
    private static final Pattern LIFECYCLE_CANCEL = Pattern.compile(
            "\\b(cancel|call off|scrap)\\b.{0,20}\\b(the |this |our |my )?" + EVENT_WORDS);
    private static final Pattern LIFECYCLE_CONFIRM = Pattern.compile(
            "\\b(confirm|finali[sz]e|lock in)\\b.{0,20}\\b(the |this |our |my )" + EVENT_WORDS);
    private static final Pattern LIFECYCLE_COMPLETE = Pattern.compile(
            "\\bmark\\b.{0,30}\\b(complete|completed|done|finished)\\b");
    private static final Pattern MODIFY = Pattern.compile(
            "^(please |can you |could you |i want to |i'd like to |let'?s )?(move|rename|change|shift|swap|push|delay|"
                    + "postpone|extend|shorten|remove|delete|drop|add|replace|reschedule|put|make|switch|start|end|"
                    + "cut|insert|split|merge|update|set)\\b.*");
    private static final Pattern ATTENDEE_WITHOUT_EMAIL = Pattern.compile(
            "^(please )?(add|register|sign up|enrol|enroll)\\b.*(\\b(attendees?|guests?|participants?|e-?mail|rsvp|vip)\\b"
                    + "|\\S+(-at-|\\(at\\)|\\[at\\])\\S+|\\S+@).*");
    /** Words that show a message is about something else, not an answer to the follow-up questions. */
    private static final Pattern OTHER_REQUEST = Pattern.compile(
            "^(please |can you |could you )?(check|show|list|draft|send|recommend|suggest|generate|schedule|cancel|mark|"
                    + "add|register|summari[sz]e|confirm|undo|redo|help)\\b.*");
    private static final Pattern ANSWER_LIKE = Pattern.compile(
            ".*(\\d|\\b(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\\b|\\b(mon|tues|wednes|thurs|fri|satur|sun)day\\b"
                    + "|\\b(tomorrow|next|noon|morning|afternoon|evening|people|guests|attendees|budget|dollars|cad|"
                    + "hours?|all day|online|virtual|toronto|campus)\\b).*");
    private static final Pattern QUESTION_START = Pattern.compile(
            "^(is|are|can|could|will|would|what|when|where|who|whom|how|does|do|should|which|why|may|am)\\b.*");

    public Intent route(String message, RoutingContext ctx) {
        String raw = message == null ? "" : message.trim();
        String t = raw.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (t.isEmpty()) {
            return Intent.of(Kind.HELP, "");
        }
        if (ctx.pendingApproval()) {
            if (NO.matcher(t).matches() && words(t) <= MAX_DECISION_WORDS) {
                return Intent.of(Kind.REJECT, raw);
            }
            if (isApproval(t)) {
                return new Intent(Kind.CONFIRM, raw, null, numbers(t), "", "rules");
            }
        }
        if (ctx.pendingClarification()) {
            if (NO.matcher(t).matches()) {
                return Intent.of(Kind.REJECT, raw);
            }
            // only answer-like messages fill the open questions; a different request ("move lunch to 12:30",
            // "check for conflicts") is routed normally instead of being swallowed as an answer
            boolean otherRequest = CREATE.matcher(t).find() || MODIFY.matcher(t).matches()
                    || OTHER_REQUEST.matcher(t).matches() || QUESTION_START.matcher(t).matches();
            if (!otherRequest && ANSWER_LIKE.matcher(t).matches()) {
                return Intent.of(Kind.CLARIFY, raw);
            }
        }
        if (t.matches("^(undo|revert|roll ?back)\\b.*") || t.contains("undo the last")) {
            return Intent.of(Kind.UNDO, raw);
        }
        if (t.matches("^redo\\b.*")) {
            return Intent.of(Kind.REDO, raw);
        }
        if (t.matches("^(help|\\?|what can you do|how do i use).*") || t.contains("what can you do")) {
            return Intent.of(Kind.HELP, raw);
        }
        if (t.matches(".*\\b(list|show|what are|which) (all )?(of )?(my |the )?events\\b.*")) {
            return Intent.of(Kind.LIST_EVENTS, raw);
        }
        if (t.matches(".*\\bsend\\b.*\\binvit.*")) {
            return Intent.of(Kind.SEND_INVITATIONS, raw);
        }
        if (t.matches(".*\\b(draft|write|prepare|create|compose|generate|make)\\b.*\\binvit.*") || t.matches("^invitations?\\b.*")) {
            return Intent.of(Kind.DRAFT_INVITATIONS, raw);
        }
        if (EMAIL.matcher(t).find() && t.matches(".*\\b(add|register|sign up|include|enrol|enroll|put)\\b.*")) {
            return Intent.of(Kind.ADD_ATTENDEE, raw);
        }
        if (ATTENDEE_WITHOUT_EMAIL.matcher(t).matches()) {
            // "add Bob Smith as a guest", "register Bob, bob-at-example": an attendee request with a missing or
            // malformed address - route it to the attendee feature so the organizer is asked for a valid e-mail
            return Intent.of(Kind.ADD_ATTENDEE, raw);
        }
        if (LIFECYCLE_CANCEL.matcher(t).find()) {
            return Intent.of(Kind.LIFECYCLE, "cancel");
        }
        if (LIFECYCLE_CONFIRM.matcher(t).find()) {
            return Intent.of(Kind.LIFECYCLE, "confirm");
        }
        if (LIFECYCLE_COMPLETE.matcher(t).find()) {
            return Intent.of(Kind.LIFECYCLE, "complete");
        }
        if (t.matches(".*\\bstart planning\\b.*")) {
            return Intent.of(Kind.LIFECYCLE, "start_planning");
        }
        if (t.matches(".*\\breopen\\b.*")) {
            return Intent.of(Kind.LIFECYCLE, "reopen");
        }
        boolean question = t.endsWith("?") || QUESTION_START.matcher(t).matches();
        if (CREATE.matcher(t).find() && !t.matches(".*\\b(agenda|budget|catering|tasks?|invitations?|venue)\\b.*")) {
            return Intent.of(Kind.CREATE_EVENT, raw);
        }
        if (t.matches(".*\\bvenues?\\b.*") && t.matches(".*\\b(recommend|suggest|find|search|options?|pick|choose|"
                + "look(ing)? for|best|which venue|need a|alternatives?|shortlist)\\b.*")) {
            return Intent.of(Kind.RECOMMEND_VENUES, raw);
        }
        if (t.matches(".*\\b(correct(ed|ion)?|adjusted|revised?)\\b.*\\b(agenda|schedule|plan|programme|program)\\b.*")) {
            return Intent.of(Kind.MODIFY_PLAN, raw); // adjust the existing agenda, do not generate a new one
        }
        if (t.matches(".*\\b(generate|create|draft|build|make|plan|propose|prepare|design|put together)\\b.*"
                + "\\b(agenda|schedule|programme|program|timetable|run ?of ?show)\\b.*")) {
            return Intent.of(Kind.GENERATE_AGENDA, raw);
        }
        if (t.matches(".*\\b(schedule|assign|slot|place|allocate)\\b.*\\bspeakers?\\b.*")) {
            return Intent.of(Kind.SCHEDULE_SPEAKERS, raw);
        }
        if (t.matches(".*\\b(conflicts?|clash(es)?|double[- ]?booked|overlap(s|ping)?)\\b.*")) {
            return Intent.of(Kind.CHECK_CONFLICTS, raw);
        }
        if (t.matches(".*\\bbudget\\b.*")) {
            if (t.matches(".*\\b(plan|breakdown|break down|propose|create|allocate|estimate|split|draft|build|prepare)\\b.*")) {
                return Intent.of(Kind.PLAN_BUDGET, raw);
            }
            return Intent.of(Kind.BUDGET_STATUS, raw);
        }
        if (t.matches(".*\\bcatering\\b.*") || t.matches(".*\\b(plan|arrange|organi[sz]e|propose|order|sort out)\\b.*"
                + "\\b(food|meals?|menu|lunch|snacks)\\b.*")) {
            return Intent.of(Kind.PLAN_CATERING, raw);
        }
        if (t.matches(".*\\b(tasks?|checklist|to-?dos?|action items|work ?breakdown)\\b.*") && !question) {
            return Intent.of(Kind.GENERATE_TASKS, raw);
        }
        if (t.matches(".*\\bexport\\b.*\\b(plan|event|agenda|summit|json)\\b.*") || t.matches(".*\\b(as|in|to) json\\b.*")) {
            return Intent.of(Kind.EXPORT_PLAN, raw);
        }
        if (t.matches(".*\\b(show|summari[sz]e|summary|status|details|overview)\\b.*")
                || t.matches(".*\\b(tell me about|what'?s|what is) (the |my |our )?(plan|event|agenda|current plan)\\b.*")) {
            return Intent.of(Kind.SHOW_EVENT, raw);
        }
        if (MODIFY.matcher(t).matches() && !question) {
            return Intent.of(Kind.MODIFY_PLAN, raw);
        }
        if (question) {
            return Intent.of(Kind.FAQ, raw);
        }
        if (words(t) <= 3) {
            // a bare "yes"/"no" with nothing waiting is still a decision, not an unknown request:
            // the assistant answers that nothing is waiting instead of refusing it as out of scope
            if (NO.matcher(t).matches()) {
                return Intent.of(Kind.REJECT, raw);
            }
            if (YES.matcher(t).matches()) {
                return new Intent(Kind.CONFIRM, raw, null, List.of(), "", "rules");
            }
        }
        return Intent.of(Kind.OUT_OF_SCOPE, raw);
    }

    /** A negation or hedge anywhere ("yes, but no", "ok wait") makes the reply ambiguous, so it is not approval. */
    private static final Pattern HEDGE = Pattern.compile(
            "\\b(no|not|nope|don'?t|never|but|wait|hold|instead|except|unless|later|maybe|reject|discard)\\b");

    /**
     * Phrases that may follow an explicit approval without making it ambiguous: "apply the proposal if it is still
     * valid, then show me the updated agenda" (KUMA Case 07). Validity is re-checked when the proposal is applied.
     */
    private static final Pattern BENIGN_APPROVAL_TAIL = Pattern.compile(
            ",?\\s*\\b(if|as long as|provided) (it|they|the proposal|the changes?) (is|are) still (valid|possible)\\b"
                    + "|,?\\s*\\b(and |then |and then )?(show|display|give) me the (updated|new|resulting|current) (agenda|plan)\\b");

    /** Whether the organizer also asked to see the plan after approving ("then show me the updated agenda"). */
    public static boolean asksToShowAfterApply(String message) {
        return message != null && BENIGN_APPROVAL_TAIL.matcher(message.toLowerCase(Locale.ROOT)).results()
                .anyMatch(r -> r.group().matches(".*\\b(show|display|give)\\b.*"));
    }

    /** Longest message that is still read as a plain approve/reject decision. */
    static final int MAX_DECISION_WORDS = 8;

    /**
     * Deterministic approval grammar. A state-changing approval is only accepted when the organizer's own
     * words are a short "yes"/"apply"/option-number reply - never because a model labelled a longer
     * message as CONFIRM (which a classification mistake or an injected instruction could do).
     */
    public static boolean isApproval(String message) {
        if (message == null) {
            return false;
        }
        String t = BENIGN_APPROVAL_TAIL.matcher(message.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " "))
                .replaceAll(" ").trim();
        if (t.isEmpty() || t.contains("?") || words(t) > MAX_DECISION_WORDS || NO.matcher(t).matches() || HEDGE.matcher(t).find()) {
            return false;
        }
        return YES.matcher(t).matches() || PICK.matcher(t).matches();
    }

    private static int words(String t) {
        return t.isBlank() ? 0 : t.trim().split("\\s+").length;
    }

    static List<Integer> numbers(String text) {
        List<Integer> out = new ArrayList<>();
        Matcher m = NUMBER.matcher(text);
        while (m.find()) {
            int n = Integer.parseInt(m.group(1));
            if (n > 0 && !out.contains(n)) {
                out.add(n);
            }
        }
        return out;
    }
}
