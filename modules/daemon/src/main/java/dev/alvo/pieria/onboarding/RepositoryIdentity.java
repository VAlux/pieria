package dev.alvo.pieria.onboarding;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Names the git remote, and the part of the repository, that a scan read, so that a checkout is recognized after its folder
 * moved. The scheme is dropped, so clones agree, and so are user info and a query, which may hold a token.
 */
final class RepositoryIdentity {

  private static final Pattern URL = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*://([^/]*)(/.*)?");
  /** {@code git@host:path}, which is not a URL. */
  private static final Pattern SCP = Pattern.compile("([^/:]+):(?!//)(.+)");

  private RepositoryIdentity() {
  }

  /** Empty without a remote, or without git. */
  static Optional<String> remote(Path root) {
    return git(root, "config", "--get", "remote.origin.url")
      .flatMap(remote -> git(root, "rev-parse", "--show-prefix").map(prefix -> normalize(remote, prefix)));
  }

  static String normalize(String remote, String prefix) {
    String value = remote.strip();
    int query = value.indexOf('?');
    if (query >= 0) {
      value = value.substring(0, query);
    }
    Matcher url = URL.matcher(value);
    Matcher scp = SCP.matcher(value);
    if (url.matches()) {
      value = host(url.group(1)) + (url.group(2) == null ? "" : url.group(2));
    } else if (scp.matches()) {
      value = host(scp.group(1)) + "/" + scp.group(2);
    }
    value = trimSlashes(value);
    if (value.endsWith(".git")) {
      value = trimSlashes(value.substring(0, value.length() - 4));
    }
    String scope = trimSlashes(prefix.strip());
    return scope.isEmpty() ? value : value + "//" + scope;
  }

  /** The host alone: user info ends at the last {@code @}, since an unescaped password may hold one. */
  private static String host(String authority) {
    String host = authority.substring(authority.lastIndexOf('@') + 1);
    return host.replaceFirst(":\\d*$", "").toLowerCase(Locale.ROOT);
  }

  private static String trimSlashes(String value) {
    return value.replaceFirst("/+$", "");
  }

  private static Optional<String> git(Path root, String... arguments) {
    List<String> command = new ArrayList<>(List.of("git"));
    command.addAll(List.of(arguments));
    try {
      Process process = new ProcessBuilder(command).directory(root.toFile())
        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
      String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
      return process.waitFor() == 0 ? Optional.of(output) : Optional.empty();
    } catch (IOException e) {
      return Optional.empty();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    }
  }
}
