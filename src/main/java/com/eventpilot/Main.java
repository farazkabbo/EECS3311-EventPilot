package com.eventpilot;

import com.eventpilot.cli.BaseCliCommand;
import com.eventpilot.cli.CliContext;
import com.eventpilot.cli.EventPilotCli;
import com.eventpilot.cli.LaunchOptions;
import com.eventpilot.infra.AppConfig;
import java.io.InputStream;
import java.io.PrintStream;
import picocli.CommandLine;

/**
 * Entry point: no arguments (or "gui") starts the GUI, anything else runs the CLI.
 * Launch options such as {@code --llm mock} or {@code --input task.txt} are handled first (see {@link LaunchOptions}).
 */
public final class Main {

    /** KUMA evaluation mode: one JSON line in, one JSON line out, one agent session per process. */
    public static final String EVAL_SESSION = "--eval-session";

    private Main() {
    }

    /**
     * {@code java -jar eventpilot.jar --eval-session [--llm mock|claude] [--model ...]}. Handled before
     * anything that could print to stdout. Uses a throw-away data folder (the e-mail outbox) and an
     * in-memory repository, so evaluation Cases never touch or share the normal database.
     */
    private static void startEvalSession(String[] args) {
        LaunchOptions launch;
        try {
            launch = LaunchOptions.parse(java.util.Arrays.stream(args).filter(a -> !a.equals(EVAL_SESSION))
                    .toArray(String[]::new));
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            System.exit(64);
            return;
        }
        if (!launch.remaining().isEmpty() || launch.hasInput()) {
            System.err.println("Usage: java -jar eventpilot.jar --eval-session [--llm claude|ollama|mock] [--model id]");
            System.exit(2);
            return;
        }
        java.util.Map<String, String> overrides = new java.util.HashMap<>(launch.configOverrides());
        try {
            overrides.put("EVENTPILOT_DATA_DIR", java.nio.file.Files.createTempDirectory("eventpilot-eval").toString());
        } catch (java.io.IOException e) {
            System.err.println("Cannot create a temporary data folder: " + e.getMessage());
            System.exit(1);
            return;
        }
        AppConfig.setLaunchOverrides(overrides);
        com.eventpilot.eval.EvalMain.start(AppConfig.load());
    }

    public static void main(String[] args) {
        if (java.util.Arrays.asList(args).contains(EVAL_SESSION)) {
            startEvalSession(args);
            return;
        }
        LaunchOptions launch;
        String[] cliArgs;
        try {
            launch = LaunchOptions.parse(args);
            cliArgs = launch.hasInput() ? launch.taskCommand() : launch.remaining().toArray(String[]::new);
        } catch (IllegalArgumentException e) {
            System.err.println("Error: " + e.getMessage());
            System.err.println("Run with --help to see the options.");
            System.exit(64);
            return;
        }
        AppConfig.setLaunchOverrides(launch.configOverrides());
        AppConfig config = AppConfig.load();
        String requested = launch.configOverrides().get("LLM_PROVIDER");
        if ("claude".equals(requested) && config.anthropicApiKey().isEmpty()) {
            System.err.println("Warning: --llm claude was given but no ANTHROPIC_API_KEY is set in .env or the "
                    + "environment; using the offline planner (mock) instead.");
        }
        if (cliArgs.length == 0 || cliArgs[0].equalsIgnoreCase("gui")) {
            javafx.application.Application.launch(com.eventpilot.gui.EventPilotGui.class);
            return;
        }
        if (launch.hasInput()) {
            System.out.println("Task from " + launch.inputPath() + " -> eventpilot "
                    + String.join(" ", java.util.Arrays.copyOf(cliArgs, cliArgs[0].equals("ask") ? 1 : 2))
                    + "  (AI: " + config.llmProvider() + ")");
        }
        System.exit(runCli(EventPilotApp.bootstrap(config), cliArgs, System.out, System.in));
    }

    public static int runCli(EventPilotApp app, String[] args, PrintStream out, InputStream in) {
        BaseCliCommand.setContext(new CliContext(app, out, in));
        CommandLine cli = new CommandLine(new EventPilotCli()).setCaseInsensitiveEnumValuesAllowed(true);
        cli.setOut(new java.io.PrintWriter(out, true));
        BaseCliCommand.Common.reset();
        return cli.execute(args);
    }
}
