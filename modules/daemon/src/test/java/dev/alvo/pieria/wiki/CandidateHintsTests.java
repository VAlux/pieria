package dev.alvo.pieria.wiki;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.alvo.pieria.wiki.WikiData.Hint;
import dev.alvo.pieria.wiki.WikiData.Kind;
import dev.alvo.pieria.wiki.WikiData.SampleMemory;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CandidateHintsTests {

  private static final Instant T0 = Instant.parse("2026-01-01T00:00:00Z");

  /** Profile samples spread over the three axes, so the profile mean is (1,1,1)/3 and each axis is off it. */
  private final List<String> sampleIds = List.of("s1", "s2", "s3");
  private final Map<String, float[]> embeddings = new HashMap<>();
  private final Map<String, SampleMemory> memories = new HashMap<>();

  CandidateHintsTests() {
    embeddings.put("s1", v(1, 0, 0));
    embeddings.put("s2", v(0, 1, 0));
    embeddings.put("s3", v(0, 0, 1));
  }

  private static float[] v(double x, double y, double z) {
    return new float[] {(float) x, (float) y, (float) z};
  }

  private static Subject subject(String id, Set<String> ids) {
    return new Subject(id, Kind.ENTITY, "Title " + id, "Title " + id, List.of(), null, List.of(), List.of(), List.of(),
        ids, ids.size(), 0, 1, 0, State.PAGE, null, "sig");
  }

  /** Adds {@code n} memories named {@code prefix1..n} with the given vector; returns their ids. */
  private Set<String> add(String prefix, int n, float[] vector, int dayOffset) {
    Set<String> ids = new LinkedHashSet<>();
    for (int i = 1; i <= n; i++) {
      String id = prefix + i;
      embeddings.put(id, vector);
      memories.put(id, new SampleMemory(id, "content " + id, T0.plusSeconds(86400L * (dayOffset + i)), null));
      ids.add(id);
    }
    return ids;
  }

  private CandidateHints.Result run(List<Subject> candidates) {
    return CandidateHints.compute(candidates, embeddings, sampleIds, memories);
  }

  @Test
  void neighboursAreCentredCosineAtOrAboveThreshold() {
    Subject a = subject("a", add("a", 3, v(1, 0, 0), 0));
    Subject b = subject("b", add("b", 3, v(0.9, 0.1, 0), 0));
    Subject c = subject("c", add("c", 3, v(0, 1, 1), 0));
    CandidateHints.Result r = run(List.of(a, b, c));
    assertEquals(List.of("b"), r.hints().get("a").neighbours().stream().map(n -> n.id()).toList());
    assertEquals("Title b", r.hints().get("a").neighbours().get(0).title());
    assertTrue(r.hints().get("c").neighbours().isEmpty());
    assertEquals(Set.of("a", "b", "c"), r.centroids().keySet());
    double sim = r.hints().get("a").neighbours().get(0).similarity();
    assertEquals(Math.round(sim * 100) / 100.0, sim, 0.0);
  }

  @Test
  void atMostFiveNeighboursOrderedBySimilarityThenId() {
    List<Subject> all = new ArrayList<>();
    all.add(subject("base", add("base", 3, v(1, 0, 0), 0)));
    // seven identical-direction neighbours: equal similarity, so ids decide
    for (String id : List.of("n7", "n3", "n1", "n6", "n2", "n5", "n4")) {
      all.add(subject(id, add(id + "_", 3, v(1, 0, 0), 0)));
    }
    List<String> got = run(all).hints().get("base").neighbours().stream().map(n -> n.id()).toList();
    assertEquals(List.of("n1", "n2", "n3", "n4", "n5"), got);
  }

  @Test
  void samplesAreTwoClosestThenMostRecent() {
    Set<String> ids = new LinkedHashSet<>();
    ids.addAll(add("close", 4, v(1, 0, 0), 0));   // the candidate's mean points here; oldest
    ids.addAll(add("far", 1, v(0, 1, 1), 10));    // off the mean but the newest
    Subject a = subject("a", ids);
    List<String> samples = run(List.of(a)).hints().get("a").samples().stream().map(s -> s.content()).toList();
    // the 2 closest to the uncentred mean, then the most recent of the rest
    assertEquals(3, samples.size());
    assertEquals(2, samples.stream().filter(s -> s.startsWith("content close")).count());
    assertEquals("content far1", samples.get(2));
  }

  @Test
  void aCandidateWithFewerThanThreeEmbeddingsGetsRecentSamplesAndNoNeighbours() {
    Subject a = subject("a", add("a", 3, v(1, 0, 0), 0));
    Set<String> small = add("x", 2, v(1, 0, 0), 20);
    small.add("x3"); // no embedding for x3, but it is the newest memory
    memories.put("x3", new SampleMemory("x3", "content x3", T0.plusSeconds(86400L * 99), null));
    Subject b = subject("b", small);
    CandidateHints.Result r = run(List.of(a, b));
    assertTrue(r.hints().get("b").neighbours().isEmpty());
    assertTrue(!r.centroids().containsKey("b"));
    assertEquals(List.of("content x3", "content x2", "content x1"),
        r.hints().get("b").samples().stream().map(s -> s.content()).toList());
    // and a candidate with a centroid never lists it as a neighbour
    assertTrue(r.hints().get("a").neighbours().isEmpty());
  }

  @Test
  void samplesAreCutTo240CharactersAndKeepTheirSource() {
    Set<String> ids = add("a", 3, v(1, 0, 0), 0);
    memories.put("a1", new SampleMemory("a1", "  " + "z".repeat(500) + "  ", T0.plusSeconds(1), "untrusted · jira · ACME-1"));
    memories.put("a2", new SampleMemory("a2", "short", T0.plusSeconds(2), null));
    memories.put("a3", new SampleMemory("a3", "short", T0.plusSeconds(3), null));
    Hint h = run(List.of(subject("a", ids))).hints().get("a");
    WikiData.Sample outside = h.samples().stream().filter(s -> s.content().startsWith("z")).findFirst().orElseThrow();
    assertEquals(240, outside.content().length());
    assertEquals("untrusted · jira · ACME-1", outside.source());
    assertNull(h.samples().stream().filter(s -> s.content().equals("short")).findFirst().orElseThrow().source());
  }

  @Test
  void theResultIsDeterministic() {
    List<Subject> all = List.of(
        subject("a", add("a", 4, v(1, 0.1, 0), 0)),
        subject("b", add("b", 4, v(1, 0.2, 0), 0)),
        subject("c", add("c", 4, v(1, 0.3, 0), 0)));
    CandidateHints.Result first = run(all);
    CandidateHints.Result second = run(all);
    assertEquals(first.hints(), second.hints());
    assertEquals(first.centroids().keySet(), second.centroids().keySet());
  }

  /** A unit vector in the x-y plane whose cosine with (1,0,0) is {@code cos}. */
  private static float[] at(double cos) {
    return v(cos, Math.sqrt(1 - cos * cos), 0);
  }

  /** Makes the profile mean zero, so a candidate's centroid is just its own direction. */
  private void centreProfileMean() {
    embeddings.put("s1", v(1, 0, 0));
    embeddings.put("s2", v(-1, 0, 0));
    embeddings.put("s3", v(0, 1, 0));
    embeddings.put("s4", v(0, -1, 0));
  }

  @Test
  void neighboursWithDistinctSimilaritiesAreOrderedBestFirst() {
    centreProfileMean();
    List<Subject> all = List.of(
        subject("base", add("base", 3, v(1, 0, 0), 0)),
        subject("a-low", add("low", 3, at(0.5), 0)),
        subject("b-high", add("high", 3, at(0.9), 0)),
        subject("c-mid", add("mid", 3, at(0.7), 0)));
    CandidateHints.Result r = CandidateHints.compute(all, embeddings, List.of("s1", "s2", "s3", "s4"), memories);
    List<WikiData.Neighbour> got = r.hints().get("base").neighbours();
    assertEquals(List.of("b-high", "c-mid", "a-low"), got.stream().map(n -> n.id()).toList());
    assertEquals(List.of(0.9, 0.7, 0.5), got.stream().map(n -> n.similarity()).toList());
  }

  @Test
  void theThresholdIsAtPointThree() {
    centreProfileMean();
    List<Subject> all = List.of(
        subject("base", add("base", 3, v(1, 0, 0), 0)),
        subject("above", add("above", 3, at(0.31), 0)),
        subject("below", add("below", 3, at(0.29), 0)));
    CandidateHints.Result r = CandidateHints.compute(all, embeddings, List.of("s1", "s2", "s3", "s4"), memories);
    assertEquals(List.of("above"), r.hints().get("base").neighbours().stream().map(n -> n.id()).toList());
  }

  @Test
  void vectorsOfAnotherWidthAreIgnored() {
    embeddings.put("s4", new float[] {1, 0});            // profile sample of another width: not in the mean
    Subject a = subject("a", add("a", 3, v(1, 0, 0), 0));
    Subject b = subject("b", add("b", 3, v(0.9, 0.1, 0), 0));
    Set<String> twoGood = add("t", 2, v(1, 0, 0), 0);   // two good vectors plus one of another width
    embeddings.put("t3", new float[] {1, 0});
    memories.put("t3", new SampleMemory("t3", "content t3", T0, null));
    twoGood.add("t3");
    Subject t = subject("t", twoGood);
    Set<String> threeGood = add("u", 3, v(1, 0, 0), 0);
    embeddings.put("u4", new float[] {1, 0});
    threeGood.add("u4");
    Subject u = subject("u", threeGood);
    CandidateHints.Result r = CandidateHints.compute(List.of(a, b, t, u),
        embeddings, List.of("s1", "s2", "s3", "s4"), memories);
    assertEquals(List.of("b", "u"), r.hints().get("a").neighbours().stream().map(n -> n.id()).sorted().toList());
    assertTrue(!r.centroids().containsKey("t"));
    assertTrue(r.centroids().containsKey("u"));
  }

  @Test
  void anEmptyProfileSampleGivesNoCentroidsAndNoNeighboursButStillSamples() {
    Subject a = subject("a", add("a", 3, v(1, 0, 0), 0));
    Subject b = subject("b", add("b", 3, v(1, 0, 0), 0));
    CandidateHints.Result r = CandidateHints.compute(List.of(a, b), embeddings, List.of(), memories);
    assertTrue(r.centroids().isEmpty());
    assertTrue(r.hints().get("a").neighbours().isEmpty());
    assertEquals(3, r.hints().get("a").samples().size());
  }
}
