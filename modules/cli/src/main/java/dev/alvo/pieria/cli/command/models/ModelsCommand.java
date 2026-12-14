package dev.alvo.pieria.cli.command.models;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/** {@code pieria models}: manage model providers and the small, big and embedding slots. */
@Command(
  name = "models",
  description = "Manage model providers and the small, big and embedding slots.",
  mixinStandardHelpOptions = true,
  subcommands = {
    ModelsListCommand.class,
    ModelsCommand.ProviderCommand.class,
    ModelsCommand.SlotCommand.class,
    ModelsTestCommand.class
  }
)
public final class ModelsCommand implements Runnable {

  @Spec
  CommandSpec spec;

  @Override
  public void run() {
    throw new CommandLine.ParameterException(spec.commandLine(), "Specify a subcommand.");
  }

  /** {@code pieria models provider}: add, update and remove saved providers. */
  @Command(name = "provider", description = "Add, update and remove model providers.", mixinStandardHelpOptions = true,
    subcommands = {ProviderAddCommand.class, ProviderUpdateCommand.class, ProviderRemoveCommand.class})
  public static final class ProviderCommand implements Runnable {
    @Spec
    CommandSpec spec;

    @Override
    public void run() {
      throw new CommandLine.ParameterException(spec.commandLine(), "Specify a subcommand.");
    }
  }

  /** {@code pieria models slot}: set a slot's models or clear its fallback. */
  @Command(name = "slot", description = "Set the model of a slot or clear its fallback.", mixinStandardHelpOptions = true,
    subcommands = {SlotSetCommand.class, SlotClearFallbackCommand.class})
  public static final class SlotCommand implements Runnable {
    @Spec
    CommandSpec spec;

    @Override
    public void run() {
      throw new CommandLine.ParameterException(spec.commandLine(), "Specify a subcommand.");
    }
  }
}
