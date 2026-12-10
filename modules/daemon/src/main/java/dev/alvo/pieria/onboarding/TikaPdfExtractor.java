package dev.alvo.pieria.onboarding;

import dev.alvo.pieria.documents.read.DocumentReaders;
import dev.alvo.pieria.documents.read.ReadDocument;
import dev.alvo.pieria.documents.read.ReadInput;
import dev.alvo.pieria.documents.read.ReadLimits;
import dev.alvo.pieria.documents.read.ReadPart;
import dev.alvo.pieria.documents.read.UnreadableDocumentException;
import dev.alvo.pieria.documents.read.formats.PdfReader;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Production {@link PdfExtractor}: reads the file with the document-readers module's
 * {@link PdfReader} (Apache Tika's PDF parser, no OCR, no image extraction) and joins the page
 * texts with a blank line. Long pages are never truncated, so a large PDF is returned whole. The
 * document title comes from the PDF metadata when present.
 *
 * <p>Inputs are already known to be PDFs (selected by extension in {@code PdfDiscovery}), so the
 * reader is used directly rather than through the format registry.
 */
@Component
public class TikaPdfExtractor implements PdfExtractor {

  private final PdfReader reader = new PdfReader();

  @Override
  public ExtractedPdf extract(Path pdf) {
    try {
      byte[] bytes = Files.readAllBytes(pdf);
      ReadDocument document =
          DocumentReaders.read(reader, new ReadInput(bytes, pdf.getFileName().toString(), null, ReadLimits.standard()));
      String title = document.title();
      String text = pageTexts(document).stream().collect(Collectors.joining("\n\n"));
      return new ExtractedPdf(title == null ? "" : title.strip(), text);
    } catch (IOException | UnreadableDocumentException e) {
      throw new PdfExtractException("failed to extract " + pdf.getFileName() + ": " + e.getMessage(), e);
    }
  }

  /** One text per page: the pieces a long page was split into are rejoined without a blank line. */
  private static List<String> pageTexts(ReadDocument document) {
    List<String> texts = new ArrayList<>();
    Map<String, Object> previous = null;
    for (ReadPart part : document.parts()) {
      if (previous != null && previous.equals(part.locator())) {
        int last = texts.size() - 1;
        texts.set(last, texts.get(last) + "\n" + part.text());
      } else {
        texts.add(part.text());
      }
      previous = part.locator();
    }
    return texts;
  }

  /**
   * A PDF failed to parse; the caller decides whether to skip the document or fail the run.
   */
  static final class PdfExtractException extends RuntimeException {
    PdfExtractException(String message, Throwable cause) {
      super(message, cause);
    }
  }
}
