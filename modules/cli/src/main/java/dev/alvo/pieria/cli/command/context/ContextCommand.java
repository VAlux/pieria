package dev.alvo.pieria.cli.command.context;

import dev.alvo.pieria.api.request.ContextRequest;
import dev.alvo.pieria.api.request.ContextRequest.Delivery;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.cli.modules.daemon.DaemonUrls;
import dev.alvo.pieria.cli.modules.filecontext.CheckoutPaths;
import dev.alvo.pieria.cli.modules.filecontext.Checkouts;
import dev.alvo.pieria.cli.modules.update.BuildInfo;
import dev.alvo.pieria.cli.modules.update.CommandRunner;
import dev.alvo.pieria.client.ProfileClient;
import dev.alvo.pieria.client.exception.DaemonClientException;
import dev.alvo.pieria.mapping.ProfileResolver;
import dev.alvo.pieria.mapping.Worktree;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;

@Command(name = "context", mixinStandardHelpOptions = true,
  description = "Get ranked evidence within a token budget or expand a context handle.")
public final class ContextCommand implements Callable<Integer> {
  @Spec CommandLine.Model.CommandSpec spec;

  @Parameters(index = "0", arity = "0..1", paramLabel = "<query>", description = "Evidence to retrieve.")
  String query;

  @Option(names = "--expand", paramLabel = "<handle>", description = "Open one piece of an earlier result.")
  String handle;

  @Option(names = {"--token-budget", "--budget"}, description = "o200k_base tokens, 1 to 16384 (default 1500).")
  Integer budget;

  @Option(names = "--profile", description = "Profile name (default from project).")
  String profile;

  @Option(names = "--project-dir", description = "Resolve the profile from this directory.")
  Path projectDir = Path.of("");

  @Option(names = "--daemon-url", description = "Daemon base URL.")
  String daemonUrl;

  @Option(names = "--as-of", description = "World time, ISO timestamp with offset.")
  String asOf;

  @Option(names = "--known-as-of", description = "Knowledge cutoff, ISO timestamp with offset.")
  String knownAsOf;

  @Option(names = "--source", description = "Include a source ID. Repeatable.")
  List<String> sources;

  @Option(names = "--exclude-source", description = "Exclude a source ID. Repeatable.")
  List<String> excluded;

  @Option(names = "--delivery", paramLabel = "<all|unseen>",
    description = "With unseen, leave out what this context window already received. Needs --session and --generation.")
  String delivery;

  @Option(names = "--session", description = "Your session id, for --delivery unseen.")
  String session;

  @Option(names = "--generation",
    description = "Your id for the current context window. Change it whenever the window loses text, as on compaction.")
  String generation;

  @Option(names = "--subagent", description = "The subagent asking, for --delivery unseen.")
  String subagent;

  @Option(names = "--command", paramLabel = "<command>",
    description = "The command that failed. It is only read, never run. Offers a remedy learned for this failure.")
  String command;

  @Option(names = "--failure", paramLabel = "<class>",
    description = "What went wrong, for --command: test.failed, compile.failed or dependency.unresolved.")
  String failure;

  @Option(names = "--module", description = "The module, for --command. Read from the command when it names one.")
  String module;

  @Option(names = "--stack", description = "A build tool or language in use, for --command. Repeatable; the command's own tools are added.")
  List<String> stack;

  @Option(names = "--role", description = "The role of the work, for --command, if your traces declare one.")
  String role;

  @Option(names = "--path", paramLabel = "<path>",
    description = "A file or folder you work on. What people tied to it comes first; the query may then be left out. Repeatable, at most 20.")
  List<Path> paths;

  @Option(names = "--changed", description = "Like --path for every tracked file that differs from the last commit.")
  boolean changed;

  @Option(names = "--repository", paramLabel = "<id>",
    description = "The scanned checkout --path belongs to, when the daemon knows it by another path, as in Docker.")
  String repository;

  @Option(names = "--usage", description = "Take part in usage counting, if the profile has it on. Prints a receipt to standard error;"
    + " later tell 'pieria usage report' which pieces you cited or acted on.")
  boolean usage;

  @Option(names = "--run", paramLabel = "<id>",
    description = "For --usage: a random id for your current run, 8 to 64 letters, digits, - or _, so repeated questions count once.")
  String run;

  @Option(names = "--json", description = "Print metadata, token counts and omitted handles as JSON.")
  boolean json;

  @Override
  public Integer call() {
    var cli = spec.commandLine();
    boolean places = paths != null || changed;
    if ((query != null || places) == (handle != null)) {
      throw new CommandLine.ParameterException(cli, "Provide either a query, --path or --changed, or --expand <handle>.");
    }
    if (repository != null && !places) {
      throw new CommandLine.ParameterException(cli, "--repository needs --path or --changed.");
    }
    if (handle != null && (asOf != null || knownAsOf != null || sources != null || excluded != null)) {
      throw new CommandLine.ParameterException(cli, "Expansion inherits the original times and source filters.");
    }
    if (handle != null && (delivery != null || session != null || generation != null || subagent != null)) {
      throw new CommandLine.ParameterException(cli, "Expansion always opens the piece. Leave out the delivery options.");
    }
    if (command == null && (failure != null || module != null || stack != null || role != null)) {
      throw new CommandLine.ParameterException(cli, "--failure, --module, --stack and --role need --command.");
    }
    if (handle != null && command != null) {
      throw new CommandLine.ParameterException(cli, "Expansion opens one piece. Leave out --command.");
    }
    if (handle != null && usage) {
      throw new CommandLine.ParameterException(cli, "Opening a piece is counted by itself. Leave out --usage.");
    }
    if (run != null && !usage) {
      throw new CommandLine.ParameterException(cli, "--run needs --usage.");
    }
    Delivery mode;
    try {
      mode = delivery == null ? null : Delivery.fromWire(delivery);
    } catch (IllegalArgumentException e) {
      throw new CommandLine.ParameterException(cli, "--delivery must be all or unseen.");
    }
    if (mode == Delivery.UNSEEN && (session == null || session.isBlank() || generation == null || generation.isBlank())) {
      throw new CommandLine.ParameterException(cli, "--delivery unseen needs --session and --generation.");
    }
    Path project = projectDir.toAbsolutePath().normalize();
    String name = profile == null ? ProfileResolver.create(project).resolve()
      : ProfileResolver.normalize(profile);
    ProfileClient client = new ProfileClient(DaemonUrls.resolve(daemonUrl), BuildInfo.clientIdentity());
    try {
      Places at = places ? places(client, name, project) : new Places(null, null);
      if (query == null && handle == null && at.paths.isEmpty()) {
        cli.getErr().println("No tracked file has changed.");
        return 0;
      }
      ContextResponse result = handle == null
        ? client.context(name, new ContextRequest(query, budget, asOf, knownAsOf, sources, excluded,
          mode, session, generation, mode == Delivery.UNSEEN ? Worktree.id(project).orElse(null) : null, subagent,
          command == null ? null : ContextRequest.Work.of(command, module, stack, failure, role),
          usage ? new ContextRequest.Usage(run, List.of("mentioned", "applied")) : null,
          at.paths == null || at.paths.isEmpty() ? null : at.repository, at.paths == null || at.paths.isEmpty() ? null : at.paths, null))
        : client.expandContext(name, new ContextRequest.Expand(handle, budget));
      if (json) cli.getOut().println(client.toJson(result));
      else cli.getOut().print(result.text());
      cli.getOut().flush();
      boolean printed = !cli.getOut().checkError();
      boolean settled = result.deliveryId() != null && settle(client, name, result.deliveryId(), printed);
      if (settled && printed && Boolean.TRUE.equals(result.measured()) && !json) {
        cli.getErr().println("Usage receipt: " + result.deliveryId());
      }
      if (result.deliveryStatus() != null && !json) cli.getErr().println(switch (result.deliveryStatus()) {
        case "all_seen" -> "Nothing new: this context window already received every match.";
        case "pending_delivery" -> "Another request is delivering these matches. Try again in "
          + result.retryAfterSeconds() + " s.";
        default -> "No matches.";
      });
      return printed ? 0 : 1;
    } catch (DaemonClientException | IOException e) {
      cli.getErr().println(e.getMessage());
      return 1;
    }
  }

  private record Places(String repository, List<String> paths) {
  }

  private Places places(ProfileClient client, String name, Path project) throws IOException {
    Checkouts.Checkout checkout;
    try {
      checkout = Checkouts.find(client, name, project, repository);
    } catch (IllegalArgumentException e) {
      throw new CommandLine.ParameterException(spec.commandLine(), e.getMessage());
    }
    Set<String> found = new LinkedHashSet<>();
    for (Path path : paths == null ? List.<Path>of() : paths) {
      found.add(CheckoutPaths.relative(checkout.root(), project.resolve(path)).orElseThrow(() -> new CommandLine.ParameterException(
        spec.commandLine(), "'" + path + "' is not inside " + checkout.root() + ".")));
    }
    if (changed) found.addAll(changedFiles(checkout.root()));
    if (found.size() > ContextRequest.MAX_PATHS) {
      spec.commandLine().getErr().println("Asking about the first " + ContextRequest.MAX_PATHS + " of " + found.size() + " files.");
    }
    return new Places(checkout.repository(), found.stream().limit(ContextRequest.MAX_PATHS).toList());
  }

  /** Names only; what changed in them stays here. */
  private static List<String> changedFiles(Path root) throws IOException {
    var run = CommandRunner.real().run(List.of("git", "-C", root.toString(), "-c", "core.safecrlf=false", "diff", "--name-only", "--relative", "-z", "HEAD"));
    if (!run.ok()) throw new IOException("git could not list the changed files: " + run.output().strip());
    return Arrays.stream(run.output().split("\0")).filter(name -> !name.isEmpty())
      .flatMap(name -> CheckoutPaths.relative(root, root.resolve(name)).stream()).toList();
  }

  /** The text is already printed, so a lost receipt is no failure: the daemon offers the same evidence again. */
  private static boolean settle(ProfileClient client, String profile, String deliveryId, boolean printed) {
    try {
      client.settleContext(profile, deliveryId, printed);
      return true;
    } catch (DaemonClientException ignored) {
      return false; // The claim lapses on its own.
    }
  }
}
