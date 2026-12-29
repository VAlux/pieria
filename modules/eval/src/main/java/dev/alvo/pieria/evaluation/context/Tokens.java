package dev.alvo.pieria.evaluation.context;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.Encoding;
import com.knuddels.jtokkit.api.EncodingType;

/** Counts text ourselves, so an answer that misreports its own size is caught. */
final class Tokens {
  static final String TOKENIZER = "o200k_base";
  private static final Encoding ENCODING = Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.O200K_BASE);

  private Tokens() {
  }

  static int count(String text) {
    return ENCODING.countTokensOrdinary(text);
  }
}
