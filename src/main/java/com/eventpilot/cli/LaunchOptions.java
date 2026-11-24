package com.eventpilot.cli;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Options read before the application starts, because they decide how it is built (which LLM,
 * which model, which data folder) or what it runs (a task file). They can be combined with any
 * normal command:
 *
 * <pre>
 *   java -jar eventpilot.jar --llm claude --input task.txt
 *   java -jar eventpilot.jar --llm mock --data demo-data event list
 * </pre>
 *
 * Everything that is not a launch option is passed on to the normal picocli command line.
 */
public final class LaunchOptions {

    /** What the agent should do with the text of a task file. */
    public enum Mode {
        /** F01: plan a new event from the description. */
        CREATE,
        /** F12: change the plan of the selected event. */
        CHANGE,
        /** F11: answer an attendee question about the selected event. */
        ASK
    }

    static final Set<String> PROVIDERS = Set.of("claude", "ollama", "mock");

    private final Map<String, String> config = new LinkedHashMap<>();
    private final List<String> rest = new ArrayList<>();
    private Path input;
    private Mode mode;

    private LaunchOptions() {
    }

    /** Splits the launch options off the command line. Throws {@link IllegalArgumentException} on bad values. */
    public static LaunchOptions parse(String[] args) {
        LaunchOptions o = new LaunchOptions();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            String name = arg;
            String value = null;
            int eq = arg.indexOf('=');
            if (arg.startsWith("-") && eq > 0) {
                name = arg.substring(0, eq);
                value = arg.substring(eq + 1);
            }
            String key = switch (name.toLowerCase(Locale.ROOT)) {
                case "--llm", "--llm-api", "-llmapi", "--provider" -> "LLM_PROVIDER";
                case "--model" -> "LLM_MODEL";
                case "--light-model" -> "LLM_LIGHT_MODEL";
                case "--data" -> "EVENTPILOT_DATA_DIR";
                case "--input", "-input", "-i" -> "input";
                case "--mode" -> "mode";
                default -> null;
            };
            if (key == null) {
                o.rest.add(arg);
                continue;
            }
            if (value == null) {
                if (i + 1 >= args.length || args[i + 1].isBlank()) {
                    throw new IllegalArgumentException("Missing value after " + name);
                }
                value = args[++i];
            }
            switch (key) {
                case "LLM_PROVIDER" -> {
                    String p = value.toLowerCase(Locale.ROOT);
                    if (!PROVIDERS.contains(p)) {
                        throw new IllegalArgumentException("Unknown LLM provider '" + value
                                + "'. Use one of: claude, ollama, mock.");
                    }
                    o.config.put(key, p);
                }
                case "input" -> o.input = Path.of(value);
                case "mode" -> o.mode = parseMode(value);
                default -> o.config.put(key, value);
            }
        }
        return o;
    }

    private static Mode parseMode(String value) {
        try {
            return Mode.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown mode '" + value + "'. Use one of: create, change, ask.");
        }
    }

    /** Configuration values that override .env and the environment for this run. */
    public Map<String, String> configOverrides() {
        return Map.copyOf(config);
    }

    /** The remaining (normal) command-line arguments. */
    public List<String> remaining() {
        return List.copyOf(rest);
    }

    public Path inputPath() {
        return input;
    }

    public boolean hasInput() {
        return input != null;
    }

    /**
     * Turns the task file into the equivalent normal command, e.g. {@code event create "<text>"},
     * followed by any remaining options such as {@code -y} or {@code -e <id>}.
     */
    public String[] taskCommand() {
        String text;
        try {
            text = Files.readString(input, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read the task file " + input + ": " + e.getMessage());
        }
        Task task = Task.parse(text);
        Mode m = mode != null ? mode : task.mode() != null ? task.mode() : Mode.CREATE;
        if (task.text().isBlank()) {
            throw new IllegalArgumentException("The task file " + input + " is empty.");
        }
        for (String r : rest) {
            if (!r.startsWith("-")) {
                throw new IllegalArgumentException("--input cannot be combined with the command '" + r
                        + "'. Put the task in the file, or run the command without --input.");
            }
        }
        List<String> cmd = new ArrayList<>(switch (m) {
            case CREATE -> List.of("event", "create");
            case CHANGE -> List.of("agenda", "modify");
            case ASK -> List.of("ask");
        });
        cmd.add(task.text());
        cmd.addAll(rest);
        return cmd.toArray(String[]::new);
    }

    /** A task file: optional {@code mode: ...} line, {@code #} comment lines, and the task text. */
    record Task(Mode mode, String text) {
        static Task parse(String content) {
            Mode mode = null;
            List<String> lines = new ArrayList<>();
            for (String raw : content.replace("\r", "").split("\n")) {
                String line = raw.strip();
                if (line.startsWith("#")) {
                    continue;
                }
                if (mode == null && lines.isEmpty() && line.toLowerCase(Locale.ROOT).startsWith("mode:")) {
                    mode = parseMode(line.substring(5));
                    continue;
                }
                if (!line.isEmpty() || !lines.isEmpty()) {
                    lines.add(line);
                }
            }
            return new Task(mode, String.join(" ", lines).replaceAll("\\s+", " ").strip());
        }
    }
}
