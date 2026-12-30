package dev.alvo.pieria.tools;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CommandScopeTests {
  @Test
  void readsTheModuleAndToolsACommandNames() {
    assertThat(CommandScope.of("./gradlew :daemon:test --tests 'Foo'")).isEqualTo(new CommandScope("daemon", List.of("gradle")));
    assertThat(CommandScope.of("cd x && CI=1 ./gradlew :modules:daemon:test")).isEqualTo(new CommandScope("modules/daemon", List.of("gradle")));
    assertThat(CommandScope.of("mvn -pl modules/api test | npm run lint")).isEqualTo(new CommandScope("modules/api", List.of("maven", "npm")));
  }

  @Test
  void namesNoModuleWhenThereIsNoneOrSeveral() {
    assertThat(CommandScope.of("./gradlew test").module()).isNull();
    assertThat(CommandScope.of("./gradlew :test").module()).isNull();
    assertThat(CommandScope.of("./gradlew :daemon:test :cli:test").module()).isNull();
    assertThat(CommandScope.of("echo :daemon:test")).isEqualTo(new CommandScope(null, List.of()));
    assertThat(CommandScope.of(null)).isEqualTo(new CommandScope(null, List.of()));
  }
}
