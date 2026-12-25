package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.api.response.Citation;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.api.response.ContextResponse.Omission;
import dev.alvo.pieria.api.response.ContextResponse.Piece;
import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.api.response.RecallResponse.TemporalContext;
import dev.alvo.pieria.retrieval.ContextHandles.Reference;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static dev.alvo.pieria.retrieval.ContextUnits.count;

/** Packs already-ranked evidence. No truncation of a claim, its labels or its qualifications. */
final class ContextRenderer {
  private static final int MAX_OMISSIONS = 50;

  record Unit(Reference ref, String body, String source, Citation citation, String reason, boolean partial) {
    String render(String handle) {
      var scope = ref.scope();
      String owner = scope.showOwner() ? "profile: " + scope.owner() + " · " : "";
      String place = "";
      if (citation != null) {
        String title = citation.title() == null ? citation.documentId() : citation.title();
        place = " · " + MemoryOrigin.oneLine(title + (citation.label() == null ? "" : " · " + citation.label()))
          .replace('[', '(').replace(']', ')');
      }
      return "[" + owner + source + place + (partial ? " · partial" : "") + " · " + handle + "] " + body;
    }
  }

  private record Identity(String owner, List<String> revisions, String source, Citation citation, String text) {}
  private record Offered(Unit unit, String handle, String text, int tokens) {}
  private record LeftOut(Offered item, String reason) {}

  private final ContextHandles handles;

  ContextRenderer(ContextHandles handles) {
    this.handles = handles;
  }

  private Offered offer(Unit unit, String handle) {
    String text = unit.render(handle);
    return new Offered(unit, handle, text, count(text));
  }

  ContextResponse pack(List<Unit> units, TemporalContext temporal, int budget) {
    List<Offered> selected = new ArrayList<>();
    List<LeftOut> omitted = new ArrayList<>();
    Set<Identity> seen = new HashSet<>();
    String text = units.isEmpty() ? "" : String.join("\n", temporal.limitations());
    for (Unit unit : units) {
      Offered item = offer(unit, handles.generate());
      // In Markdown and code, whitespace can change meaning.
      String normalized = unit.body.contains("\n") ? unit.body : unit.body.strip().replaceAll("\\s+", " ");
      Identity key = new Identity(unit.ref.scope().ownerId(), unit.ref.revisions(), unit.source, unit.citation, normalized);
      if (!seen.add(key)) {
        omitted.add(new LeftOut(item, "duplicate"));
        continue;
      }
      if (item.tokens <= budget) {
        String trial = join(text, item.text);
        int remaining = units.size() - selected.size() - 1;
        if (count(withCount(trial, remaining)) <= budget) {
          text = trial;
          selected.add(item);
          continue;
        }
      }
      omitted.add(new LeftOut(item, "budget"));
    }

    // The footer width can change at a digit boundary. Always count the actual final string.
    String result = withCount(text, omitted.size());
    while (count(result) > budget && !selected.isEmpty()) {
      omitted.addFirst(new LeftOut(selected.removeLast(), "budget"));
      text = String.join("\n", temporal.limitations());
      for (Offered item : selected) text = join(text, item.text);
      result = withCount(text, omitted.size());
    }
    if (count(result) > budget) throw ContextException.budget(count(result), null);

    int listed = 0;
    for (LeftOut skipped : omitted) {
      String trial = result + " · memory_get(\"" + skipped.item.handle + "\")";
      if (count(trial) > budget) break;
      result = trial;
      listed++;
    }
    return response(result, temporal, budget, selected, omitted, listed);
  }

  ContextResponse expand(String handle, Unit unit, List<Unit> adjacent, TemporalContext temporal, int budget) {
    Offered selected = offer(unit, handle);
    String text = join(String.join("\n", temporal.limitations()), selected.text);
    List<LeftOut> omitted = new ArrayList<>();
    for (Unit other : adjacent) {
      Offered item = offer(other, handles.generate());
      omitted.add(new LeftOut(item, other.reason));
      text = join(text, other.reason + " · memory_get(\"" + item.handle + "\")");
    }
    int minimum = count(text);
    if (minimum > budget) throw ContextException.budget(minimum, unit.ref);
    return response(text, temporal, budget, List.of(selected), omitted, omitted.size());
  }

  private ContextResponse response(String text, TemporalContext temporal, int budget,
                                   List<Offered> selected, List<LeftOut> omitted, int listed) {
    List<Piece> pieces = new ArrayList<>();
    for (Offered item : selected) {
      Unit unit = item.unit;
      handles.save(item.handle, unit.ref);
      pieces.add(new Piece(item.handle, unit.ref.scope().owner(), unit.reason, unit.citation, item.tokens));
    }
    List<Omission> omissions = new ArrayList<>();
    for (int i = 0; i < Math.min(omitted.size(), Math.max(listed, MAX_OMISSIONS)); i++) {
      LeftOut skip = omitted.get(i);
      handles.save(skip.item.handle, skip.item.unit.ref);
      if (i < MAX_OMISSIONS) omissions.add(new Omission(skip.item.handle, skip.item.tokens, skip.reason));
    }
    return new ContextResponse(text, count(text), budget, ContextUnits.TOKENIZER, temporal,
      List.copyOf(pieces), List.copyOf(omissions), omitted.size() > MAX_OMISSIONS);
  }

  private static String withCount(String text, int omitted) {
    return omitted == 0 ? text : join(text, omitted + " more");
  }

  private static String join(String before, String after) {
    return before.isEmpty() ? after : before + "\n" + after;
  }
}
