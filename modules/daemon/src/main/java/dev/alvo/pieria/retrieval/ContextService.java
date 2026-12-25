package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.api.request.ContextRequest;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.api.response.RecallResponse.TemporalContext;
import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryCitations;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.retrieval.ContextHandles.Reference;
import dev.alvo.pieria.retrieval.ContextHandles.Scope;
import dev.alvo.pieria.retrieval.ContextRenderer.Unit;
import dev.alvo.pieria.storage.MemoryStore;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

@Service
public class ContextService {
  private final MemoryStore store;
  private final RetrievalService retrieval;
  private final ContextHandles handles;
  private final ContextRenderer renderer;

  public ContextService(MemoryStore store, RetrievalService retrieval, Clock clock) {
    this.store = store;
    this.retrieval = retrieval;
    this.handles = new ContextHandles(clock);
    this.renderer = new ContextRenderer(handles);
  }

  public ContextResponse context(String name, ContextRequest request) {
    var filter = SourceFilter.of(request.includeSources(), request.excludeSources());
    var evidence = retrieval.contextEvidence(name, request.query(), request.asOf(), request.knownAsOf(), filter);
    var snapshot = evidence.result().snapshot();
    var terms = ContextUnits.terms(request.query());
    var owners = new HashMap<String, Scope>();
    List<Unit> units = new ArrayList<>();
    for (var candidate : evidence.result().candidates()) {
      String owner = candidate.ownerProfile() == null ? name : candidate.ownerProfile();
      Scope scope = owners.computeIfAbsent(owner, key -> store.findProfile(key)
        .filter(profile -> evidence.scope().contains(profile.id()))
        .map(profile -> new Scope(evidence.scope().primaryId(), profile.id(), key, !evidence.scope().isSingle(),
          snapshot, filter)).orElse(null));
      if (scope == null) continue;
      var memory = candidate.memory();
      var validity = store.selectedValidity(memory.id(), snapshot);
      if (validity.isEmpty()) continue;
      var parts = units(scope, memory, validity, candidate.source());
      if (parts.size() > 1 && !terms.isEmpty()) {
        // Compute each overlap once. Stable sorting keeps ties in source order.
        var relevance = new HashMap<String, Integer>();
        for (Unit part : parts) relevance.put(part.body(), ContextUnits.relevance(part.body(), terms));
        parts.sort(Comparator.comparingInt((Unit part) -> relevance.get(part.body())).reversed());
      }
      units.addAll(parts);
    }
    return renderer.pack(units, temporal(snapshot), request.tokenBudget());
  }

  public ContextResponse expand(String name, ContextRequest.Expand request) {
    var root = store.findProfile(name).orElseThrow(ContextHandles::hidden);
    var ref = handles.resolve(request.handle(), root.id());
    var scope = ref.scope();
    if (!store.profileSubtree(root.id()).contains(scope.ownerId())) throw ContextHandles.hidden();
    var memory = store.findMemory(scope.ownerId(), ref.memoryId()).orElseThrow(ContextHandles::hidden);
    var validity = store.selectedValidity(memory.id(), scope.snapshot());
    if (validity.isEmpty() || !revisions(validity).equals(ref.revisions())) throw ContextHandles.hidden();

    // A historical snapshot freezes revisions, but forgetting and synthesis switches still win.
    if (memory.type() == MemoryType.CLUSTER &&
        !store.eligibleClusterMemory(scope.ownerId(), memory.id(), scope.snapshot(), false)) throw ContextHandles.hidden();
    var origin = MemoryOrigins.parse(validity.getFirst().sourcePayload()).map(MemoryOrigin::sourceId).orElse(null);
    var derivation = store.derivations(List.of(memory.id())).get(memory.id());
    if (!scope.filter().admits(origin, derivation)) throw ContextHandles.hidden();

    var parts = units(scope, memory, validity, "expanded");
    int index = ref.index();
    if (index >= parts.size()) throw ContextHandles.hidden();
    List<Unit> adjacent = new ArrayList<>();
    if (index > 0) adjacent.add(neighbor(parts.get(index - 1), "previous"));
    if (index + 1 < parts.size()) adjacent.add(neighbor(parts.get(index + 1), "next"));
    return renderer.expand(request.handle(), parts.get(index), adjacent, temporal(scope.snapshot()), request.tokenBudget());
  }

  private static Unit neighbor(Unit unit, String reason) {
    return new Unit(unit.ref(), unit.body(), unit.source(), unit.citation(), reason, unit.partial());
  }

  private static List<String> revisions(List<TemporalValidity> validity) {
    return validity.stream().map(TemporalValidity::revisionId).sorted().toList();
  }

  private static List<Unit> units(Scope scope, Memory memory, List<TemporalValidity> validity, String reason) {
    String payload = memory.type() == MemoryType.CLUSTER ? memory.payload() : validity.getFirst().sourcePayload();
    String label = MemoryOrigins.label(payload).orElse("own");
    var citation = MemoryCitations.parse(payload).orElse(null);
    var revisions = revisions(validity);
    var parts = ContextUnits.split(memory.content());
    List<Unit> result = new ArrayList<>();
    for (int i = 0; i < parts.size(); i++) {
      var ref = new Reference(scope, memory.id(), revisions, i);
      result.add(new Unit(ref, parts.get(i), label, citation, reason, parts.size() > 1));
    }
    return result;
  }

  private TemporalContext temporal(TemporalSnapshot snapshot) {
    return new TemporalContext(snapshot.asOf(), snapshot.knownAsOf(), snapshot.sequence(), snapshot.limitations());
  }
}
