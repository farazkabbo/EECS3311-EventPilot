package com.eventpilot.cli;

import picocli.CommandLine.Command;

/** Root CLI command. Every subcommand calls only the EventPlannerFacade. */
@Command(name = "eventpilot", mixinStandardHelpOptions = true, version = "EventPilot 0.2.0 (Stage 2)",
        description = "AI event-planning agent - command-line interface.",
        footer = {"",
                "Launch options (combine with any command):",
                "  --llm <claude|ollama|mock>  LLM provider for this run (default: LLM_PROVIDER",
                "                              in .env); aliases --llm-api and -LLMAPI",
                "  --model <id>                planning model, e.g. claude-sonnet-5-5",
                "  --light-model <id>          model for FAQ answers and invitations",
                "  --data <folder>             database and e-mail outbox folder (default: data)",
                "  -i, --input <task.txt>      run the agent on the task written in the file",
                "  --mode <create|change|ask>  what to do with the task (default: the file's",
                "                              'mode:' line, else create)",
                "",
                "Examples:",
                "  java -jar target/eventpilot.jar --llm claude --input samples/task.txt",
                "  java -jar target/eventpilot.jar --llm claude --input samples/task-change.txt",
                "  java -jar target/eventpilot.jar --llm mock -y agenda generate",
                "The API key is never a command-line option; it is read from .env only."},
        subcommands = {EventCliCommand.class, AttendeeCliCommand.class, SpeakerCliCommand.class,
                PlanningCliCommands.Venue.class, PlanningCliCommands.Agenda.class,
                ResourceCliCommands.BudgetCmd.class, ResourceCliCommands.Catering.class, ResourceCliCommands.Task.class,
                CommunicationCliCommands.Invite.class, CommunicationCliCommands.Ask.class,
                CommunicationCliCommands.Alerts.class, CommunicationCliCommands.Pref.class,
                CommunicationCliCommands.Ai.class, ShellCommand.class})
public class EventPilotCli extends BaseCliCommand {

    @Override
    protected int run() {
        picocli.CommandLine.usage(this, ctx.out());
        return 0;
    }
}
