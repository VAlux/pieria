package dev.alvo.pieria.documents.read;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ReadLimitsTests {

  @Test
  void aSmallFileMayStillProduceTheMinimum() {
    assertThat(ReadLimits.standard().maxTextChars(600)).isEqualTo(32_000_000L);
    assertThat(ReadLimits.standard().maxTextChars(0)).isEqualTo(32_000_000L);
  }

  @Test
  void aLargerFileMayProduceFiftyCharactersPerByte() {
    assertThat(ReadLimits.standard().maxTextChars(1_000_000)).isEqualTo(50_000_000L);
  }

  @Test
  void noFileMayProduceMoreThanTheTotalLimit() {
    ReadLimits standard = ReadLimits.standard();
    assertThat(standard.maxTextChars(25L << 20)).isEqualTo(standard.maxTotalBytes());
    assertThat(standard.maxTextChars(Long.MAX_VALUE)).isEqualTo(standard.maxTotalBytes());
  }
}
