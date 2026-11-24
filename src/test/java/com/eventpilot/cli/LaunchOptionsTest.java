package com.eventpilot.cli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.eventpilot.EventPilotApp;
import com.eventpilot.Main;
import com.eventpilot.agent.llm.MockLLMProvider;
import com.eventpilot.agent.offline.OfflinePlanner;
import com.eventpilot.infra.AppConfig;
import com.eventpilot.infra.SqliteEventRepository;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LaunchOptionsTest {

    @TempDir
    Path tmp;

    @AfterEach
    void clearOverrides() {
        AppConfig.setLaunchOverrides(Map.of());
    }

    @Test
    void launchOptionsAreSplitOffAndTheRestIsKept() {
        LaunchOptions o = LaunchOptions.parse(new String[] {"--llm", "MOCK", "--model=claude-opus-5-5",
                "--data", "demo", "-y", "agenda", "generate"});
        assertEquals(Map.of("LLM_PROVIDER", "mock", "LLM_MODEL", "claude-opus-5-5", "EVENTPILOT_DATA_DIR", "demo"),
                o.configOverrides());
        assertEquals(List.of("-y", "agenda", "generate"), o.remaining());
        assertFalse(o.hasInput());
        assertEquals("ollama", LaunchOptions.parse(new String[] {"-LLMAPI", "ollama"}).configOverrides().get("LLM_PROVIDER"));
    }

    @Test
    void badValuesAreRejectedWithAClearMessage() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> LaunchOptions.parse(new String[] {"--llm", "gpt"}));
        assertTrue(e.getMessage().contains("claude, ollama, mock"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> LaunchOptions.parse(new String[] {"--input"}));
        assertThrows(IllegalArgumentException.class, () -> LaunchOptions.parse(new String[] {"--mode", "delete"}));
    }

    @Test
    void taskFileBecomesTheMatchingCommand() throws Exception {
        Path task = tmp.resolve("task.txt");
        Files.writeString(task, "# comment\nmode: change\nAdd a 15-minute break\nafter the keynote.\n");
        assertArrayEquals(new String[] {"agenda", "modify", "Add a 15-minute break after the keynote.", "-y"},
                LaunchOptions.parse(new String[] {"--input", task.toString(), "-y"}).taskCommand());
        assertArrayEquals(new String[] {"ask", "Add a 15-minute break after the keynote."},
                LaunchOptions.parse(new String[] {"--mode", "ask", "-i", task.toString()}).taskCommand());

        Files.writeString(task, "Plan a meetup for 50 people");
        assertEquals("event", LaunchOptions.parse(new String[] {"--input", task.toString()}).taskCommand()[0]);

        Files.writeString(task, "# only a comment\n");
        assertThrows(IllegalArgumentException.class,
                () -> LaunchOptions.parse(new String[] {"--input", task.toString()}).taskCommand());
        assertThrows(IllegalArgumentException.class,
                () -> LaunchOptions.parse(new String[] {"--input", tmp.resolve("missing.txt").toString()}).taskCommand());
        Files.writeString(task, "Plan a meetup");
        assertThrows(IllegalArgumentException.class,
                () -> LaunchOptions.parse(new String[] {"--input", task.toString(), "event", "list"}).taskCommand());
    }

    @Test
    void launchOverridesWinOverTheEnvironment() {
        AppConfig.setLaunchOverrides(Map.of("LLM_PROVIDER", "ollama"));
        assertEquals("ollama", AppConfig.load().llmProvider());
    }

    @Test
    void sampleTaskFileRunsTheAgentEndToEnd() {
        String[] cmd = LaunchOptions.parse(new String[] {"--input", "samples/task.txt"}).taskCommand();
        EventPilotApp app = EventPilotApp.bootstrap(AppConfig.of(Map.of("EVENTPILOT_DATA_DIR", tmp.toString())),
                new SqliteEventRepository(tmp.resolve("eventpilot.db")), new MockLLMProvider(new OfflinePlanner()),
                Clock.systemDefaultZone());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int code = Main.runCli(app, cmd, new PrintStream(out, true, StandardCharsets.UTF_8),
                new ByteArrayInputStream(new byte[0]));
        String text = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, text);
        assertTrue(text.contains("Created"), text);
    }
}
