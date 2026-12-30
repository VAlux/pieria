package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.api.response.Citation;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.api.response.ContextResponse.Omission;
import dev.alvo.pieria.api.response.ContextResponse.Piece;
import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.api.response.RecallResponse.TemporalContext;
import dev.alvo.pieria.dispute.DisputeText;
import dev.alvo.pieria.retrieval.ContextHandles.Reference;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static dev.alvo.pieria.retrieval.ContextUnits.count;

/** Packs already-ranked evidence. No truncation of a claim, its labels or its qualifications. */
final class ContextRenderer {
  private static final int MAX_OMISSIONS = 50;

  /** The other side of an open dispute, or one of both sides when the claim is a synthesis resting on it. */
  record Counterpart(Reference ref, String label) {}

  /** An open dispute a claim must carry: the claim is delivered with it or not at all. */
  record Warning(String disputeId, String versionId, String reason, List<Counterpart> counterparts) {}

  /**
   * Something the claim rests on that changed since a person last accepted it. {@code key} names the link and what is
   * wrong with it, so the same trouble is told once. {@code text} is its line, with the target's name quoted as data.
   */
  record Stale(String dependencyId, String key, String text) {}

  /**
   * {@code validity} says when the selected revisions hold. It is not printed, but a change of it makes the unit new.
   * {@code advice} says why a remedy applies to the caller's work and what supports it; null for all other evidence.
   */
  record Unit(Reference ref, String body, String source, Citation citation, String reason, boolean partial,
              List<Warning> warnings, List<Stale> stale, String validity, String advice) {
    Unit(Reference ref, String body, String source, Citation citation, String reason, boolean partial,
         List<Warning> warnings, List<Stale> stale, String validity) {
      this(ref, body, source, citation, reason, partial, warnings, stale, validity, null);
    }

    Unit(Reference ref, String body, String source, Citation citation, String reason, boolean partial) {
      this(ref, body, source, citation, reason, partial, List.of(), List.of(), "");
    }

    Unit advised(String text) {
      return new Unit(ref, body, source, citation, reason, partial, warnings, stale, validity, text);
    }

    /** The body with spacing that cannot matter removed. In Markdown and code, whitespace can change meaning. */
    String normalized() {
      return body.contains("\n") ? body : body.strip().replaceAll("\\s+", " ");
    }

    String render(String handle) {
      var scope = ref.scope();
      String owner = scope.showOwner() ? "profile: " + scope.owner() + " · " : "";
      String place = "";
      if (citation != null) {
        String title = citation.title() == null ? citation.documentId() : citation.title();
        place = " · " + MemoryOrigin.oneLine(title + (citation.label() == null ? "" : " · " + citation.label()))
          .replace('[', '(').replace(']', ')');
      }
      return "[" + owner + source + place + (advice == null ? "" : " · remedy") + (partial ? " · partial" : "")
        + (warnings.isEmpty() ? "" : " · disputed") + (stale.isEmpty() ? "" : " · needs review") + " · " + handle + "] " + body;
    }
  }

  private record Identity(String owner, List<String> revisions, String source, Citation citation, String text) {}
  /** {@code text} is the claim with every warning it needs; {@code tokens} is what that bundle costs. */
  private record Offered(Unit unit, String handle, String text, int tokens) {}
  /** The text so far and the disputes and changed dependencies already explained in it. */
  private record Draft(String text, Set<String> warned) {}
  private record Place(String owner, String memoryId, int index) {}

  /** One handle per part, so a warning written before its counterpart is packed still names the packed piece. */
  private final class Issued {
    private final Map<Place, String> byPlace = new HashMap<>();

    String handle(Reference ref) {
      return byPlace.computeIfAbsent(new Place(ref.scope().ownerId(), ref.memoryId(), ref.index()), _ -> handles.generate());
    }
  }
  private record LeftOut(Offered item, String reason) {}
  /** A response and the units whose claims are in its text. */
  record Packed(ContextResponse response, List<Unit> units) {}

  private final ContextHandles handles;

  ContextRenderer(ContextHandles handles) {
    this.handles = handles;
  }

  private Offered offer(Unit unit, String handle, Issued issued) {
    String text = deliver(unit, handle, issued, Set.of());
    return new Offered(unit, handle, text, count(text));
  }

  /** The claim, and under it each warning not yet in the text. A repeated one keeps only its label on the claim. */
  private static String deliver(Unit unit, String handle, Issued issued, Set<String> warned) {
    StringBuilder text = new StringBuilder(unit.render(handle));
    if (unit.advice != null) text.append("\n+ ").append(unit.advice);
    for (Warning warning : unit.warnings) {
      if (warned.contains(warning.disputeId)) continue;
      text.append("\n! Unresolved conflict").append(warning.counterparts.size() == 1 ? " with " : " between ")
        .append(warning.counterparts.stream()
          .map(side -> "memory_get(\"" + issued.handle(side.ref) + "\") [" + side.label + "]").collect(Collectors.joining(" and ")))
        .append(". Reported reason: ").append(DisputeText.quote(warning.reason));
    }
    for (Stale stale : unit.stale) {
      if (!warned.contains(stale.dependencyId)) text.append('\n').append(stale.text);
    }
    return text.toString();
  }

  private static Draft add(Draft draft, Offered item, Issued issued) {
    String text = join(draft.text, deliver(item.unit, item.handle, issued, draft.warned));
    if (item.unit.warnings.isEmpty() && item.unit.stale.isEmpty()) return new Draft(text, draft.warned);
    Set<String> warned = new HashSet<>(draft.warned);
    item.unit.warnings.forEach(warning -> warned.add(warning.disputeId));
    item.unit.stale.forEach(stale -> warned.add(stale.dependencyId));
    return new Draft(text, warned);
  }

  Packed pack(List<Unit> units, TemporalContext temporal, int budget) {
    List<Offered> selected = new ArrayList<>();
    List<LeftOut> omitted = new ArrayList<>();
    Set<Identity> seen = new HashSet<>();
    Issued issued = new Issued();
    Draft start = new Draft(units.isEmpty() ? "" : String.join("\n", temporal.limitations()), Set.of());
    Draft draft = start;
    for (Unit unit : units) {
      Offered item = offer(unit, issued.handle(unit.ref), issued);
      Identity key = new Identity(unit.ref.scope().ownerId(), unit.ref.revisions(), unit.source, unit.citation, unit.normalized());
      if (!seen.add(key)) {
        omitted.add(new LeftOut(item, "duplicate"));
        continue;
      }
      Draft trial = add(draft, item, issued);
      int remaining = units.size() - selected.size() - 1;
      if (count(withCount(trial.text, remaining)) <= budget) {
        draft = trial;
        selected.add(item);
        continue;
      }
      omitted.add(new LeftOut(item, "budget"));
    }

    // The footer width can change at a digit boundary. Always count the actual final string.
    String result = withCount(draft.text, omitted.size());
    while (count(result) > budget && !selected.isEmpty()) {
      omitted.addFirst(new LeftOut(selected.removeLast(), "budget"));
      draft = start;
      for (Offered item : selected) draft = add(draft, item, issued);
      result = withCount(draft.text, omitted.size());
    }
    if (count(result) > budget) throw ContextException.budget(count(result), null);

    int listed = 0;
    for (LeftOut skipped : omitted) {
      String trial = result + " · memory_get(\"" + skipped.item.handle + "\")";
      if (count(trial) > budget) break;
      result = trial;
      listed++;
    }
    return new Packed(response(result, temporal, budget, selected, omitted, listed, issued),
      selected.stream().map(Offered::unit).toList());
  }

  ContextResponse expand(String handle, Unit unit, List<Unit> adjacent, TemporalContext temporal, int budget) {
    Issued issued = new Issued();
    Offered selected = offer(unit, handle, issued);
    String text = join(String.join("\n", temporal.limitations()), selected.text);
    List<LeftOut> omitted = new ArrayList<>();
    for (Unit other : adjacent) {
      Offered item = offer(other, issued.handle(other.ref), issued);
      omitted.add(new LeftOut(item, other.reason));
      text = join(text, other.reason + " · memory_get(\"" + item.handle + "\")");
    }
    int minimum = count(text);
    if (minimum > budget) throw ContextException.budget(minimum, unit.ref);
    return response(text, temporal, budget, List.of(selected), omitted, omitted.size(), issued);
  }

  private ContextResponse response(String text, TemporalContext temporal, int budget,
                                   List<Offered> selected, List<LeftOut> omitted, int listed, Issued issued) {
    List<Piece> pieces = new ArrayList<>();
    for (Offered item : selected) {
      Unit unit = item.unit;
      handles.save(item.handle, unit.ref);
      for (Warning warning : unit.warnings)
        for (Counterpart side : warning.counterparts) handles.save(issued.handle(side.ref), side.ref);
      pieces.add(new Piece(item.handle, unit.ref.scope().owner(), unit.reason, unit.citation, item.tokens));
    }
    List<Omission> omissions = new ArrayList<>();
    for (int i = 0; i < Math.min(omitted.size(), Math.max(listed, MAX_OMISSIONS)); i++) {
      LeftOut skip = omitted.get(i);
      handles.save(skip.item.handle, skip.item.unit.ref);
      if (i < MAX_OMISSIONS) omissions.add(new Omission(skip.item.handle, skip.item.tokens, skip.reason));
    }
    return new ContextResponse(text, count(text), budget, ContextUnits.TOKENIZER, temporal,
      List.copyOf(pieces), List.copyOf(omissions), omitted.size() > MAX_OMISSIONS, null, null, null, null);
  }

  private static String withCount(String text, int omitted) {
    return omitted == 0 ? text : join(text, omitted + " more");
  }

  private static String join(String before, String after) {
    return before.isEmpty() ? after : before + "\n" + after;
  }
}
