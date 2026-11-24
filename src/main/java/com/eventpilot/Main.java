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

    private Main() {
    }

    public static void main(String[] args) {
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
