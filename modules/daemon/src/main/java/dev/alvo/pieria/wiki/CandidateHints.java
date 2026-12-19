package dev.alvo.pieria.wiki;

import dev.alvo.pieria.domain.temporal.TemporalSnapshot;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.tools.StringKit;
import dev.alvo.pieria.wiki.WikiData.Hint;
import dev.alvo.pieria.wiki.WikiData.Neighbour;
import dev.alvo.pieria.wiki.WikiData.Sample;
import dev.alvo.pieria.wiki.WikiData.SampleMemory;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.util.ArrayList;
import java.util.Collection;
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

  private CandidateHints() {}

  /** Reads the profile sample, embeddings and sample memories from the store, then computes the hints. */
  public static Result load(MemoryStore store, String profileId, List<Subject> candidates, TemporalSnapshot s) {
    List<String> sampleIds = store.readWiki(w -> w.profileSampleIds(profileId, s, PROFILE_SAMPLE));
    Set<String> wanted = new LinkedHashSet<>(sampleIds);
    Set<String> candidateIds = new LinkedHashSet<>();
    for (Subject c : candidates) candidateIds.addAll(firstIds(c));
    wanted.addAll(candidateIds);
    Map<String, float[]> embeddings = store.embeddingsFor(profileId, wanted);
    // Which memories become samples depends on their creation times, so every considered memory is read.
    Map<String, SampleMemory> memories = store.readWiki(w -> w.sampleMemories(profileId, candidateIds));
    return compute(candidates, embeddings, sampleIds, memories);
  }

  /** Pure and deterministic: iteration is sorted and every tie is broken by id. */
  static Result compute(
      List<Subject> candidates,
      Map<String, float[]> embeddings,
      List<String> profileSampleIds,
      Map<String, SampleMemory> memories) {
    double[] mu = mean(profileSampleIds.stream().sorted().map(embeddings::get).map(CandidateHints::normalise).toList());
    List<Subject> ordered = candidates.stream().sorted(Comparator.comparing(Subject::id)).toList();

    Map<String, double[]> centroids = new TreeMap<>();
    Map<String, double[]> means = new HashMap<>();
    Map<String, Map<String, double[]>> vectors = new HashMap<>();
    for (Subject c : ordered) {
      Map<String, double[]> own = new TreeMap<>();
      for (String id : firstIds(c)) {
        double[] v = normalise(embeddings.get(id));
        if (v != null) own.put(id, v);
      }
      vectors.put(c.id(), own);
      if (own.size() < MIN_VECTORS) continue;
      double[] m = mean(new ArrayList<>(own.values()));
      means.put(c.id(), m);
      double[] centred = normalise(subtract(m, mu));
      if (centred != null) centroids.put(c.id(), centred);
    }

    Map<String, Hint> hints = new TreeMap<>();
    for (Subject c : ordered) {
      List<Neighbour> neighbours = new ArrayList<>();
      double[] own = centroids.get(c.id());
      if (own != null) {
        for (Subject other : ordered) {
          double[] theirs = centroids.get(other.id());
          if (other.id().equals(c.id()) || theirs == null) continue;
          double cos = dot(own, theirs);
          if (cos >= NEIGHBOUR_THRESHOLD) {
            neighbours.add(new Neighbour(other.id(), other.title(), Math.round(cos * 100) / 100.0));
          }
        }
        neighbours.sort(Comparator.comparingDouble(Neighbour::similarity).reversed().thenComparing(Neighbour::id));
      }
      List<Neighbour> top = List.copyOf(neighbours.subList(0, Math.min(MAX_NEIGHBOURS, neighbours.size())));
      hints.put(c.id(), new Hint(c.id(), top, samples(c, own != null ? means.get(c.id()) : null,
          vectors.get(c.id()), memories)));
    }
    Map<String, float[]> out = new TreeMap<>();
    centroids.forEach((id, v) -> out.put(id, toFloats(v)));
    return new Result(hints, out);
  }

  private static List<Sample> samples(
      Subject c, double[] uncentredMean, Map<String, double[]> vectors, Map<String, SampleMemory> memories) {
    Comparator<SampleMemory> newest =
        Comparator.comparing(SampleMemory::createdAt, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(SampleMemory::id).reversed();
    List<SampleMemory> chosen = new ArrayList<>();
    if (uncentredMean != null) {
      double[] target = normalise(uncentredMean);
      List<SampleMemory> byCloseness = firstIds(c).stream()
          .filter(id -> vectors.containsKey(id) && memories.containsKey(id))
          .map(memories::get)
          .sorted(Comparator.comparingDouble((SampleMemory m) -> dot(target, vectors.get(m.id()))).reversed()
              .thenComparing(SampleMemory::id))
          .toList();
      chosen.addAll(byCloseness.subList(0, Math.min(CLOSEST_SAMPLES, byCloseness.size())));
    }
    List<SampleMemory> recent = firstIds(c).stream()
        .map(memories::get)
        .filter(m -> m != null && !chosen.contains(m))
        .sorted(newest)
        .toList();
    for (SampleMemory m : recent) {
      if (chosen.size() >= TOTAL_SAMPLES) break;
      chosen.add(m);
    }
    return chosen.stream()
        .map(m -> new Sample(StringKit.truncate(m.content().strip(), SAMPLE_CHARS), m.source()))
        .toList();
  }

  private static List<String> firstIds(Subject c) {
    return c.memoryIds().stream().sorted().limit(MEMORIES_PER_CANDIDATE).toList();
  }

  private static double[] normalise(float[] v) {
    if (v == null) return null;
    double[] d = new double[v.length];
    for (int i = 0; i < v.length; i++) d[i] = v[i];
    return normalise(d);
  }

  private static double[] normalise(double[] v) {
    if (v == null) return null;
    double norm = Math.sqrt(dot(v, v));
    if (!(norm > 1e-12)) return null;
    double[] out = new double[v.length];
    for (int i = 0; i < v.length; i++) out[i] = v[i] / norm;
    return out;
  }

  /** Mean of the non-null vectors; a zero vector of the right width, or empty, when there are none. */
  private static double[] mean(Collection<double[]> vectors) {
    List<double[]> present = vectors.stream().filter(v -> v != null).toList();
    if (present.isEmpty()) return new double[0];
    double[] sum = new double[present.get(0).length];
    for (double[] v : present) for (int i = 0; i < sum.length; i++) sum[i] += v[i];
    for (int i = 0; i < sum.length; i++) sum[i] /= present.size();
    return sum;
  }

  private static double[] subtract(double[] a, double[] mu) {
    double[] out = a.clone();
    if (mu.length == a.length) for (int i = 0; i < out.length; i++) out[i] -= mu[i];
    return out;
  }

  private static double dot(double[] a, double[] b) {
    double sum = 0;
    for (int i = 0; i < Math.min(a.length, b.length); i++) sum += a[i] * b[i];
    return sum;
  }

  private static float[] toFloats(double[] v) {
    float[] out = new float[v.length];
    for (int i = 0; i < v.length; i++) out[i] = (float) v[i];
    return out;
  }
}
