package dev.alvo.pieria.documents.read;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReadPartTests {

  @Test
  void longLabelsAndLocatorStringsAreCut() {
    Map<String, Object> locator = new LinkedHashMap<>();
    locator.put("sheet", "S".repeat(100_000));
    locator.put("slide", 3);
    var part = new ReadPart(locator, "L".repeat(500), "text");
    assertThat(part.label()).hasSize(200).endsWith("…");
    assertThat(part.locator().get("sheet")).isEqualTo("S".repeat(199) + "…");
    assertThat(part.locator()).containsEntry("slide", 3);
    assertThat(part.locator().keySet()).containsExactly("sheet", "slide");
  }

  @Test
  void shortNamesAreUnchanged() {
    var part = new ReadPart(Map.of("section", "x".repeat(200)), "y".repeat(200), "t");
    assertThat(part.label()).isEqualTo("y".repeat(200));
    assertThat(part.locator().get("section")).isEqualTo("x".repeat(200));
  }
}
