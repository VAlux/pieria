package dev.alvo.pieria.cli.command.filecontext;

import dev.alvo.pieria.cli.log.Logger;
import dev.alvo.pieria.cli.modules.daemon.DaemonUrls;
import dev.alvo.pieria.cli.modules.filecontext.Checkouts;
import dev.alvo.pieria.cli.modules.filecontext.ClaudeCodeFileHook;
import dev.alvo.pieria.cli.modules.filecontext.FileBinding;
import dev.alvo.pieria.cli.modules.filecontext.FileBindings;
import dev.alvo.pieria.cli.modules.harness.PathResolver;
import dev.alvo.pieria.cli.modules.hook.HarnessHookSpec;
import dev.alvo.pieria.cli.modules.update.BuildInfo;
import dev.alvo.pieria.client.ProfileClient;
import dev.alvo.pieria.client.exception.DaemonClientException;
import dev.alvo.pieria.mapping.ProfileResolver;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.Callable;

@Command(name = "enable", mixinStandardHelpOptions = true,
  description = "Switch it on for this checkout, one profile and one harness.")
public final class FileContextEnableCommand implements Callable<Integer> {

  private final Logger log = new Logger();
  @Spec CommandLine.Model.CommandSpec spec;

  @Option(names = "--harness", description = "Only claude-code can show such text without holding up the agent (default).")
  String harness = HarnessHookSpec.CLAUDE_CODE.id();

  @Option(names = "--profile", description = "Profile to read (default from project). Its sub-profiles are not read.")
  String profile;

  @Option(names = "--project-dir", description = "Folder the agent is started in (default: current directory).")
  Path projectDir = Path.of("");

  @Option(names = "--repository", paramLabel = "<id>",
    description = "The scanned checkout, when the daemon knows this folder by another path, as in Docker.")
  String repository;

  @Option(names = "--timeout-ms", description = "How long the hook may take, 1 to 5000 (default 200). Late text is dropped.")
  int timeoutMs = FileBinding.DEFAULT_TIMEOUT_MS;

  @Option(names = "--daemon-url", description = "Daemon base URL.")
  String daemonUrl;

  @Override
  public Integer call() {
    if (!harness.equals(HarnessHookSpec.CLAUDE_CODE.id())) {
      log.error("'{}' is not supported. Its agents can still ask, with the MCP tool 'context' and its 'paths'.", harness);
      return 2;
    }
    if (timeoutMs < 1 || timeoutMs > FileBinding.MAX_TIMEOUT_MS) {
      throw new CommandLine.ParameterException(spec.commandLine(), "--timeout-ms must be 1 to " + FileBinding.MAX_TIMEOUT_MS + ".");
    }
    Path project = projectDir.toAbsolutePath().normalize();
    String name = profile == null ? ProfileResolver.create(project).resolve() : ProfileResolver.normalize(profile);
    String url = DaemonUrls.resolve(daemonUrl);
    ProfileClient client = new ProfileClient(url, BuildInfo.clientIdentity());
    try {
      var checkout = Checkouts.find(client, name, project, repository);
      if (checkout.repository() == null) {
        log.error("Profile '{}' has not scanned {}. Run 'pieria onboard --source-code' first, or name the checkout with --repository.{}",
          name, checkout.root(), Checkouts.known(client.repositories(name).repositories()));
        return 1;
      }
      new ClaudeCodeFileHook().install(project, PathResolver.create().cliCommand(), log);
      FileBindings.ofUser().put(new FileBinding(checkout.root(), harness, name, checkout.repository(), url, timeoutMs));
      log.info("On. In {}, {} is told what you tied to a file in profile '{}'. New sessions pick it up.", checkout.root(), harness, name);
      return 0;
    } catch (DaemonClientException | IllegalArgumentException | IOException e) {
      log.error("{}", e.getMessage());
      return 1;
    }
  }
}
