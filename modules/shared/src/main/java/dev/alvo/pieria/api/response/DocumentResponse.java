package dev.alvo.pieria.api.response;

/**
 * A dropped file, fetched link or pasted text and where it stands. Times are ISO-8601 instants.
 *
 * @param source     {@code file}, {@code link} or {@code text}
 * @param format     the format id, e.g. {@code pdf}; null until a link has been fetched
 * @param formatName the format's display name; null when {@code format} is
 * @param trust      {@code own} or {@code outside}
 * @param status     {@code queued}, {@code reading}, {@code ingesting}, {@code ready} or {@code failed}
 * @param error      why it failed; null otherwise
 * @param synthesis  whether its memories may feed clusters and the wiki; meaningful for outside documents only
 * @param taskId     the ingest task, once the worker has claimed the document
 */
public record DocumentResponse(
  String id,
  String source,
  String format,
  String formatName,
  String title,
  String fileName,
  String url,
  String trust,
  String status,
  String error,
  int partCount,
  int memoryCount,
  Long byteSize,
  String addedAt,
  String finishedAt,
  String taskId,
  boolean synthesis) {
}
