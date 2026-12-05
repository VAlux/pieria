package dev.alvo.pieria.api.conversion;

import dev.alvo.pieria.documents.read.DocumentReaders;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Registers the document response converter, which needs the daemon's reader registry. */
@Configuration
class DocumentConversionConfig {

  @Bean
  DocumentResponseConverter documentResponseConverter(DocumentReaders readers) {
    return new DocumentResponseConverter(readers);
  }
}
