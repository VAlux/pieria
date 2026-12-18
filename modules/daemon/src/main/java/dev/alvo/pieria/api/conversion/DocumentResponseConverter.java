package dev.alvo.pieria.api.conversion;

import dev.alvo.pieria.api.response.DocumentResponse;
import dev.alvo.pieria.documents.Document;
import dev.alvo.pieria.documents.read.DocumentFormat;
import dev.alvo.pieria.documents.read.DocumentReaders;
import org.springframework.core.convert.converter.Converter;

import java.util.Locale;

/**
 * Maps a stored {@link Document} to its wire shape, adding the format's display name. Registered by
 * {@link DocumentConversionConfig} rather than scanned, so web slice tests that scan converters
 * don't need the document readers.
 */
public final class DocumentResponseConverter implements Converter<Document, DocumentResponse> {
  private final DocumentReaders readers;

  public DocumentResponseConverter(DocumentReaders readers) {
    this.readers = readers;
  }

  @Override
  public DocumentResponse convert(Document document) {
    return new DocumentResponse(document.id(), wire(document.source()), document.format(),
      formatName(document.format()), document.title(), document.fileName(), document.url(), wire(document.trust()),
      wire(document.status()), document.error(), document.partCount(), document.memoryCount(), document.byteSize(),
      document.addedAt().toString(), document.finishedAt() == null ? null : document.finishedAt().toString(),
      document.taskId(), document.synthesis());
  }

  private String formatName(String formatId) {
    if (formatId == null) {
      return null;
    }
    return readers.formats().stream().filter(format -> format.id().equals(formatId)).map(DocumentFormat::displayName)
      .findFirst().orElse(formatId);
  }

  private static String wire(Enum<?> value) {
    return value.name().toLowerCase(Locale.ROOT);
  }
}
