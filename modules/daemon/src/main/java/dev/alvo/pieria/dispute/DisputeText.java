package dev.alvo.pieria.dispute;

import dev.alvo.pieria.domain.dispute.Dispute;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Open disputes as text for models and context blocks. Whatever a person or a source wrote is JSON-quoted, so it reads as
 * data and cannot end its line or pose as an instruction.
 */
public final class DisputeText {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final int LINE = 200;

  private DisputeText() {
  }

  /** {@code text} on one line, cut to {@value #LINE} characters and quoted. */
  public static String quote(String text) {
    String line = text.strip().replaceAll("\\s+", " ");
    return JSON.writeValueAsString(line.length() <= LINE ? line : line.substring(0, LINE - 1) + "…");
  }

  /** One JSON object per dispute: its reason, and both sides in full with their sources and validity. */
  public static String forModel(List<Dispute> disputes) {
    return disputes.stream().map(dispute -> {
      Map<String, Object> out = new LinkedHashMap<>();
      out.put("reason", dispute.version().reason());
      out.put("sides", dispute.sides().stream().map(side -> {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("source", side.label());
        value.put("validFrom", side.validFrom() == null ? null : side.validFrom().toString());
        value.put("validTo", side.validTo() == null ? null : side.validTo().toString());
        value.put("content", side.content());
        return value;
      }).toList());
      return "- " + JSON.writeValueAsString(out);
    }).collect(Collectors.joining("\n"));
  }

  /** The warning under a recalled memory: the other side of the dispute, or both when the memory is a synthesis. */
  public static String line(Dispute dispute, String memoryId) {
    List<Dispute.Side> others = dispute.touches(memoryId) ? List.of(dispute.counterpart(memoryId)) : dispute.sides();
    return "  ! Disputed, unresolved. " + (others.size() == 1 ? "Conflicts with " : "It rests on a conflict between ")
      + others.stream().map(side -> quote(side.content()) + " [" + side.label() + "]").collect(Collectors.joining(" and "))
      + ". Reported reason: " + quote(dispute.version().reason());
  }
}
