package dev.alvo.pieria.documents.read.formats;

import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReader;
import dev.alvo.pieria.documents.read.Probe;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.support.CellBudget;
import dev.alvo.pieria.documents.read.support.SectionSplitter;
import dev.alvo.pieria.documents.read.support.TextDecoding;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/** Plain text: paragraphs packed into parts of at most {@code maxPartChars}. */
public final class PlainTextReader implements DocumentReader {

  private static final DocumentFormat FORMAT =
      new DocumentFormat(
          "txt", "Plain text", List.of("txt"), List.of("text/plain"), "text/plain", false);

  @Override
  public DocumentFormat format() {
    return FORMAT;
  }

  @Override
  public boolean recognizes(Probe probe) {
    return TextDecoding.looksLikeText(probe);
  }

  @Override
  public ReadDocument read(ReadInput input) {
    String text = TextDecoding.decode(input.bytes()).replace("\r\n", "\n").replace('\r', '\n');
    List<ReadPart> parts = new ArrayList<>();
    for (String piece : SectionSplitter.pack(text.strip(), input.limits().maxPartChars())) {
      String body = piece.strip();
      if (!body.isEmpty()) {
        parts.add(new ReadPart(new LinkedHashMap<>(), "part " + (parts.size() + 1), body));
      }
    }
    return new ReadDocument(null, null, new CellBudget(input).parts(parts));
  }
}
