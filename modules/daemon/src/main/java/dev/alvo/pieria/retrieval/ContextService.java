package dev.alvo.pieria.retrieval;

import dev.alvo.pieria.api.request.ContextRequest;
import dev.alvo.pieria.api.response.ContextResponse;
import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.api.response.RecallResponse.TemporalContext;
import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.freshness.Dependency;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryCitations;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.domain.profile.ProfileScope;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.domain.trace.TraceApplicability;
import dev.alvo.pieria.freshness.DependencyText;
import dev.alvo.pieria.retrieval.ContextDeliveries.Window;
import dev.alvo.pieria.retrieval.ContextHandles.Reference;
import dev.alvo.pieria.retrieval.ContextHandles.Scope;
import dev.alvo.pieria.retrieval.ContextRenderer.Counterpart;
import dev.alvo.pieria.retrieval.ContextRenderer.Packed;
import dev.alvo.pieria.retrieval.ContextRenderer.Stale;
import dev.alvo.pieria.retrieval.ContextRenderer.Unit;
import dev.alvo.pieria.retrieval.ContextRenderer.Warning;
import dev.alvo.pieria.storage.CodeIndexStore;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.MemoryStore.PathMatch;
import dev.alvo.pieria.usage.UsageService;
import dev.alvo.pieria.usage.UsageService.Piece;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
public class ContextService {
  /** Advice nobody asked for by name must stay short, however many remedies fit. */
  private static final int MAX_REMEDIES = 2;
  private static final int MAX_LINKED = 32;

  private final MemoryStore store;
  private final CodeIndexStore codeIndex;
  private final RetrievalService retrieval;
  private final ContextHandles handles;
  private final ContextRenderer renderer;
  private final ContextDeliveries deliveries;
  private final UsageService usage;

  public ContextService(MemoryStore store, CodeIndexStore codeIndex, RetrievalService retrieval, UsageService usage,
                        Clock clock) {
    this.store = store;
    this.codeIndex = codeIndex;
    this.retrieval = retrieval;
    this.usage = usage;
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
    List<String> paths = request.paths() == null ? List.of() : request.paths();
    boolean file = ContextRequest.FILE_MODE.equals(request.mode());
    requirePlaces(request, paths, file);
    var filter = file ? SourceFilter.OWN_ONLY : SourceFilter.of(request.includeSources(), request.excludeSources());
    var evidence = blank(request.query()) ? withoutSearch(name, request, file)
      : retrieval.contextEvidence(name, request.query(), request.asOf(), request.knownAsOf(), filter,
        (scope, at) -> unseen ? deliveries.held(window(request, client, filter, scope, at)) : 0);
    var snapshot = evidence.result().snapshot();
    var terms = ContextUnits.terms(request.query() == null ? "" : request.query());
    var owners = new HashMap<String, Scope>();
    List<Unit> units = new ArrayList<>();
    var linked = paths.isEmpty() || evidence.scope() == null ? List.<PathMatch>of() : store.atSourceFilter(filter,
      () -> store.memoriesAtPaths(evidence.scope().primaryId(), request.repositoryId(), paths, snapshot, MAX_LINKED));
    var found = linked.stream().map(PathMatch::memoryId).collect(Collectors.toSet());
    var ids = Stream.concat(linked.stream().map(PathMatch::memoryId), evidence.result().candidates().stream().map(c -> c.memory().id()))
      .distinct().toList();
    var disputes = store.atSourceFilter(filter, () -> store.openDisputes(ids, snapshot));
    var dependencies = store.atSourceFilter(filter, () -> store.dependenciesOf(ids, snapshot));
    if (evidence.scope() != null) {
      var own = new Scope(evidence.scope().primaryId(), evidence.scope().primaryId(), name, !evidence.scope().isSingle(), snapshot, filter);
      Function<Boolean, List<Unit>> at = exact -> linked.stream().filter(match -> (match.depth() == PathMatch.FILE) == exact)
        .flatMap(match -> linked(own, match, request.work() != null, disputes, dependencies).stream()).toList();
      units.addAll(at.apply(true));
      if (request.work() != null) units.addAll(remedies(own, request.work(), ids));
      units.addAll(at.apply(false));
    }
    for (var candidate : evidence.result().candidates()) {
      if (found.contains(candidate.memory().id())) continue;
      String owner = candidate.ownerProfile() == null ? name : candidate.ownerProfile();
      Scope scope = owners.computeIfAbsent(owner, key -> store.findProfile(key)
        .filter(profile -> evidence.scope().contains(profile.id()))
        .map(profile -> new Scope(evidence.scope().primaryId(), profile.id(), key, !evidence.scope().isSingle(),
          snapshot, filter)).orElse(null));
      if (scope == null) continue;
      var memory = candidate.memory();
      var validity = store.selectedValidity(memory.id(), snapshot);
      if (validity.isEmpty()) continue;
      // With the work known, a remedy is either offered above or doesn't fit it, whichever channel found it.
      if (request.work() != null && TraceApplicability.parse(validity.getFirst().sourcePayload()).isPresent()) continue;
      var parts = units(scope, memory, validity, candidate.source(), disputes, dependencies);
      if (parts.size() > 1 && !terms.isEmpty()) {
        // Compute each overlap once. Stable sorting keeps ties in source order.
        var relevance = new HashMap<String, Integer>();
        for (Unit part : parts) relevance.put(part.body(), ContextUnits.relevance(part.body(), terms));
        parts.sort(Comparator.comparingInt((Unit part) -> relevance.get(part.body())).reversed());
      }
      units.addAll(parts);
    }
    Packed[] last = new Packed[1];
    Function<List<Unit>, Packed> pack = chosen -> last[0] = renderer.pack(chosen, temporal(snapshot, dependencies), request.tokenBudget());
    // An unknown profile has no scope and no units, and nothing to remember.
    if (!unseen || evidence.scope() == null) {
      var response = pack.apply(units).response();
      if (unseen) return response.withDelivery(null, "no_match", null);
      return request.usage() == null || evidence.scope() == null ? response : measured(request, client, evidence.scope(), units, last[0], response);
    }
    var response = deliveries.deliver(window(request, client, filter, evidence.scope(), snapshot), units, pack);
    return response.deliveryId() == null ? response : measured(request, client, evidence.scope(), units, last[0], response);
  }

  private static void requirePlaces(ContextRequest request, List<String> paths, boolean file) {
    if (blank(request.query()) && paths.isEmpty()) throw new IllegalArgumentException("a query or at least one path is required");
    if (request.repositoryId() != null && paths.isEmpty()) throw new IllegalArgumentException("repositoryId says where paths are, and none is given");
    if (file && (paths.isEmpty() || request.repositoryId() == null || !blank(request.query()) || request.includeSources() != null
      || request.excludeSources() != null)) {
      throw new IllegalArgumentException("file mode takes paths and a repositoryId, and no query or source filter");
    }
  }

  /** A read at one snapshot in which only links can find anything, so nothing is embedded. File mode stays in the named profile. */
  private RetrievalService.ScopedResult withoutSearch(String name, ContextRequest request, boolean file) {
    var snapshot = store.temporalSnapshot(request.asOf(), request.knownAsOf());
    var scope = store.findProfile(name).map(profile -> file ? ProfileScope.single(profile.id())
      : new ProfileScope(profile.id(), store.profileSubtree(profile.id()))).orElse(null);
    return new RetrievalService.ScopedResult(new RecallResult(null, List.of(), List.of(), List.of(), null, snapshot), scope);
  }

  /** What a person tied to the caller's paths, whole and in its own order. With the work known, a remedy must fit that instead. */
  private List<Unit> linked(Scope scope, PathMatch match, boolean work, List<Dispute.Notice> disputes, List<Dependency> dependencies) {
    var validity = store.selectedValidity(match.memoryId(), scope.snapshot());
    if (validity.isEmpty() || work && TraceApplicability.parse(validity.getFirst().sourcePayload()).isPresent()) return List.of();
    return store.findMemory(scope.ownerId(), match.memoryId()).map(memory -> units(scope, memory, validity,
      match.depth() == PathMatch.FILE ? "linked_file" : "linked_folder", disputes, dependencies)).orElse(List.of());
  }

  /**
   * The answer with a receipt, if its use is counted. A window that confirms its deliveries is counted even when it never
   * asked for one; its session then stands for its run.
   */
  private ContextResponse measured(ContextRequest request, String client, ProfileScope scope, List<Unit> all, Packed packed,
                                   ContextResponse response) {
    if (packed.units().isEmpty()) return response;
    Map<String, Long> parts = all.stream().collect(Collectors.groupingBy(unit -> unit.ref().memoryId(),
      Collectors.mapping(unit -> unit.ref().index(), Collectors.collectingAndThen(Collectors.toSet(), found -> (long) found.size()))));
    List<Piece> pieces = new ArrayList<>();
    for (int i = 0; i < packed.units().size(); i++) {
      var ref = packed.units().get(i).ref();
      pieces.add(new Piece(response.pieces().get(i).handle(), ref.scope().ownerId(), ref.memoryId(), ref.revisions(), ref.index(),
        parts.get(ref.memoryId()).intValue()));
    }
    var asked = request.usage();
    String run = asked != null && asked.run() != null ? asked.run() : blank(request.sessionId()) ? null : "session:" + request.sessionId();
    String receipt = usage.track(scope.primaryId(), client, run, asked == null ? List.of() : asked.reports(), response.deliveryId(), pieces,
      response.omissions().stream().map(ContextResponse.Omission::handle).toList());
    return receipt == null || asked == null ? response : response.withReceipt(receipt);
  }

  /** The remedies for exactly this work, best first. One that is disputed, needs a review or lost its support is left out. */
  private List<Unit> remedies(Scope scope, ContextRequest.Work asked, List<String> ranked) {
    var snapshot = scope.snapshot();
    UnaryOperator<String> canonical = module -> codeIndex.canonicalModule(scope.ownerId(), module);
    var work = new TraceApplicability.Work(asked.commandSignature(), asked.module() == null ? null : canonical.apply(asked.module()),
      asked.stack() == null ? List.of() : asked.stack(), asked.failure(), asked.role());
    record Match(Memory memory, List<TemporalValidity> validity, List<String> conditions, TraceApplicability applicability) {}
    List<Match> matches = new ArrayList<>();
    for (Memory memory : store.atSourceFilter(scope.filter(), () -> store.remedies(scope.ownerId(), asked.commandSignature(), snapshot))) {
      var validity = store.selectedValidity(memory.id(), snapshot);
      if (validity.isEmpty()) continue;
      TraceApplicability.parse(validity.getFirst().sourcePayload()).ifPresent(applicability -> {
        var conditions = applicability.matched(work, canonical);
        if (!conditions.isEmpty() && store.supportsRemedy(scope.ownerId(), asked.commandSignature(), applicability.evidence().get(0),
          applicability.evidence().get(1), snapshot)) {
          matches.add(new Match(memory, validity, conditions, applicability));
        }
      });
    }
    if (matches.isEmpty()) return List.of();
    var ids = matches.stream().map(match -> match.memory.id()).toList();
    var disputes = store.atSourceFilter(scope.filter(), () -> store.openDisputes(ids, snapshot));
    var dependencies = store.atSourceFilter(scope.filter(), () -> store.dependenciesOf(ids, snapshot));
    return matches.stream()
      .filter(match -> warnings(scope, match.memory, disputes).isEmpty() && stale(match.memory, dependencies).isEmpty())
      .sorted(Comparator.comparingInt((Match match) -> -match.conditions.size())
        .thenComparingInt(match -> ranked.contains(match.memory.id()) ? ranked.indexOf(match.memory.id()) : Integer.MAX_VALUE)
        .thenComparing(match -> match.memory.id()))
      .limit(MAX_REMEDIES)
      .flatMap(match -> units(scope, match.memory, match.validity, "remedy", List.of(), List.of()).stream()
        .map(unit -> unit.advised("Applies here: " + String.join("; ", match.conditions) + ". It failed ("
          + match.applicability.evidence().get(0) + "), then succeeded (" + match.applicability.evidence().get(1) + ").")))
      .toList();
  }

  private static Window window(ContextRequest request, String client, SourceFilter filter, ProfileScope scope,
                               TemporalSnapshot snapshot) {
    return new Window(scope.primaryId(), client, request.worktree(), request.sessionId(), request.subagent(),
      request.generation(), filter, Set.copyOf(scope.ids()),
      request.asOf() == null ? null : snapshot.asOf(), request.knownAsOf() == null ? null : snapshot.knownAsOf());
  }

  /** Records that a delivery reached its client, or that it did not. Anything that cannot be matched is ignored. */
  public void settle(String name, String client, String deliveryId, boolean delivered) {
    store.findProfile(name).ifPresent(profile -> {
      deliveries.settle(deliveryId, profile.id(), client, delivered);
      usage.settle(deliveryId, profile.id(), client, delivered);
    });
  }

  /** Forgets what {@code client}'s session received in this profile. */
  public void resetSession(String name, String client, String sessionId) {
    store.findProfile(name).ifPresent(profile -> deliveries.reset(profile.id(), client, sessionId));
  }

  public ContextResponse expand(String name, ContextRequest.Expand request, String client) {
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
    var response = renderer.expand(request.handle(), parts.get(index), adjacent, temporal(scope.snapshot(), dependencies), request.tokenBudget());
    usage.opened(root.id(), client, new Piece(request.handle(), scope.ownerId(), memory.id(), ref.revisions(), index, parts.size()),
      response.omissions().stream().map(ContextResponse.Omission::handle).toList());
    return response;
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

  /** A claim is delivered with its warning or not at all, so only the worst are named and the rest are counted. */
  private static List<Stale> stale(Memory memory, List<Dependency> dependencies) {
    var found = DependencyText.affected(memory.id(), dependencies).stream()
      .map(d -> new Stale(d.id(), d.id() + "@" + d.versionId() + ":" + d.reason().wire(), DependencyText.line(d))).toList();
    if (found.size() <= DependencyText.NAMED) return found;
    var rest = found.subList(DependencyText.NAMED, found.size());
    var result = new ArrayList<>(found.subList(0, DependencyText.NAMED));
    result.add(new Stale(memory.id(), rest.stream().map(Stale::key).sorted().toList().toString(), DependencyText.more(rest.size())));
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
    return new TemporalContext(snapshot.asOf(), snapshot.knownAsOf(), snapshot.sequence(),
      DependencyText.limitations(snapshot, dependencies));
  }
}
