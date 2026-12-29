package dev.alvo.pieria.freshness;

import dev.alvo.pieria.domain.freshness.Dependency.Kind;
import dev.alvo.pieria.domain.freshness.Dependency.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class DependencyMatcherTests {
  private static final Target STOP = symbol("com.x.Bar#stop(0)");
  private static final Target FOO_A = file("modules/a/src/Foo.java");
  private static final Target BAR = file("modules/a/src/Bar.java");
  private final DependencyMatcher matcher = new DependencyMatcher(
    List.of(FOO_A, file("modules/b/src/Foo.java"), BAR, file("web/index.ts"), file("Makefile"),
      file("main.ts"), file("web/main.ts")),
    List.of(symbol("com.x.Bar"), symbol("com.x.Bar#run(1)"), symbol("com.x.Bar#run(2)"), symbol("com.x.Bar#go(1)"), symbol("com.x.Bar#go(1)~2"), STOP, symbol("render")));

  private static Target file(String path) {
    return new Target(Kind.CODE_FILE, "r", path, "", null);
  }

  /** As the store lists them: the label is the name without its parameter count. */
  private static Target symbol(String name) {
    return new Target(Kind.CODE_SYMBOL, "r", "modules/a/src/Bar.java", name, name.replaceFirst("\\(.*", ""));
  }

  @ParameterizedTest
  @ValueSource(strings = {"see modules/a/src/Foo.java:52.", "`a/src/Foo.java`", "(./modules/a/src/Foo.java)", "Uses a/src/Foo.java."})
  void aFullPathOrAUniqueEndingMatches(String text) {
    assertThat(matcher.match(text)).containsExactly(FOO_A);
  }

  @Test void aUniqueBareFileNameMatchesOnce() {
    assertThat(matcher.match("Bar.java and again Bar.java, a/src/Bar.java")).containsExactly(BAR);
  }

  @ParameterizedTest
  @ValueSource(strings = {
    "Foo.java",                        // two files
    "FooBar.java", "Bar.javax", "a/src/Bar.java.bak", // inside a longer name
    "other/src/Bar.java", "/Users/me/x/Bar.java",     // another directory
    "com.x.Bar#run", "com.x.Bar#go",   // two overloads
    "main.ts",                         // one at the root and one below it
    "Bar", "render", "Makefile", "console.log", "index.js", "",
    "https://x.io/web/index.ts", "git+ssh://x.io/a/src/Bar.java"})
  void anythingAmbiguousOrUnindexedMatchesNothing(String text) {
    assertThat(matcher.match(text)).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"com.x.Bar#stop", "call com.x.Bar#stop().", "`com.x.Bar#stop`"})
  void aQualifiedNameMatchesWithoutItsArity(String text) {
    assertThat(matcher.match(text)).containsExactly(STOP);
  }

  @Test void aSymbolReplacesItsOwnFile() {
    assertThat(matcher.match("com.x.Bar#stop in Bar.java, unlike web/index.ts")).containsExactly(STOP, file("web/index.ts"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"a", "a.", "a/", "a#", ".", "-", "a://", "a+"})
  void longTextIsReadQuickly(String piece) {
    assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
      assertThat(matcher.match(piece.repeat(100_000) + "z web/index.ts")).containsExactly(file("web/index.ts")));
  }
}
