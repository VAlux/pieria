package dev.alvo.pieria.cli.modules.harness;

import dev.alvo.pieria.tools.StringKit;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Builds the single command string a harness config stores for a hook.
 *
 * <p>Quoting is not cosmetic: a Windows install path is routinely
 * {@code C:\Users\First Last\AppData\...}, and an unquoted executable would be split at the space.
 * Destination overrides use URL-safe Base64 so they remain literal arguments on every harness.
 */
public final class HookCommandLine {

  private HookCommandLine() {
  }

  public static String of(String executable, String... args) {
    StringBuilder command = new StringBuilder(StringKit.quoteIfSpaced(executable));
    for (String arg : args) {
      command.append(' ').append(arg);
    }
    return command.toString();
  }

  static String forHook(WiringContext context, String harness, String command) {
    return of(context.cliCommand(), "hook", harness, command) + destinationOptions(context);
  }

  static String destinationOptions(WiringContext context) {
    String options = " --daemon-url-b64=" + encode(context.daemonUrl());
    return context.hasProfile() ? options + " --profile-b64=" + encode(context.profile()) : options;
  }

  private static String encode(String value) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }
}
