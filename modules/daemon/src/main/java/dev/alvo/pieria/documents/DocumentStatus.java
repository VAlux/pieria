package dev.alvo.pieria.documents;

/** Stored lower-case in the documents table. */
public enum DocumentStatus {
  QUEUED, READING, INGESTING, READY, FAILED
}
