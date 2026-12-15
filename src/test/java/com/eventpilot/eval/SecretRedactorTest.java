package com.eventpilot.eval;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

/** Telemetry must never carry credential-shaped text (Codex review finding 3). */
class SecretRedactorTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "my key is sk-ant-api03-abcdefghijklmnopqrstuvwxyz0123",
        "OPENAI sk-proj-ABCDEFGHIJKLMNOPQRSTUV",
        "stripe sk_live_ABCDEFGHIJKLMNOPQRSTUV",
        "Authorization: Basic abcdef0123456789abcdef==",
        "token ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZ012345",
        "Authorization: Bearer abcdef0123456789abcdef",
        "aws AKIAABCDEFGHIJKLMNOP",
        "{\"api_key\": \"hunter2hunter2\"}",
        "password=CorrectHorse",
        "jwt eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.dozjgNryP4J3jVmNHl0w5N_XgL0n3I9PlFUP0THsR8U"})
    void credentialShapedValuesAreMasked(String text) {
        String out = SecretRedactor.redact(text);
        assertTrue(out.contains(SecretRedactor.MASK), out);
        assertFalse(out.matches(".*(abcdefghijklmnop|ABCDEFGHIJKLMNOP|hunter2|CorrectHorse|dozjgNry|abcdef0123456789).*"), out);
    }

    @Test
    void ordinaryPlanningTextIsUntouched() {
        String text = "Move the keynote to 10:30, budget $8000, task-12 for sk-8 room, contact priya@example.com";
        assertEquals(text, SecretRedactor.redact(text));
    }

    @Test
    void keyNamesAreKeptSoEvidenceShowsWhatWasHidden() {
        assertEquals("api_key=" + SecretRedactor.MASK, SecretRedactor.redact("api_key=abcd1234efgh"));
        assertNull(SecretRedactor.redact(null));
        assertEquals("", SecretRedactor.redact(""));
    }
}
