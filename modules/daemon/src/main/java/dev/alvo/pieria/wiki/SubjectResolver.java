package dev.alvo.pieria.wiki;

import dev.alvo.pieria.tools.Hash;
import dev.alvo.pieria.tools.TextSimilarity;
import dev.alvo.pieria.wiki.WikiData.ClusterStat;
import dev.alvo.pieria.wiki.WikiData.EntityStat;
import dev.alvo.pieria.wiki.WikiData.Kind;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Deterministic resolution of entity and cluster statistics into wiki subjects. */
public final class SubjectResolver {

  private static final double MERGE_THRESHOLD = 0.5;
  private static final int MAX_TOKEN_FANOUT = 200;
  private static final double CLUSTER_ATTACH_SHARE = 0.7;
  private static final double PARENT_SHARE = 0.5;

  private SubjectResolver() {}

  /** A subject under construction; mutable only within {@link #resolve}. */
  private static final class Draft {
    String id;
    Kind kind;
    String title;
    List<String> aliases = List.of();
    String entityType = "";
    List<String> entityIds = List.of();
    List<String> clusterIds = new ArrayList<>();
    List<String> synthesisIds = new ArrayList<>();
    Set<String> memoryIds = new TreeSet<>();
    Set<String> keyTokens = Set.of();
    double prior;
    int places;
    double share;
    State state = State.HIDDEN;
    String parentId;
  }

  public static List<Subject> resolve(
      String profileId,
      List<EntityStat> entities,
      List<ClusterStat> clusters,
      List<Subject> previous,
      Map<String, String> sessionOf,
      int eligibleMemories,
      int minPageSupport,
      int maxPages) {
    List<Draft> drafts = entitySubjects(profileId, entities, previous);
    attachClusters(profileId, drafts, clusters, minPageSupport);
    measure(drafts, sessionOf, eligibleMemories);
    assignStates(drafts, minPageSupport, maxPages);

    List<Subject> out = new ArrayList<>();
    for (Draft d : drafts) {
      out.add(
          new Subject(
              d.id, d.kind, d.title, d.aliases, d.entityType, d.entityIds,
              sorted(d.clusterIds), sorted(d.synthesisIds), d.memoryIds, d.memoryIds.size(),
              d.prior, d.places, d.share, d.state, d.parentId, signature(d)));
    }
    if (out.stream().map(Subject::id).distinct().count() != out.size()) {
      throw new IllegalStateException("duplicate subject id");
    }
    out.sort(Comparator.comparingDouble(Subject::prior).reversed().thenComparing(Subject::id));
    return out;
  }

  // ---- steps 1-4: filter, key, merge, canonical entity and id ----

  private static List<Draft> entitySubjects(
      String profileId, List<EntityStat> entities, List<Subject> previous) {
    List<EntityStat> kept =
        entities.stream()
            .filter(e -> e.name() != null && !SubjectNames.generic(e.name()))
            .filter(e -> !e.memoryIds().isEmpty())
            .sorted(Comparator.comparing(EntityStat::entityId))
            .toList();
    int n = kept.size();
    String[] keys = new String[n];
    String[] compacts = new String[n];
    List<Set<String>> tokens = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      keys[i] = SubjectNames.key(kept.get(i).name());
      compacts[i] = SubjectNames.compact(kept.get(i).name());
      tokens.add(new HashSet<>(Arrays.asList(keys[i].split(" "))));
    }

    int[] parent = new int[n];
    for (int i = 0; i < n; i++) {
      parent[i] = i;
    }
    Map<String, List<Integer>> byKey = new HashMap<>();
    Map<String, List<Integer>> byCompact = new HashMap<>();
    Map<String, List<Integer>> byToken = new HashMap<>();
    for (int i = 0; i < n; i++) {
      byKey.computeIfAbsent(keys[i], k -> new ArrayList<>()).add(i);
      byCompact.computeIfAbsent(compacts[i], k -> new ArrayList<>()).add(i);
      for (String t : tokens.get(i)) {
        byToken.computeIfAbsent(t, k -> new ArrayList<>()).add(i);
      }
    }
    for (Map<String, List<Integer>> equal : List.of(byKey, byCompact)) {
      for (List<Integer> same : equal.values()) {
        for (int j = 1; j < same.size(); j++) {
          union(parent, same.get(0), same.get(j));
        }
      }
    }
    for (List<Integer> sharing : byToken.values()) {
      if (sharing.size() > MAX_TOKEN_FANOUT) {
        continue;
      }
      for (int a = 0; a < sharing.size(); a++) {
        for (int b = a + 1; b < sharing.size(); b++) {
          int i = sharing.get(a);
          int j = sharing.get(b);
          if (find(parent, i) != find(parent, j)
              && TextSimilarity.jaccard(tokens.get(i), tokens.get(j)) >= MERGE_THRESHOLD
              && TextSimilarity.jaccard(kept.get(i).memoryIds(), kept.get(j).memoryIds())
                  >= MERGE_THRESHOLD) {
            union(parent, i, j);
          }
        }
      }
    }

    Map<Integer, List<Integer>> groups = new TreeMap<>();
    for (int i = 0; i < n; i++) {
      groups.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(i);
    }
    List<Draft> drafts = new ArrayList<>();
    Map<Draft, String> canonicalOf = new LinkedHashMap<>();
    for (List<Integer> members : groups.values()) {
      Draft d = new Draft();
      EntityStat canon =
          members.stream()
              .map(kept::get)
              .min(
                  Comparator.comparingInt((EntityStat e) -> -e.memoryIds().size())
                      .thenComparingInt(e -> e.name().length())
                      .thenComparing(EntityStat::entityId))
              .orElseThrow();
      d.kind = SubjectNames.codeLike(canon.name()) ? Kind.CODE : Kind.ENTITY;
      d.title = SubjectNames.title(canon.name(), d.kind);
      d.entityType = canon.type() == null ? "" : canon.type();
      d.entityIds = members.stream().map(i -> kept.get(i).entityId()).sorted().toList();
      d.aliases =
          members.stream()
              .map(i -> kept.get(i).name().strip())
              .filter(nm -> !nm.equalsIgnoreCase(canon.name().strip()))
              .distinct()
              .sorted()
              .toList();
      members.forEach(i -> d.memoryIds.addAll(kept.get(i).memoryIds()));
      d.keyTokens = new HashSet<>(Arrays.asList(SubjectNames.key(canon.name()).split(" ")));
      d.id = Hash.hash128(profileId, "subject", canon.entityId());
      drafts.add(d);
      canonicalOf.put(d, canon.entityId());
    }
    keepExistingIds(profileId, drafts, canonicalOf, previous);
    return drafts;
  }

  /**
   * Each group keeps the id of the previous subject its entities overlap most. An unclaimed group
   * whose default id was taken by a claim gets a fallback id derived from its entity set.
   */
  private static void keepExistingIds(
      String profileId, List<Draft> drafts, Map<Draft, String> canonicalOf, List<Subject> previous) {
    Map<String, List<Subject>> byEntity = new HashMap<>();
    for (Subject p : previous) {
      for (String entityId : p.entityIds()) {
        byEntity.computeIfAbsent(entityId, k -> new ArrayList<>()).add(p);
      }
    }
    List<Draft> order = new ArrayList<>(drafts);
    order.sort(
        Comparator.comparingInt((Draft d) -> -d.memoryIds.size())
            .thenComparing(canonicalOf::get));
    Set<String> claimed = new HashSet<>();
    Set<String> taken = new HashSet<>();
    List<Draft> unclaimed = new ArrayList<>();
    for (Draft d : order) {
      Map<Subject, Integer> overlap = new HashMap<>();
      for (String entityId : d.entityIds) {
        for (Subject p : byEntity.getOrDefault(entityId, List.of())) {
          if (!claimed.contains(p.id())) {
            overlap.merge(p, 1, Integer::sum);
          }
        }
      }
      Subject best = null;
      int bestOverlap = 0;
      for (Map.Entry<Subject, Integer> e : overlap.entrySet()) {
        if (e.getValue() > bestOverlap
            || (e.getValue() == bestOverlap && e.getKey().id().compareTo(best.id()) < 0)) {
          best = e.getKey();
          bestOverlap = e.getValue();
        }
      }
      if (best == null) {
        unclaimed.add(d);
      } else {
        claimed.add(best.id());
        d.id = best.id();
        taken.add(d.id);
      }
    }
    for (Draft d : unclaimed) {
      if (taken.contains(d.id)) {
        d.id =
            Hash.hash128(
                profileId, "subject", canonicalOf.get(d), String.join(",", d.entityIds));
      }
      taken.add(d.id);
    }
  }

  // ---- step 5: clusters ----

  private static void attachClusters(
      String profileId, List<Draft> drafts, List<ClusterStat> clusters, int minPageSupport) {
    List<Draft> entityDrafts = List.copyOf(drafts);
    Map<Draft, Set<String>> original = new HashMap<>();
    entityDrafts.forEach(d -> original.put(d, Set.copyOf(d.memoryIds)));
    List<ClusterStat> ordered =
        clusters.stream()
            .filter(c -> !c.memoryIds().isEmpty())
            .sorted(Comparator.comparing(ClusterStat::clusterId))
            .toList();
    for (ClusterStat c : ordered) {
      Draft host = null;
      double hostShare = 0;
      if (c.memoryIds().size() >= minPageSupport) {
        for (Draft d : entityDrafts) {
          double share = share(c.memoryIds(), original.get(d));
          if (share >= CLUSTER_ATTACH_SHARE
              && (share > hostShare
                  || (share == hostShare && d.id.compareTo(host.id) < 0))) {
            host = d;
            hostShare = share;
          }
        }
      }
      if (host != null) {
        host.memoryIds.addAll(c.memoryIds());
        host.clusterIds.add(c.clusterId());
        if (c.synthesisId() != null) {
          host.synthesisIds.add(c.synthesisId());
        }
        continue;
      }
      Draft d = new Draft();
      d.id = Hash.hash128(profileId, "cluster", c.clusterId());
      d.kind = Kind.CLUSTER;
      d.title = c.title();
      d.memoryIds.addAll(c.memoryIds());
      d.clusterIds.add(c.clusterId());
      if (c.synthesisId() != null) {
        d.synthesisIds.add(c.synthesisId());
      }
      d.keyTokens = new HashSet<>(Arrays.asList(SubjectNames.key(c.title()).split(" ")));
      drafts.add(d);
    }
  }

  // ---- step 6: measures ----

  /**
   * Support, the distinct places the memories sit in (a memory with no session is its own place), the prior
   * {@code support x ln(1 + places)}, and the share of all eligible memories in percent, to one decimal.
   */
  private static void measure(List<Draft> drafts, Map<String, String> sessionOf, int eligibleMemories) {
    for (Draft d : drafts) {
      Set<String> places = new HashSet<>();
      for (String m : d.memoryIds) {
        String session = sessionOf.get(m);
        places.add(session == null ? "m:" + m : "s:" + session);
      }
      d.places = places.size();
      d.prior = d.memoryIds.size() * Math.log(1 + d.places);
      d.share = Math.round(1000.0 * d.memoryIds.size() / Math.max(1, eligibleMemories)) / 10.0;
    }
  }

  // ---- step 7: state and parent ----

  private static void assignStates(List<Draft> drafts, int minPageSupport, int maxPages) {
    List<Draft> eligible =
        drafts.stream()
            .filter(
                d ->
                    d.memoryIds.size()
                        >= (d.kind == Kind.CODE ? 2 * minPageSupport : minPageSupport))
            .sorted(Comparator.comparingDouble((Draft d) -> d.prior).reversed()
                .thenComparing(d -> d.id))
            .limit(Math.max(0, maxPages))
            .toList();
    eligible.forEach(d -> d.state = State.PAGE);

    for (Draft d : drafts) {
      if (d.state == State.PAGE) {
        continue;
      }
      Draft parent = null;
      double best = 0;
      for (Draft p : eligible) {
        double share = share(d.memoryIds, p.memoryIds);
        if (share >= PARENT_SHARE && (share > best || (share == best && p.id.compareTo(parent.id) < 0))) {
          parent = p;
          best = share;
        }
      }
      if (parent == null) {
        for (Draft p : eligible) {
          if (p.keyTokens.size() > d.keyTokens.size()
              && p.keyTokens.containsAll(d.keyTokens)
              && (parent == null
                  || p.memoryIds.size() > parent.memoryIds.size()
                  || (p.memoryIds.size() == parent.memoryIds.size() && p.id.compareTo(parent.id) < 0))) {
            parent = p;
          }
        }
      }
      if (parent != null) {
        d.state = State.GLOSSARY;
        d.parentId = parent.id;
      }
    }
  }

  // ---- step 8: signature ----

  private static String signature(Draft d) {
    return signature(d.memoryIds, d.synthesisIds);
  }

  /** The signature of a memory set (in its iteration order, sorted ids) and a set of synthesis ids. */
  static String signature(Collection<String> memoryIds, Collection<String> synthesisIds) {
    return Hash.hash128(
        String.join("\n", memoryIds),
        "|",
        String.join("\n", synthesisIds.stream().distinct().sorted().toList()));
  }

  // ---- helpers ----

  private static double share(Set<String> inner, Set<String> outer) {
    if (inner.isEmpty()) {
      return 0;
    }
    long hit = inner.stream().filter(outer::contains).count();
    return (double) hit / inner.size();
  }

  private static List<String> sorted(List<String> values) {
    return values.stream().distinct().sorted().toList();
  }

  private static int find(int[] parent, int i) {
    while (parent[i] != i) {
      parent[i] = parent[parent[i]];
      i = parent[i];
    }
    return i;
  }

  private static void union(int[] parent, int a, int b) {
    int ra = find(parent, a);
    int rb = find(parent, b);
    if (ra != rb) {
      parent[Math.max(ra, rb)] = Math.min(ra, rb);
    }
  }
}
