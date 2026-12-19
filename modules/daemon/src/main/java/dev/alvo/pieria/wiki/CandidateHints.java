package dev.alvo.pieria.wiki;

import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.tools.StringKit;
import dev.alvo.pieria.wiki.WikiData.Hint;
import dev.alvo.pieria.wiki.WikiData.Neighbour;
import dev.alvo.pieria.wiki.WikiData.Sample;
import dev.alvo.pieria.wiki.WikiData.SampleMemory;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Evidence a curation prompt carries for each candidate topic: the other candidates it sits next to and a few
 * memory excerpts. Closeness is cosine over vectors centred on the profile's mean embedding, because raw
 * embeddings of one person's memories all share a large common component that would make everything look alike.
 *
 * <p>Vectors of a width other than the profile mean's are ignored everywhere, and without a profile mean no
 * candidate has a centroid. Every embedding needed (the profile sample and each candidate's first memories) is
 * fetched in one read and held for the whole computation; the double-precision copies made for a candidate are
 * dropped once it is done, so beyond the fetched floats only the centroids are kept.
 */
public final class CandidateHints {

  static final int PROFILE_SAMPLE = 3000;
  static final int MEMORIES_PER_CANDIDATE = 400;
  static final int MIN_VECTORS = 3;
  static final double NEIGHBOUR_THRESHOLD = 0.3;
  static final int MAX_NEIGHBOURS = 5;
  static final int CLOSEST_SAMPLES = 2;
  static final int TOTAL_SAMPLES = 3;
  static final int SAMPLE_CHARS = 240;

  /** {@code centroids} holds the centred, normalised centroid of each candidate that has one. */
  public record Result(Map<String, Hint> hints, Map<String, float[]> centroids) {}

  /** What the vectors decided: each candidate's neighbours and the ids of its samples, plus the centroids. */
  record Selection(
      Map<String, List<Neighbour>> neighbours, Map<String, List<String>> sampleIds, Map<String, float[]> centroids) {

    Set<String> allSampleIds() {
      Set<String> ids = new LinkedHashSet<>();
      sampleIds.values().forEach(ids::addAll);
      return ids;
    }
  }

  private CandidateHints() {}

  /**
   * Two reads: first only creation times and vectors, which decide the samples; then the content of the chosen
   * samples alone.
   */
  public static Result load(MemoryStore store, String profileId, List<Subject> candidates, TemporalSnapshot s) {
    List<String> sampleIds = store.readWiki(w -> w.profileSampleIds(profileId, s, PROFILE_SAMPLE));
    Map<String, List<String>> firstIds = firstIds(candidates);
    Set<String> candidateIds = new LinkedHashSet<>();
    firstIds.values().forEach(candidateIds::addAll);
    Set<String> wanted = new LinkedHashSet<>(sampleIds);
    wanted.addAll(candidateIds);
    Map<String, float[]> embeddings = store.embeddingsFor(profileId, wanted);
    Map<String, Instant> createdAt = store.readWiki(w -> w.createdAt(profileId, candidateIds));
    Selection selection = select(candidates, firstIds, embeddings, sampleIds, createdAt);
    Map<String, SampleMemory> memories = store.readWiki(w -> w.sampleMemories(profileId, selection.allSampleIds()));
    return assemble(candidates, selection, memories);
  }

  /** Both steps over memories already in hand. */
  static Result compute(
      List<Subject> candidates,
      Map<String, float[]> embeddings,
      List<String> profileSampleIds,
      Map<String, SampleMemory> memories) {
    Map<String, Instant> createdAt = new HashMap<>();
    memories.forEach((id, m) -> createdAt.put(id, m.createdAt()));
    Selection selection = select(candidates, firstIds(candidates), embeddings, profileSampleIds, createdAt);
    return assemble(candidates, selection, memories);
  }

  /** Pure and deterministic: iteration is sorted and every tie is broken by id. */
  static Selection select(
      List<Subject> candidates,
      Map<String, List<String>> firstIds,
      Map<String, float[]> embeddings,
      List<String> profileSampleIds,
      Map<String, Instant> createdAt) {
    double[] mu = profileMean(profileSampleIds, embeddings);
    List<Subject> ordered = candidates.stream().sorted(Comparator.comparing(Subject::id)).toList();

    Map<String, double[]> centroids = new TreeMap<>();
    Map<String, List<String>> sampleIds = new TreeMap<>();
    for (Subject c : ordered) {
      List<String> ids = firstIds.get(c.id());
      int width = mu != null ? mu.length : firstWidth(ids, embeddings);
      double[] mean = meanOf(ids, embeddings, width);
      boolean enough = mean != null && count(ids, embeddings, width) >= MIN_VECTORS;
      if (enough && mu != null) {
        double[] centred = normalise(subtract(mean, mu));
        if (centred != null) centroids.put(c.id(), centred);
      }
      sampleIds.put(c.id(), chooseSamples(ids, enough ? normalise(mean) : null, embeddings, width, createdAt));
    }

    Map<String, List<Neighbour>> neighbours = new TreeMap<>();
    for (Subject c : ordered) {
      List<Neighbour> found = new ArrayList<>();
      double[] own = centroids.get(c.id());
      if (own != null) {
        for (Subject other : ordered) {
          double[] theirs = centroids.get(other.id());
          if (other.id().equals(c.id()) || theirs == null) continue;
          double cos = dot(own, theirs);
          if (cos >= NEIGHBOUR_THRESHOLD) {
            found.add(new Neighbour(other.id(), other.title(), Math.round(cos * 100) / 100.0));
          }
        }
        found.sort(Comparator.comparingDouble(Neighbour::similarity).reversed().thenComparing(Neighbour::id));
      }
      neighbours.put(c.id(), List.copyOf(found.subList(0, Math.min(MAX_NEIGHBOURS, found.size()))));
    }
    Map<String, float[]> out = new TreeMap<>();
    centroids.forEach((id, v) -> out.put(id, toFloats(v)));
    return new Selection(neighbours, sampleIds, out);
  }

  /** Turns the chosen sample ids into excerpts; an id with no memory is skipped. */
  static Result assemble(List<Subject> candidates, Selection selection, Map<String, SampleMemory> memories) {
    Map<String, Hint> hints = new TreeMap<>();
    for (Subject c : candidates) {
      List<Sample> samples = selection.sampleIds().getOrDefault(c.id(), List.of()).stream()
          .map(memories::get)
          .filter(m -> m != null)
          .map(m -> new Sample(StringKit.truncate(m.content().strip(), SAMPLE_CHARS), m.source()))
          .toList();
      hints.put(c.id(), new Hint(c.id(), selection.neighbours().getOrDefault(c.id(), List.of()), samples));
    }
    return new Result(hints, selection.centroids());
  }

  /** The 2 memories closest to the candidate's uncentred mean (when it has one), then the most recent. */
  private static List<String> chooseSamples(
      List<String> ids,
      double[] uncentredMean,
      Map<String, float[]> embeddings,
      int width,
      Map<String, Instant> createdAt) {
    List<String> chosen = new ArrayList<>();
    if (uncentredMean != null) {
      Map<String, Double> closeness = new HashMap<>();
      for (String id : ids) {
        double[] v = normalised(embeddings.get(id), width);
        if (v != null && createdAt.containsKey(id)) closeness.put(id, dot(uncentredMean, v));
      }
      closeness.entrySet().stream()
          .sorted(Map.Entry.<String, Double>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
          .limit(CLOSEST_SAMPLES)
          .forEach(e -> chosen.add(e.getKey()));
    }
    Comparator<String> newest = Comparator.<String, Instant>comparing(createdAt::get).thenComparing(Comparator.naturalOrder()).reversed();
    ids.stream()
        .filter(id -> createdAt.get(id) != null && !chosen.contains(id))
        .sorted(newest)
        .limit(TOTAL_SAMPLES - chosen.size())
        .forEach(chosen::add);
    return List.copyOf(chosen);
  }

  /**
   * Each candidate's memories as the spec words it: sorted ids, the first 400, and only afterwards those with
   * an embedding, so a candidate is not looked at beyond its first 400 ids.
   */
  private static Map<String, List<String>> firstIds(List<Subject> candidates) {
    Map<String, List<String>> out = new HashMap<>();
    for (Subject c : candidates) out.put(c.id(), c.memoryIds().stream().sorted().limit(MEMORIES_PER_CANDIDATE).toList());
    return out;
  }

  /** The mean of the normalised profile-sample vectors of the first vector's width; null with no vector. */
  private static double[] profileMean(List<String> profileSampleIds, Map<String, float[]> embeddings) {
    List<String> sorted = profileSampleIds.stream().sorted().toList();
    int width = firstWidth(sorted, embeddings);
    return meanOf(sorted, embeddings, width);
  }

  private static int firstWidth(List<String> ids, Map<String, float[]> embeddings) {
    for (String id : ids) {
      float[] v = embeddings.get(id);
      if (v != null && v.length > 0) return v.length;
    }
    return 0;
  }

  private static int count(List<String> ids, Map<String, float[]> embeddings, int width) {
    int n = 0;
    for (String id : ids) if (normalised(embeddings.get(id), width) != null) n++;
    return n;
  }

  /** Mean of the usable normalised vectors, one at a time; null when there are none. */
  private static double[] meanOf(List<String> ids, Map<String, float[]> embeddings, int width) {
    if (width == 0) return null;
    double[] sum = new double[width];
    int n = 0;
    for (String id : ids) {
      double[] v = normalised(embeddings.get(id), width);
      if (v == null) continue;
      for (int i = 0; i < width; i++) sum[i] += v[i];
      n++;
    }
    if (n == 0) return null;
    for (int i = 0; i < width; i++) sum[i] /= n;
    return sum;
  }

  /** The unit vector, or null when it is absent, of another width or has no length. */
  private static double[] normalised(float[] v, int width) {
    if (v == null || v.length != width) return null;
    double[] d = new double[width];
    for (int i = 0; i < width; i++) d[i] = v[i];
    return normalise(d);
  }

  private static double[] normalise(double[] v) {
    double norm = Math.sqrt(dot(v, v));
    if (!(norm > 1e-12)) return null;
    double[] out = new double[v.length];
    for (int i = 0; i < v.length; i++) out[i] = v[i] / norm;
    return out;
  }

  private static double[] subtract(double[] a, double[] mu) {
    double[] out = a.clone();
    for (int i = 0; i < out.length; i++) out[i] -= mu[i];
    return out;
  }

  private static double dot(double[] a, double[] b) {
    double sum = 0;
    for (int i = 0; i < a.length; i++) sum += a[i] * b[i];
    return sum;
  }

  private static float[] toFloats(double[] v) {
    float[] out = new float[v.length];
    for (int i = 0; i < v.length; i++) out[i] = (float) v[i];
    return out;
  }
}
