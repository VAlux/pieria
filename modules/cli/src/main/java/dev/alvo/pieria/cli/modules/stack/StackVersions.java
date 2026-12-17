package dev.alvo.pieria.cli.modules.stack;

import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Compares Pieria release tags ({@code v} followed by dot-separated numbers). Anything else, such as
 * {@code dev} or a hand-picked tag, is not a release and is never compared.
 */
public final class StackVersions {

  private static final Pattern RELEASE = Pattern.compile("v\\d+(\\.\\d+)*");

  private StackVersions() {
  }

  public static boolean isRelease(String tag) {
    return tag != null && RELEASE.matcher(tag).matches();
  }

  /** Numeric comparison of two release tags; missing trailing parts count as zero. */
  public static int compare(String a, String b) {
    String[] left = a.substring(1).split("\\.");
    String[] right = b.substring(1).split("\\.");
    for (int i = 0; i < Math.max(left.length, right.length); i++) {
      long l = i < left.length ? Long.parseLong(left[i]) : 0;
      long r = i < right.length ? Long.parseLong(right[i]) : 0;
      if (l != r) {
        return Long.compare(l, r);
      }
    }
    return 0;
  }

  /** The highest release among {@code runningTags} that is newer than {@code pinned}, if any. */
  public static Optional<String> newerThan(String pinned, List<String> runningTags) {
    if (!isRelease(pinned)) {
      return Optional.empty();
    }
    return runningTags.stream()
      .filter(StackVersions::isRelease)
      .filter(tag -> compare(tag, pinned) > 0)
      .max(StackVersions::compare);
  }
}
