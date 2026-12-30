package dev.alvo.pieria.api.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

import java.time.Instant;

/**
 * One inbound tool call: what ran, what it produced, and how it ended.
 *
 * <p>Both timestamps are optional because not every harness reports them. The daemon resolves the
 * event time as {@code endedAt} → {@code startedAt} → its own receipt clock, and counts the
 * receipt-clock case, so a trace with no timestamps is never silently indistinguishable from one
 * that genuinely ran at ingest time.
 *
 * <p>{@code output} and {@code error} are expected to arrive already redacted and capped by the
 * capturing hook; the daemon redacts again on receipt so a direct API caller is covered too.
 *
 * <p>{@code role} is what the caller says the work is, such as {@code fix}. A remedy learned from the call is then only
 * offered for that role.
 */
public record TraceEventDto(
  @NotBlank String tool,
  String args,
  String output,
  TraceStatus status,
  Integer exitCode,
  String error,
  Instant startedAt,
  Instant endedAt,
  @Pattern(regexp = ContextRequest.ROLE_REGEX) String role) {

  /** A call whose caller declares no role. */
  public TraceEventDto(String tool, String args, String output, TraceStatus status, Integer exitCode, String error,
                       Instant startedAt, Instant endedAt) {
    this(tool, args, output, status, exitCode, error, startedAt, endedAt, null);
  }

  public TraceEventDto {
    status = status == null ? TraceStatus.UNKNOWN : status;
  }
}
