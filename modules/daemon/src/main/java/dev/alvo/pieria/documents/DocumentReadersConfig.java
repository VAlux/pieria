package dev.alvo.pieria.documents;

import dev.alvo.pieria.documents.read.DocumentReaders;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Exposes the readers module's standard reader set to the daemon. */
@Configuration
class DocumentReadersConfig {

  @Bean
  DocumentReaders documentReaders() {
    return DocumentReaders.standard();
  }
}
