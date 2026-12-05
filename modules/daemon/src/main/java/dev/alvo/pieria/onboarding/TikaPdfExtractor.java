package dev.alvo.pieria.onboarding;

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
          reader.read(new ReadInput(bytes, pdf.getFileName().toString(), null, ReadLimits.standard()));
      String title = document.title();
      String text = document.parts().stream().map(ReadPart::text).collect(Collectors.joining("\n\n"));
      return new ExtractedPdf(title == null ? "" : title.strip(), text);
    } catch (IOException | UnreadableDocumentException e) {
      throw new PdfExtractException("failed to extract " + pdf.getFileName() + ": " + e.getMessage(), e);
    }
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
