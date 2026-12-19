package dev.alvo.pieria.wiki;

import dev.alvo.pieria.tools.Vectors;
import dev.alvo.pieria.wiki.WikiData.Decision;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Turns stored curation decisions into page, glossary and hidden subjects, and caps the page count. */
public final class Curation {
  private static final double HALF_SHARE = 0.5;
  private static final double NEAR_PAGE = 0.3;
  private static final int MIN_PAGES = 8;
  private static final Comparator<Subject> ORDER =
      Comparator.comparingDouble(Subject::prior).reversed().thenComparing(Subject::id);

  private Curation() {}

  /** What a candidate's chain ends in: a topic id, or {@code null} for a drop or an undecided candidate. */
  private record Resolution(String target) {}

  /**
   * Applies {@code decisions} to the {@code candidateIds} among {@code subjects}. A chain of merges and children is
   * followed to its topic; a chain ending in a drop or an undecided candidate hides every candidate on it; a loop
   * promotes its highest-prior candidate to a topic under its own title. A topic or child renamed by its decision
   * keeps its raw {@code name} as an alias, so it is still found by it. Subjects that are not candidates become
   * glossary under the page holding at least half of their memories, else hidden, and contribute nothing.
   */
  public static List<Subject> apply(
      List<Subject> subjects, Set<String> candidateIds, Map<String, Decision> decisions) {
    Map<String, Subject> byId = new HashMap<>();
    subjects.forEach(s -> byId.put(s.id(), s));
    Map<String, Decision> effective = new HashMap<>();
    for (String id : candidateIds) {
      Decision d = decisions.get(id);
      if (d != null && byId.containsKey(id)) {
        effective.put(id, d);
      }
    }
    Set<String> forced = breakLoops(effective, byId);

    Map<String, Subject> out = new HashMap<>();
    Map<String, Set<String>> memories = new HashMap<>();
    Map<String, Set<String>> clusters = new HashMap<>();
    Map<String, Set<String>> syntheses = new HashMap<>();
    Map<String, Set<String>> aliases = new HashMap<>();
    Map<String, String> titles = new HashMap<>();
    Map<String, State> states = new HashMap<>();
    Map<String, String> parents = new HashMap<>();

    for (String id : candidateIds) {
      Subject s = byId.get(id);
      if (s == null) {
        continue;
      }
      Resolution r = resolve(id, effective, forced, candidateIds);
      String action = action(id, effective, forced);
      if (r.target() == null || action == null) {
        states.put(id, State.HIDDEN);
        continue;
      }
      Decision d = effective.get(id);
      String own = forced.contains(id) || d.title() == null ? s.title() : d.title();
      if (action.equals("topic")) {
        states.put(id, State.PAGE);
        titles.put(id, own);
        memories.computeIfAbsent(id, k -> new TreeSet<>()).addAll(s.memoryIds());
        clusters.computeIfAbsent(id, k -> new TreeSet<>()).addAll(s.clusterIds());
        syntheses.computeIfAbsent(id, k -> new TreeSet<>()).addAll(s.synthesisIds());
        Set<String> kept = aliases.computeIfAbsent(id, k -> new LinkedHashSet<>());
        kept.addAll(s.aliases());
        // A renamed topic stays findable by its raw name; the own-title filter below drops an unchanged one.
        kept.add(s.name());
        continue;
      }
      String target = r.target();
      memories.computeIfAbsent(target, k -> new TreeSet<>()).addAll(s.memoryIds());
      clusters.computeIfAbsent(target, k -> new TreeSet<>()).addAll(s.clusterIds());
      syntheses.computeIfAbsent(target, k -> new TreeSet<>()).addAll(s.synthesisIds());
      if (action.equals("merge")) {
        states.put(id, State.HIDDEN);
        Set<String> joined = aliases.computeIfAbsent(target, k -> new LinkedHashSet<>());
        joined.addAll(s.aliases());
        joined.add(s.name());
      } else {
        states.put(id, State.GLOSSARY);
        parents.put(id, target);
        titles.put(id, own);
        aliases.put(id, new LinkedHashSet<>(s.aliases()));
        aliases.get(id).add(s.name());
      }
    }

    Map<String, Set<String>> pageMemories = new HashMap<>();
    states.forEach((id, state) -> {
      if (state == State.PAGE) {
        pageMemories.put(id, memories.get(id));
      }
    });

    for (Subject s : subjects) {
      String id = s.id();
      if (candidateIds.contains(id) && byId.containsKey(id)) {
        continue;
      }
      String parent = null;
      double best = 0;
      for (Map.Entry<String, Set<String>> page : pageMemories.entrySet()) {
        double share = share(s.memoryIds(), page.getValue());
        if (share >= HALF_SHARE
            && (share > best || (share == best && page.getKey().compareTo(parent) < 0))) {
          parent = page.getKey();
          best = share;
        }
      }
      states.put(id, parent == null ? State.HIDDEN : State.GLOSSARY);
      if (parent != null) {
        parents.put(id, parent);
      }
    }

    List<Subject> result = new ArrayList<>();
    for (Subject s : subjects) {
      String id = s.id();
      State state = states.getOrDefault(id, State.HIDDEN);
      boolean page = state == State.PAGE;
      Set<String> mem = page ? memories.get(id) : s.memoryIds();
      List<String> cl = page ? List.copyOf(clusters.get(id)) : s.clusterIds();
      List<String> syn = page ? List.copyOf(syntheses.get(id)) : s.synthesisIds();
      String title = titles.getOrDefault(id, s.title());
      List<String> al = s.aliases();
      // Pages and model-decided children carry curated aliases; everything else keeps the resolver's.
      if (aliases.containsKey(id)) {
        al = aliases.get(id).stream()
            .filter(a -> !a.equalsIgnoreCase(title))
            .distinct()
            .toList();
      }
      String signature = SubjectResolver.signature(mem, syn);
      result.add(new Subject(id, s.kind(), title, s.name(), al, s.entityType(), s.entityIds(), cl, syn, mem,
          mem.size(), s.prior(), s.places(), s.share(), state, parents.get(id), signature));
    }
    result.sort(ORDER);
    return result;
  }

  /**
   * Keeps the first {@code limit} pages by prior; every page beyond it becomes glossary under the kept page whose
   * centroid is nearest (cosine at least 0.3), else hidden, and takes its glossary children with it.
   */
  public static List<Subject> budget(
      List<Subject> curated, int eligibleMemories, int maxPages, Map<String, float[]> centroids) {
    int limit = Math.min(maxPages, Math.max(MIN_PAGES, (int) Math.round(Math.sqrt(eligibleMemories))));
    List<Subject> pages =
        curated.stream().filter(s -> s.state() == State.PAGE).sorted(ORDER).toList();
    if (pages.size() <= limit) {
      return curated.stream().sorted(ORDER).toList();
    }
    List<Subject> kept = pages.subList(0, Math.max(0, limit));
    Set<String> keptIds = new HashSet<>();
    kept.forEach(s -> keptIds.add(s.id()));
    Map<String, String> newParent = new HashMap<>();
    for (Subject over : pages.subList(Math.max(0, limit), pages.size())) {
      newParent.put(over.id(), nearest(over, kept, centroids));
    }
    List<Subject> result = new ArrayList<>();
    for (Subject s : curated) {
      if (newParent.containsKey(s.id())) {
        result.add(move(s, newParent.get(s.id())));
      } else if (s.state() == State.GLOSSARY && newParent.containsKey(s.parentId())) {
        result.add(move(s, newParent.get(s.parentId())));
      } else {
        result.add(s);
      }
    }
    result.sort(ORDER);
    return result;
  }

  private static Subject move(Subject s, String parent) {
    return new Subject(s.id(), s.kind(), s.title(), s.name(), s.aliases(), s.entityType(), s.entityIds(),
        s.clusterIds(), s.synthesisIds(), s.memoryIds(), s.support(), s.prior(), s.places(), s.share(),
        parent == null ? State.HIDDEN : State.GLOSSARY, parent, s.signature());
  }

  private static String nearest(Subject over, List<Subject> kept, Map<String, float[]> centroids) {
    float[] own = centroids.get(over.id());
    if (own == null) {
      return null;
    }
    String best = null;
    double bestCosine = NEAR_PAGE;
    for (Subject page : kept) {
      float[] other = centroids.get(page.id());
      if (other == null) {
        continue;
      }
      double cosine = Vectors.cosine(own, other);
      if (cosine >= NEAR_PAGE
          && (best == null || cosine > bestCosine || (cosine == bestCosine && page.id().compareTo(best) < 0))) {
        best = page.id();
        bestCosine = cosine;
      }
    }
    return best;
  }

  /** The action used for a candidate: a loop's forced topic acts as {@code topic}; null when undecided. */
  private static String action(String id, Map<String, Decision> effective, Set<String> forced) {
    if (forced.contains(id)) {
      return "topic";
    }
    Decision d = effective.get(id);
    return d == null ? null : d.action();
  }

  private static Resolution resolve(
      String start, Map<String, Decision> effective, Set<String> forced, Set<String> candidateIds) {
    String node = start;
    Set<String> seen = new HashSet<>();
    while (true) {
      String action = action(node, effective, forced);
      if (action == null || !seen.add(node)) {
        return new Resolution(null);
      }
      switch (action) {
        case "topic" -> {
          return new Resolution(node);
        }
        case "merge", "child" -> {
          String next = effective.get(node).intoId();
          if (next == null || !candidateIds.contains(next)) {
            return new Resolution(null);
          }
          node = next;
        }
        default -> {
          return new Resolution(null);
        }
      }
    }
  }

  /** Finds every merge/child loop and picks its highest-prior candidate, ties by id, to act as a topic. */
  private static Set<String> breakLoops(Map<String, Decision> effective, Map<String, Subject> byId) {
    Set<String> forced = new HashSet<>();
    for (String start : new TreeSet<>(effective.keySet())) {
      List<String> path = new ArrayList<>();
      String node = start;
      while (node != null && effective.containsKey(node) && !forced.contains(node)) {
        Decision d = effective.get(node);
        if (!d.action().equals("merge") && !d.action().equals("child")) {
          break;
        }
        int at = path.indexOf(node);
        if (at >= 0) {
          path.subList(at, path.size()).stream()
              .min(Comparator.comparingDouble((String id) -> -byId.get(id).prior()).thenComparing(id -> id))
              .ifPresent(forced::add);
          break;
        }
        path.add(node);
        node = d.intoId();
      }
    }
    return forced;
  }

  private static double share(Set<String> inner, Set<String> outer) {
    if (inner.isEmpty()) {
      return 0;
    }
    long hit = inner.stream().filter(outer::contains).count();
    return (double) hit / inner.size();
  }
}
