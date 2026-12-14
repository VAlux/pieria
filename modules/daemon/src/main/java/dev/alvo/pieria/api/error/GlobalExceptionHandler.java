package dev.alvo.pieria.api.error;

import dev.alvo.pieria.api.response.ErrorResponse;
import dev.alvo.pieria.domain.error.ConflictException;
import dev.alvo.pieria.documents.read.UnsupportedFormatException;
import dev.alvo.pieria.domain.error.NoFallbackException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.error.PayloadTooLargeException;
import dev.alvo.pieria.domain.error.ReassessRunningException;
import dev.alvo.pieria.domain.error.TooManyFilesException;
import dev.alvo.pieria.model.ModelFailures;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.storage.TemporalConflictException;
import jakarta.validation.ConstraintViolationException;
import org.apache.tomcat.util.http.fileupload.impl.FileCountLimitExceededException;
import org.apache.tomcat.util.http.fileupload.impl.FileSizeLimitExceededException;
import org.apache.tomcat.util.http.fileupload.impl.SizeLimitExceededException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.unit.DataSize;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

import java.util.Map;

/**
 * Maps domain/validation/model failures to sanitized JSON error bodies. Messages must never leak
 * filesystem paths or provider secrets.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

  private static final Logger LOGGER = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  /** The per-file limit the 413 message names; the default matches {@code pieria.documents.max-file-bytes}. */
  @Value("${pieria.documents.max-file-bytes:26214400}")
  private long maxFileBytes = 26214400L;

  /** The per-request limit the 413 message names; the default matches {@code spring.servlet.multipart.max-request-size}. */
  @Value("${spring.servlet.multipart.max-request-size:104857600B}")
  private DataSize maxRequestSize = DataSize.ofBytes(104857600L);

  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<ErrorResponse> handleInvalidBody(MethodArgumentNotValidException ex) {
    String detail = ex.getBindingResult().getFieldErrors().stream()
      .findFirst()
      .map(fe -> fe.getField() + " " + fe.getDefaultMessage())
      .orElse("request validation failed");

    return badRequest(detail);
  }

  @ExceptionHandler(ConstraintViolationException.class)
  public ResponseEntity<ErrorResponse> handleConstraint(ConstraintViolationException ex) {
    return badRequest("request validation failed");
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<ErrorResponse> handleIllegalArgument(IllegalArgumentException ex) {
    return badRequest(ex.getMessage());
  }

  @ExceptionHandler(NotFoundException.class)
  public ResponseEntity<ErrorResponse> handleNotFound(NotFoundException ex) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND)
      .body(new ErrorResponse("not_found", ex.getMessage()));
  }

  @ExceptionHandler(TemporalConflictException.class)
  public ResponseEntity<ErrorResponse> handleTemporalConflict(TemporalConflictException ex) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(new ErrorResponse("conflict", ex.getMessage()));
  }

  @ExceptionHandler(ConflictException.class)
  public ResponseEntity<ErrorResponse> handleConflict(ConflictException ex) {
    return ResponseEntity.status(HttpStatus.CONFLICT)
      .body(new ErrorResponse("conflict", ex.getMessage()));
  }

  @ExceptionHandler(NoFallbackException.class)
  public ResponseEntity<Map<String, String>> handleNoFallback(NoFallbackException ex) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "no_fallback", "message", ex.getMessage()));
  }

  @ExceptionHandler(ReassessRunningException.class)
  public ResponseEntity<Map<String, String>> handleReassessRunning(ReassessRunningException ex) {
    return ResponseEntity.status(HttpStatus.CONFLICT)
      .body(Map.of("code", "reassess_running", "message", ex.getMessage()));
  }

  @ExceptionHandler(ModelUnavailableException.class)
  public ResponseEntity<ErrorResponse> handleModelUnavailable(ModelUnavailableException ex) {
    String reason = ModelFailures.forUser(ex);
    LOGGER.warn("model_unavailable: {}", reason, ex);
    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
      .body(new ErrorResponse("model_unavailable", reason));
  }

  @ExceptionHandler(PayloadTooLargeException.class)
  public ResponseEntity<ErrorResponse> handleTooLarge(PayloadTooLargeException ex) {
    return tooLarge(ex.getMessage());
  }

  /**
   * Spring's own multipart limits, which refuse an upload before the service sees it. Tomcat reports
   * a file that is too big, a request that is too big and too many parts all as this exception, with
   * no size (-1), so its cause tells them apart and the message comes from the configured limits.
   */
  @ExceptionHandler(MaxUploadSizeExceededException.class)
  public ResponseEntity<ErrorResponse> handleUploadLimit(MaxUploadSizeExceededException ex) {
    for (Throwable cause = ex; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
      switch (cause) {
        case FileCountLimitExceededException ignored -> {
          return tooManyFiles();
        }
        case SizeLimitExceededException ignored -> {
          return tooLarge("The upload is larger than " + size(maxRequestSize.toBytes())
            + " in total \u2014 add fewer files at a time");
        }
        case FileSizeLimitExceededException file when file.getFileName() != null && !file.getFileName().isBlank() -> {
          return tooLarge(file.getFileName() + " is larger than the " + size(maxFileBytes) + " limit");
        }
        default -> {
        }
      }
    }
    return tooLarge("The upload is larger than " + size(maxFileBytes));
  }

  private static String size(long bytes) {
    long megabytes = bytes / (1024 * 1024);
    return megabytes > 0 ? megabytes + " MB" : bytes + " bytes";
  }

  @ExceptionHandler(TooManyFilesException.class)
  public ResponseEntity<ErrorResponse> handleTooManyFiles(TooManyFilesException ex) {
    return tooManyFiles();
  }

  @ExceptionHandler(UnsupportedFormatException.class)
  public ResponseEntity<ErrorResponse> handleUnsupportedFormat(UnsupportedFormatException ex) {
    return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
      .body(new ErrorResponse("unsupported_format", ex.getMessage()));
  }

  private ResponseEntity<ErrorResponse> tooManyFiles() {
    return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body(new ErrorResponse("too_many_files",
      "Too many files in one drop \u2014 add at most " + TooManyFilesException.MAX_FILES + " at a time"));
  }

  private ResponseEntity<ErrorResponse> tooLarge(String message) {
    return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body(new ErrorResponse("too_large", message));
  }

  private ResponseEntity<ErrorResponse> badRequest(String message) {
    return ResponseEntity.badRequest().body(new ErrorResponse("bad_request", message));
  }
}
