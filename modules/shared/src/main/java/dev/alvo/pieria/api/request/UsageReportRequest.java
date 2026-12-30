package dev.alvo.pieria.api.request;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * What a client did with pieces it received. Repeating a report changes nothing.
 *
 * @param receipt the {@code deliveryId} of an acknowledged answer that was {@code measured}
 */
public record UsageReportRequest(@NotBlank @Size(max = 64) String receipt,
                                 @NotNull @Size(min = 1, max = MAX_EVENTS) List<@Valid @NotNull Event> events) {
  public static final int MAX_EVENTS = 50;

  /** @param signal {@code mentioned} for a citation, {@code applied} when the piece informed an action */
  public record Event(@NotBlank @Size(max = 64) String handle, @NotNull @Pattern(regexp = "mentioned|applied") String signal) {
  }
}
