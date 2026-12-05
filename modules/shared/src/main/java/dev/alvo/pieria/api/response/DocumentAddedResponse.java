package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The outcome of one dropped item. The background worker claims the document later, so there is no
 * task id here; {@link DocumentResponse#taskId()} carries it once there is one.
 *
 * @param documentId the document's id
 * @param status     {@code added}, or {@code duplicate} when the same content was already in the space
 * @param fileName   the dropped file's name; null for a link or pasted text
 * @param addedAt    when the document was first added (ISO instant); the earlier drop's for a duplicate
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DocumentAddedResponse(String documentId, String status, String fileName, String addedAt) {
}
