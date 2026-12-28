package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.api.request.ContextRequest;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.api.response.RecallResponse.TemporalContext;
import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.dispute.DisputeText;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.freshness.Dependency;
import dev.alvo.pieria.domain.freshness.Dependency.Reason;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryCitations;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.domain.profile.ProfileScope;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.retrieval.ContextDeliveries.Window;
import dev.alvo.pieria.retrieval.ContextHandles.Reference;
import dev.alvo.pieria.retrieval.ContextHandles.Scope;
import dev.alvo.pieria.retrieval.ContextRenderer.Counterpart;
import dev.alvo.pieria.retrieval.ContextRenderer.Packed;
import dev.alvo.pieria.retrieval.ContextRenderer.Stale;
import dev.alvo.pieria.retrieval.ContextRenderer.Unit;
import dev.alvo.pieria.retrieval.ContextRenderer.Warning;
import dev.alvo.pieria.storage.MemoryStore;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

@Service
public class ContextService {
  /** How many changed dependencies a claim names. It is delivered with its warning or not at all, so the rest are counted. */
  private static final int NAMED = 3;
  private final MemoryStore store;
  private final RetrievalService retrieval;
  private final ContextHandles handles;
  private final ContextRenderer renderer;
  private final ContextDeliveries deliveries;

  public ContextService(MemoryStore store, RetrievalService retrieval, Clock clock) {
    this.store = store;
    this.retrieval = retrieval;
    this.handles = new ContextHandles(clock);
    this.renderer = new ContextRenderer(handles);
    this.deliveries = new ContextDeliveries(clock);
    store.onRemoval(deliveries);
  }

  /** {@code client} is who is asking, as the transport declared it. It matters only to an {@code unseen} request. */
  public ContextResponse context(String name, ContextRequest request, String client) {
    boolean unseen = request.delivery() == ContextRequest.Delivery.UNSEEN;
    if (unseen && (blank(request.sessionId()) || blank(request.generation()))) {
      throw new IllegalArgumentException("unseen delivery requires a sessionId and a generation");
    }
    var filter = SourceFilter.of(request.includeSources(), request.excludeSources());
    var evidence = retrieval.contextEvidence(name, request.query(), request.asOf(), request.knownAsOf(), filter,
      (scope, at) -> unseen ? deliveries.held(window(request, client, filter, scope, at)) : 0);
    var snapshot = evidence.result().snapshot();
    var terms = ContextUnits.terms(request.query());
    var owners = new HashMap<String, Scope>();
    List<Unit> units = new ArrayList<>();
    var ids = evidence.result().candidates().stream().map(c -> c.memory().id()).toList();
    var disputes = store.atSourceFilter(filter, () -> store.openDisputes(ids, snapshot));
    var dependencies = store.atSourceFilter(filter, () -> store.dependenciesOf(ids, snapshot));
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
      var parts = units(scope, memory, validity, candidate.source(), disputes, dependencies);
      if (parts.size() > 1 && !terms.isEmpty()) {
        // Compute each overlap once. Stable sorting keeps ties in source order.
        var relevance = new HashMap<String, Integer>();
        for (Unit part : parts) relevance.put(part.body(), ContextUnits.relevance(part.body(), terms));
        parts.sort(Comparator.comparingInt((Unit part) -> relevance.get(part.body())).reversed());
      }
      units.addAll(parts);
    }
    Function<List<Unit>, Packed> pack = chosen -> renderer.pack(chosen, temporal(snapshot, dependencies), request.tokenBudget());
    // An unknown profile has no scope and no units, and nothing to remember.
    if (!unseen || evidence.scope() == null) {
      var response = pack.apply(units).response();
      return unseen ? response.withDelivery(null, "no_match", null) : response;
    }
    return deliveries.deliver(window(request, client, filter, evidence.scope(), snapshot), units, pack);
  }

  private static Window window(ContextRequest request, String client, SourceFilter filter, ProfileScope scope,
                               TemporalSnapshot snapshot) {
    return new Window(scope.primaryId(), client, request.worktree(), request.sessionId(), request.subagent(),
      request.generation(), filter, Set.copyOf(scope.ids()),
      request.asOf() == null ? null : snapshot.asOf(), request.knownAsOf() == null ? null : snapshot.knownAsOf());
  }

  /** Records that a delivery reached its client, or that it did not. Anything that cannot be matched is ignored. */
  public void settle(String name, String client, String deliveryId, boolean delivered) {
    store.findProfile(name).ifPresent(profile -> deliveries.settle(deliveryId, profile.id(), client, delivered));
  }

  /** Forgets what {@code client}'s session received in this profile. */
  public void resetSession(String name, String client, String sessionId) {
    store.findProfile(name).ifPresent(profile -> deliveries.reset(profile.id(), client, sessionId));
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

    var disputes = store.atSourceFilter(scope.filter(), () -> store.openDisputes(List.of(memory.id()), scope.snapshot()));
    var dependencies = store.atSourceFilter(scope.filter(), () -> store.dependenciesOf(List.of(memory.id()), scope.snapshot()));
    var parts = units(scope, memory, validity, "expanded", disputes, dependencies);
    int index = ref.index();
    if (index >= parts.size()) throw ContextHandles.hidden();
    List<Unit> adjacent = new ArrayList<>();
    if (index > 0) adjacent.add(neighbor(parts.get(index - 1), "previous"));
    if (index + 1 < parts.size()) adjacent.add(neighbor(parts.get(index + 1), "next"));
    return renderer.expand(request.handle(), parts.get(index), adjacent, temporal(scope.snapshot(), dependencies), request.tokenBudget());
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  private static Unit neighbor(Unit unit, String reason) {
    return new Unit(unit.ref(), unit.body(), unit.source(), unit.citation(), reason, unit.partial(), unit.warnings(),
      unit.stale(), unit.validity());
  }

  private static List<String> revisions(List<TemporalValidity> validity) {
    return validity.stream().map(TemporalValidity::revisionId).sorted().toList();
  }

  /** The memory's disputes as warnings. A dispute's sides share its memory's profile, so they share its scope. */
  private List<Warning> warnings(Scope scope, Memory memory, List<Dispute.Notice> disputes) {
    return disputes.stream().filter(notice -> notice.memoryIds().contains(memory.id())).map(notice -> {
      var dispute = notice.dispute();
      var sides = dispute.touches(memory.id()) ? List.of(dispute.counterpart(memory.id())) : dispute.sides();
      return new Warning(dispute.id(), dispute.version().id(), dispute.version().reason(), sides.stream().map(side -> new Counterpart(
        new Reference(scope, side.memoryId(), revisions(store.selectedValidity(side.memoryId(), scope.snapshot())), 0),
        MemoryOrigin.oneLine(side.label()).replace('[', '(').replace(']', ')'))).toList());
    }).toList();
  }

  /** What the memory rests on that a person should look at again, worst first. The claim itself may still be true. */
  private static List<Stale> stale(Memory memory, List<Dependency> dependencies) {
    var found = dependencies.stream().filter(d -> d.claim().memoryId().equals(memory.id()) && d.state().affected())
      .sorted(Comparator.comparing(Dependency::state)).map(d -> new Stale(d.id(),
        d.id() + "@" + d.versionId() + ":" + d.reason().wire(),
        "! Needs review: it depends on " + d.target().noun() + " " + DisputeText.quote(d.target().label()) + ", which "
          + d.reason().phrase() + " (checked " + d.checkedAt().atZone(ZoneOffset.UTC).toLocalDate() + "). It may still be true."))
      .toList();
    if (found.size() <= NAMED) return found;
    var rest = found.subList(NAMED, found.size());
    var result = new ArrayList<>(found.subList(0, NAMED));
    result.add(new Stale(memory.id(), rest.stream().map(Stale::key).sorted().toList().toString(),
      "! And " + rest.size() + " more of what it depends on."));
    return result;
  }

  private List<Unit> units(Scope scope, Memory memory, List<TemporalValidity> validity, String reason,
                           List<Dispute.Notice> disputes, List<Dependency> dependencies) {
    var warnings = warnings(scope, memory, disputes);
    var stale = stale(memory, dependencies);
    String payload = memory.type() == MemoryType.CLUSTER ? memory.payload() : validity.getFirst().sourcePayload();
    String label = MemoryOrigins.label(payload).orElse("own");
    var citation = MemoryCitations.parse(payload).orElse(null);
    var revisions = revisions(validity);
    var holds = validity.stream().map(v -> v.revisionId() + " " + v.validFrom() + "/" + v.validTo()).sorted().toList().toString();
    var parts = ContextUnits.split(memory.content());
    List<Unit> result = new ArrayList<>();
    for (int i = 0; i < parts.size(); i++) {
      var ref = new Reference(scope, memory.id(), revisions, i);
      result.add(new Unit(ref, parts.get(i), label, citation, reason, parts.size() > 1, warnings, stale, holds));
    }
    return result;
  }

  private TemporalContext temporal(TemporalSnapshot snapshot, List<Dependency> dependencies) {
    var limitations = new ArrayList<>(snapshot.limitations());
    if (dependencies.stream().anyMatch(d -> d.reason() == Reason.HISTORY)) {
      limitations.add("What some of these memories depend on cannot be checked for that date.");
    }
    return new TemporalContext(snapshot.asOf(), snapshot.knownAsOf(), snapshot.sequence(), List.copyOf(limitations));
  }
}
