package dev.alvo.pieria.wiki;

import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.api.response.MemoryOrigin;
import dev.alvo.pieria.api.response.TemporalValidity;
import dev.alvo.pieria.cluster.ClusterRepository;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.memory.Memory;
import dev.alvo.pieria.domain.memory.MemoryOrigins;
import dev.alvo.pieria.domain.memory.MemoryTimes;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.retrieval.RetrievalService;
import dev.alvo.pieria.retrieval.TemporalExtractor;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import dev.alvo.pieria.retrieval.model.TemporalFact;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.tools.Tokens;
import dev.alvo.pieria.wiki.WikiData.ArticleInput;
import dev.alvo.pieria.wiki.WikiData.ClusterClaim;
import dev.alvo.pieria.wiki.WikiData.Conflict;
import dev.alvo.pieria.wiki.WikiData.EvidenceItem;
import dev.alvo.pieria.wiki.WikiData.LinkTarget;
import dev.alvo.pieria.wiki.WikiData.PastValue;
import dev.alvo.pieria.wiki.WikiData.Subject;
import dev.alvo.pieria.wiki.WikiData.VisibleMemory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

/**
 * Gathers the evidence one article is written from, at one temporal snapshot: the subject's own memories
 * (newest stated first), then an {@code EVIDENCE}-tier recall on its title and aliases, then at most two
 * past values per fact group. The other side of every open dispute on an item stands right after it. Items are dropped
 * from the end until the article prompt fits {@code inputTokens}, never leaving one side of a dispute without the
 * other; temporal facts and cluster claims are derived from what is left. No model is called.
 */
@Service
public class ArticleEvidence {
  private static final int MAX_QUERY_ALIASES = 3;
  private static final int PAST_PER_GROUP = 2;
  private static final double CHARS_PER_TOKEN = 4.0;

  private final MemoryStore store;
  private final RetrievalService retrieval;

  public ArticleEvidence(MemoryStore store, RetrievalService retrieval) {
    this.store = store;
    this.retrieval = retrieval;
  }

  /** One evidence item before refs are assigned, with the memory temporal facts are extracted from. */
  private record Candidate(String memoryId, String content, String type, String origin,
                           List<TemporalValidity> validity, Memory temporal, MemoryOrigin source) {}

  public ArticleInput gather(String profileId, String profileName, Subject subject, List<LinkTarget> links,
                             List<LinkTarget> glossary, WikiProperties cfg) {
    TemporalSnapshot snapshot = store.temporalSnapshot(null, null);
    List<VisibleMemory> direct = new ArrayList<>(
      store.readWiki(w -> w.visible(profileId, subject.memoryIds(), snapshot)));
    direct.sort(Comparator.comparing(ArticleEvidence::statedTime, Comparator.nullsLast(Comparator.reverseOrder()))
      .thenComparing(v -> v.memory().id()));

    Set<String> enabled = store.readWiki(w -> w.synthesisSources(profileId));

    // Recall runs outside any storage callback, at the same watermark as every other read here.
    List<String> recalled = retrieval.recall(profileName, query(subject), cfg.recallLimit(), false, RecallMode.EVIDENCE,
        false, snapshot.asOf().toString(), snapshot.knownAsOf().toString(), SourceFilter.ownAnd(enabled))
      .candidates().stream().map(RecallCandidate::memory).map(Memory::id).filter(Objects::nonNull).distinct().toList();

    List<Dispute> disputes = new ArrayList<>();
    List<Candidate> candidates = store.readWiki(w -> {
      List<Candidate> all = new ArrayList<>();
      Set<String> seen = new LinkedHashSet<>();
      for (VisibleMemory v : direct) {
        if (seen.add(v.memory().id())) all.add(candidate(v, "direct"));
      }
      // The repository drops what recall may return but the wiki never reads: child-profile, trace,
      // task, cluster, code-summary and forgotten memories. Recall's list order is kept.
      Map<String, VisibleMemory> eligible = new HashMap<>();
      w.visible(profileId, recalled, snapshot).forEach(v -> eligible.put(v.memory().id(), v));
      for (String id : recalled) {
        VisibleMemory v = eligible.get(id);
        if (v != null && seen.add(id)) all.add(candidate(v, "recall"));
      }
      all = withCounterparts(w, profileId, all, disputes, snapshot);
      all.forEach(c -> seen.add(c.memoryId()));
      Map<String, Integer> perGroup = new HashMap<>();
      List<Candidate> past = new ArrayList<>();
      for (Candidate c : all) {
        for (PastValue value : w.pastValues(profileId, c.memoryId(), snapshot, PAST_PER_GROUP)) {
          String group = value.validity().getFirst().factGroup();
          if (perGroup.getOrDefault(group, 0) < PAST_PER_GROUP && seen.add(value.memoryId())) {
            perGroup.merge(group, 1, Integer::sum);
            past.add(candidate(value));
          }
        }
      }
      all.addAll(past);
      return all;
    });

    List<ClusterRepository.Synthesis> syntheses = subject.clusterIds().isEmpty() ? List.of()
      : store.readClusters(c -> subject.clusterIds().stream()
          .map(id -> c.synthesis(profileId, id, snapshot)).flatMap(Optional::stream).toList());

    // Every item's content reaches the prompt verbatim, so a prefix whose content alone is over budget
    // can never fit: skip straight past those before measuring whole prompts.
    int n = 0;
    long chars = 0;
    long maxChars = (long) (cfg.inputTokens() * CHARS_PER_TOKEN);
    while (n < candidates.size() && chars + length(candidates.get(n)) <= maxChars) {
      chars += length(candidates.get(n));
      n++;
    }
    ArticleInput input = input(subject, paired(candidates.subList(0, n), disputes), disputes, syntheses, links, glossary, snapshot, cfg);
    while (n > 0 && Tokens.estimate(WikiPrompts.article(input)) > cfg.inputTokens()) {
      n--;
      input = input(subject, paired(candidates.subList(0, n), disputes), disputes, syntheses, links, glossary, snapshot, cfg);
    }
    return input;
  }

  /**
   * {@code found} with the other side of every open dispute on an item moved or added right after it, so truncation
   * rarely parts them. A counterpart may itself be disputed, so this follows disputes until no new memory appears.
   * The disputes are added to {@code disputes}; with none, the order is unchanged.
   */
  private static List<Candidate> withCounterparts(WikiRepository w, String profileId, List<Candidate> found,
                                                  List<Dispute> disputes, TemporalSnapshot snapshot) {
    Map<String, Candidate> byId = new LinkedHashMap<>();
    found.forEach(c -> byId.put(c.memoryId(), c));
    Set<String> asked = new HashSet<>();
    while (!asked.containsAll(byId.keySet())) {
      List<String> ids = byId.keySet().stream().filter(asked::add).toList();
      List<Dispute> touching = w.disputes(profileId, ids, snapshot).stream()
        .filter(d -> disputes.stream().noneMatch(known -> known.id().equals(d.id()))).toList();
      disputes.addAll(touching);
      List<String> missing = touching.stream().flatMap(d -> d.sides().stream()).map(Dispute.Side::memoryId)
        .filter(id -> !byId.containsKey(id)).distinct().toList();
      w.visible(profileId, missing, snapshot).forEach(v -> byId.put(v.memory().id(), candidate(v, "conflict")));
    }
    if (disputes.isEmpty()) return found;
    Map<String, Candidate> ordered = new LinkedHashMap<>();
    byId.keySet().forEach(id -> place(id, byId, disputes, ordered));
    return new ArrayList<>(ordered.values());
  }

  private static void place(String id, Map<String, Candidate> byId, List<Dispute> disputes, Map<String, Candidate> ordered) {
    if (ordered.containsKey(id)) return;
    ordered.put(id, byId.get(id));
    for (Dispute dispute : disputes) {
      if (dispute.touches(id)) place(dispute.counterpart(id).memoryId(), byId, disputes, ordered);
    }
  }

  /** {@code kept} without any item that lost the other side of a dispute; a lone side would read as settled. */
  private static List<Candidate> paired(List<Candidate> kept, List<Dispute> disputes) {
    if (disputes.isEmpty()) return kept;
    List<Candidate> left = new ArrayList<>(kept);
    boolean dropped = true;
    while (dropped) {
      Set<String> ids = left.stream().map(Candidate::memoryId).collect(Collectors.toSet());
      dropped = left.removeIf(c -> disputes.stream()
        .anyMatch(d -> d.touches(c.memoryId()) && !ids.contains(d.counterpart(c.memoryId()).memoryId())));
    }
    return left;
  }

  private static ArticleInput input(Subject subject, List<Candidate> kept, List<Dispute> disputes,
                                    List<ClusterRepository.Synthesis> syntheses,
                                    List<LinkTarget> links, List<LinkTarget> glossary, TemporalSnapshot snapshot,
                                    WikiProperties cfg) {
    List<EvidenceItem> evidence = new ArrayList<>(kept.size());
    Map<String, Integer> positions = new HashMap<>();
    for (Candidate c : kept) {
      positions.put(c.memoryId(), evidence.size() + 1);
      evidence.add(new EvidenceItem("E" + (evidence.size() + 1), c.memoryId(), c.content(), c.type(), c.origin(),
        WikiData.Validity.of(c.validity()), c.source()));
    }
    List<String> temporalFacts = new TemporalExtractor()
      .extract("", snapshot.asOf(), kept.stream().map(Candidate::temporal).toList())
      .stream().map(TemporalFact::render).toList();
    List<Conflict> conflicts = disputes.stream().filter(d -> positions.containsKey(d.left().memoryId())
        && positions.containsKey(d.right().memoryId()))
      .map(d -> new Conflict(d.version().id(), d.version().reason(),
        d.sides().stream().map(side -> positions.get(side.memoryId())).sorted().map(i -> "E" + i).toList())).toList();
    return new ArticleInput(subject, List.copyOf(evidence), temporalFacts, claims(syntheses, positions), conflicts,
      List.copyOf(links), List.copyOf(glossary), cfg.outputTokens());
  }

  /** Claims whose every supporting memory is in the evidence, citing those items' refs in evidence order. */
  private static List<ClusterClaim> claims(List<ClusterRepository.Synthesis> syntheses, Map<String, Integer> positions) {
    List<ClusterClaim> claims = new ArrayList<>();
    for (ClusterRepository.Synthesis synthesis : syntheses) {
      for (ClusterRepository.Claim claim : synthesis.claims()) {
        List<String> supports = claim.supports().stream().map(ClusterRepository.Source::memoryId).distinct().toList();
        if (!supports.isEmpty() && positions.keySet().containsAll(supports)) {
          claims.add(new ClusterClaim(claim.text(), supports.stream().map(positions::get).sorted().map(i -> "E" + i).toList()));
        }
      }
    }
    return List.copyOf(claims);
  }

  /** The title and up to three aliases. */
  private static String query(Subject subject) {
    return Stream.concat(Stream.of(subject.title()), subject.aliases().stream().limit(MAX_QUERY_ALIASES))
      .filter(s -> s != null && !s.isBlank()).distinct().reduce((a, b) -> a + " " + b).orElse("");
  }

  private static Candidate candidate(VisibleMemory v, String origin) {
    Memory m = v.memory();
    String payload = payload(v.validity(), m.payload());
    return new Candidate(m.id(), m.content(), m.type().wire(), origin, v.validity(),
      Memory.of(m.type(), m.content(), null, m.topicKey(), payload), MemoryOrigins.parse(m.payload()).orElse(null));
  }

  private static Candidate candidate(PastValue value) {
    String payload = payload(value.validity(), null);
    return new Candidate(value.memoryId(), value.content(), value.type(), "past", value.validity(),
      Memory.of(MemoryType.fromWire(value.type()), value.content(), null, null, payload), value.source());
  }

  /** The selected revision's payload, which a revision may have changed, else the memory's own. */
  private static String payload(List<TemporalValidity> validity, String fallback) {
    String revision = validity.isEmpty() ? null : validity.getFirst().sourcePayload();
    return revision != null ? revision : fallback;
  }

  /** When the memory was stated, else when it happened, else when it was stored. */
  static Instant statedTime(VisibleMemory v) {
    String payload = payload(v.validity(), v.memory().payload());
    Instant stated = MemoryTimes.instantField(payload, MemoryTimes.STATED_AT);
    if (stated != null) return stated;
    Instant occurred = MemoryTimes.instantField(payload, MemoryTimes.OCCURRED_AT);
    return occurred != null ? occurred : v.memory().createdAt();
  }

  private static long length(Candidate c) {
    return c.content() == null ? 0 : c.content().length();
  }
}
