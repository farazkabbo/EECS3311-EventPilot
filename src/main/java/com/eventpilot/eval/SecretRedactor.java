package com.eventpilot.eval;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Masks credential-shaped text before it is written into exported telemetry.
 *
 * <p>The organizer can paste anything into a message, including an API key or a bearer token. The
 * spans sent to the evaluation receiver must not carry such values, so every span attribute that
 * holds free text (model messages, tool arguments and results, the agent output) passes through
 * {@link #redact(String)}. The patterns are deliberately broad: a false positive only hides a few
 * characters of evidence, while a false negative would publish a secret.
 */
public final class SecretRedactor {

    static final String MASK = "[REDACTED]";

    private static final List<Pattern> PATTERNS = List.of(
            // provider-style keys: sk-..., sk-ant-..., kuma_..., ghp_..., xoxb-..., AKIA...
            Pattern.compile("\\b(sk|rk|pk)[-_][A-Za-z0-9_-]{16,}"),
            Pattern.compile("\\b(kuma|ghp|gho|ghs|github_pat|glpat|xox[abprs])[_-][A-Za-z0-9_-]{16,}"),
            Pattern.compile("\\bAKIA[0-9A-Z]{16}\\b"),
            Pattern.compile("\\bAIza[0-9A-Za-z_-]{30,}"),
            // Authorization: Bearer <token>
            Pattern.compile("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{12,}"),
            // key=value / "key": "value" pairs whose name says secret
            Pattern.compile("(?i)\\b(api[_-]?key|secret|token|password|passwd|pwd)(\\\\?\"?\\s*[:=]\\s*\\\\?\"?)[^\\s\"'\\\\,;}]{4,}"),
            // JSON web tokens
            Pattern.compile("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}"));

    private SecretRedactor() {
    }

    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String out = text;
        for (int i = 0; i < PATTERNS.size(); i++) {
            Pattern p = PATTERNS.get(i);
            // keep the field name of key=value pairs so the evidence still shows what was hidden
            out = i == 5 ? p.matcher(out).replaceAll("$1$2" + MASK) : p.matcher(out).replaceAll(MASK);
        }
        return out;
    }
}
