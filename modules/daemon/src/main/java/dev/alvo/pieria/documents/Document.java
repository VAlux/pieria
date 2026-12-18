package dev.alvo.pieria.documents;

import java.time.Instant;

/** A dropped file, a fetched link or pasted text, and where it stands on its way to memories. */
public record Document(
  String id,
  String profileId,
  DocumentSource source,
  String format,
  String title,
  String fileName,
  String url,
  String mediaType,
  Long byteSize,
  String sha256,
  DocumentTrust trust,
  String sessionId,
  Instant documentDate,
  DocumentStatus status,
  String error,
  int partCount,
  int memoryCount,
  String taskId,
  Instant addedAt,
  Instant finishedAt,
  boolean synthesis) {

  public Document withStatus(DocumentStatus newStatus, String newError) {
    return new Document(id, profileId, source, format, title, fileName, url, mediaType, byteSize, sha256, trust,
      sessionId, documentDate, newStatus, newError, partCount, memoryCount, taskId, addedAt, finishedAt, synthesis);
  }

  public Document withTask(String newTaskId) {
    return new Document(id, profileId, source, format, title, fileName, url, mediaType, byteSize, sha256, trust,
      sessionId, documentDate, status, error, partCount, memoryCount, newTaskId, addedAt, finishedAt, synthesis);
  }

  public Document withOriginal(String newFormat, String newMediaType, long newByteSize, String newSha256) {
    return new Document(id, profileId, source, newFormat, title, fileName, url, newMediaType, newByteSize, newSha256,
      trust, sessionId, documentDate, status, error, partCount, memoryCount, taskId, addedAt, finishedAt, synthesis);
  }

  public Document withRead(String newTitle, Instant newDocumentDate, int newPartCount) {
    return new Document(id, profileId, source, format, newTitle, fileName, url, mediaType, byteSize, sha256, trust,
      sessionId, newDocumentDate, status, error, newPartCount, memoryCount, taskId, addedAt, finishedAt, synthesis);
  }

  public Document withResult(int newMemoryCount, Instant newFinishedAt) {
    return new Document(id, profileId, source, format, title, fileName, url, mediaType, byteSize, sha256, trust,
      sessionId, documentDate, status, error, partCount, newMemoryCount, taskId, addedAt, newFinishedAt, synthesis);
  }

  public Document withSynthesis(boolean newSynthesis) {
    return new Document(id, profileId, source, format, title, fileName, url, mediaType, byteSize, sha256, trust,
      sessionId, documentDate, status, error, partCount, memoryCount, taskId, addedAt, finishedAt, newSynthesis);
  }
}
