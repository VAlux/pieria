package dev.alvo.pieria.wiki;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.alvo.pieria.wiki.WikiData.ClusterStat;
import dev.alvo.pieria.wiki.WikiData.EntityStat;
import dev.alvo.pieria.wiki.WikiData.Kind;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SubjectResolverTests {

  private static final String PROFILE = "p";

  private static EntityStat stat(String id, String name, String type, String... mems) {
    return new EntityStat(id, name, type, new LinkedHashSet<>(List.of(mems)));
  }

  private static Set<String> range(int from, int to) {
    Set<String> out = new LinkedHashSet<>();
    for (int i = from; i <= to; i++) {
      out.add("m" + i);
    }
    return out;
  }

  private static EntityStat stat(String id, String name, int from, int to) {
    return new EntityStat(id, name, "concept", range(from, to));
  }

  private static List<Subject> resolve(List<EntityStat> e, List<ClusterStat> c) {
    return SubjectResolver.resolve(PROFILE, e, c, List.of(), Map.of(), 0, 5, 10);
  }

  private static Subject byTitle(List<Subject> all, String title) {
    return all.stream().filter(s -> s.title().equals(title)).findFirst().orElseThrow();
  }

  @Test
  void aliasesWithOverlappingTokensAndMemoriesMerge() {
    List<Subject> out =
        resolve(
            List.of(
                stat("e1", "ukrainian administrative regions", 1, 6),
                stat("e2", "ukrainian administrative divisions", 2, 7)),
            List.of());
    assertEquals(1, out.size());
    Subject s = out.get(0);
    assertEquals(State.PAGE, s.state());
    assertEquals(7, s.support());
    assertEquals("Ukrainian Administrative Regions", s.title());
    assertTrue(s.aliases().contains("ukrainian administrative divisions"));
    assertEquals(List.of("e1", "e2"), s.entityIds());
  }

  @Test
  void narrowerSubjectFoldsIntoBroaderAsGlossary() {
    List<Subject> out =
        resolve(
            List.of(stat("e1", "ukraine", 1, 8), stat("e2", "regions in ukraine", 1, 2)), List.of());
    Subject ukraine = byTitle(out, "Ukraine");
    Subject narrow = byTitle(out, "Regions In Ukraine");
    assertEquals(State.PAGE, ukraine.state());
    assertEquals(State.GLOSSARY, narrow.state());
    assertEquals(ukraine.id(), narrow.parentId());
  }

  @Test
  void genericAndFlagEntitiesNeverBecomeSubjects() {
    List<Subject> out =
        resolve(
            List.of(
                stat("e1", "path", 1, 9),
                stat("e2", "--seq-length", 1, 9),
                stat("e3", "pytorch", 1, 9)),
            List.of());
    assertEquals(1, out.size());
    assertEquals("Pytorch", out.get(0).title());
  }

  @Test
  void belowSupportWithoutParentIsHidden() {
    List<Subject> out =
        resolve(
            List.of(stat("e1", "ukraine", 1, 8), stat("e2", "pytorch", "concept", "m19")), List.of());
    Subject s = byTitle(out, "Pytorch");
    assertEquals(State.HIDDEN, s.state());
    assertNull(s.parentId());
  }

  @Test
  void codeNeedsTwiceTheSupportToBecomeAPage() {
    List<EntityStat> six = List.of(stat("e1", "app/src/Tensor.java", 1, 6));
    List<EntityStat> ten = List.of(stat("e1", "app/src/Tensor.java", 1, 10));
    Subject a = resolve(six, List.of()).get(0);
    assertEquals(Kind.CODE, a.kind());
    assertNotEquals(State.PAGE, a.state());
    assertEquals("app/src/Tensor.java", a.title());
    assertEquals(State.PAGE, resolve(ten, List.of()).get(0).state());
  }

  @Test
  void clusterMostlyInsideASubjectAttaches() {
    ClusterStat c = new ClusterStat("c1", "Region work", "syn1", range(1, 5));
    List<Subject> out = resolve(List.of(stat("e1", "ukraine", 1, 8)), List.of(c));
    assertEquals(1, out.size());
    Subject s = out.get(0);
    assertEquals(List.of("c1"), s.clusterIds());
    assertEquals(List.of("syn1"), s.synthesisIds());
    assertTrue(out.stream().noneMatch(x -> x.kind() == Kind.CLUSTER));
  }

  @Test
  void separateClusterBecomesItsOwnSubject() {
    ClusterStat c = new ClusterStat("c1", "Training pipeline", "syn1", range(10, 15));
    List<Subject> out = resolve(List.of(stat("e1", "ukraine", 1, 8)), List.of(c));
    Subject s = byTitle(out, "Training pipeline");
    assertEquals(Kind.CLUSTER, s.kind());
    assertEquals(State.PAGE, s.state());
    assertEquals(List.of("c1"), s.clusterIds());
  }

  @Test
  void pageCapKeepsMostCentral() {
    List<Subject> out =
        SubjectResolver.resolve(
            PROFILE,
            List.of(
                stat("e1", "alpha", 1, 10),
                stat("e2", "beta", 4, 12),
                stat("e3", "gamma", 15, 20)),
            List.of(),
            List.of(),
            Map.of(),
            0,
            5,
            2);
    assertEquals(2, out.stream().filter(s -> s.state() == State.PAGE).count());
    assertNotEquals(State.PAGE, byTitle(out, "Gamma").state());
  }

  @Test
  void existingIdIsKeptWhenTheCanonicalEntityChanges() {
    Subject prev = resolve(List.of(stat("e1", "ukrainian regions", 1, 6)), List.of()).get(0);
    Subject old =
        new Subject(
            "S1", Kind.ENTITY, prev.title(), List.of(), "concept", List.of("e1"), List.of(),
            List.of(), prev.memoryIds(), prev.support(), 0, 1, 0.0, State.PAGE, null, "x");
    List<Subject> out =
        SubjectResolver.resolve(
            PROFILE,
            List.of(
                stat("e1", "ukrainian regions", 1, 6), stat("e2", "ukrainian region", 1, 9)),
            List.of(),
            List.of(old),
            Map.of(),
            0,
            5,
            10);
    assertEquals(1, out.size());
    assertEquals("S1", out.get(0).id());
    assertEquals("e2", out.get(0).entityIds().get(1));
  }

  @Test
  void signatureChangesOnlyWhenMembersOrSynthesesChange() {
    List<EntityStat> base = List.of(stat("e1", "ukraine", 1, 8));
    String a = resolve(base, List.of()).get(0).signature();
    assertEquals(a, resolve(base, List.of()).get(0).signature());
    String b = resolve(List.of(stat("e1", "ukraine", 1, 9)), List.of()).get(0).signature();
    assertNotEquals(a, b);
    ClusterStat c = new ClusterStat("c1", "t", "syn1", range(1, 5));
    ClusterStat c2 = new ClusterStat("c1", "t", "syn2", range(1, 5));
    assertNotEquals(
        resolve(base, List.of(c)).get(0).signature(), resolve(base, List.of(c2)).get(0).signature());
  }

  @Test
  void resolutionIsDeterministic() {
    List<EntityStat> e =
        List.of(
            stat("e1", "ukrainian administrative regions", 1, 6),
            stat("e2", "ukrainian administrative divisions", 2, 7),
            stat("e3", "ukraine", 1, 8),
            stat("e4", "regions in ukraine", 1, 2),
            stat("e5", "app/src/Tensor.java", 1, 12),
            stat("e6", "pytorch", "concept", "m19"));
    List<ClusterStat> c =
        List.of(
            new ClusterStat("c1", "Training pipeline", "s1", range(10, 15)),
            new ClusterStat("c2", "Region work", "s2", range(1, 5)));
    List<Subject> expected = resolve(e, c);
    assertFalse(expected.isEmpty());
    for (int seed = 0; seed < 5; seed++) {
      List<EntityStat> se = new ArrayList<>(e);
      List<ClusterStat> sc = new ArrayList<>(c);
      Collections.shuffle(se, new Random(seed));
      Collections.shuffle(sc, new Random(seed));
      assertEquals(expected, resolve(se, sc));
    }
  }

  private static Subject previousSubject(String id, List<String> entityIds, Set<String> mems) {
    return new Subject(
        id, Kind.ENTITY, "Old", List.of(), "concept", entityIds, List.of(), List.of(), mems,
        mems.size(), 0, 1, 0.0, State.PAGE, null, "x");
  }

  private static void assertUniqueIds(List<Subject> out) {
    assertEquals(out.size(), out.stream().map(Subject::id).distinct().count());
  }

  @Test
  void splitSubjectKeepsUniqueIds() {
    String defaultE1 = dev.alvo.pieria.tools.Hash.hash128(PROFILE, "subject", "e1");
    Subject old = previousSubject(defaultE1, List.of("e1", "e2"), range(1, 12));
    List<Subject> out =
        SubjectResolver.resolve(
            PROFILE,
            List.of(stat("e1", "alpha", 1, 6), stat("e2", "beta", 20, 28)),
            List.of(),
            List.of(old),
            Map.of(),
            0,
            5,
            10);
    assertEquals(2, out.size());
    assertUniqueIds(out);
    assertEquals(defaultE1, byTitle(out, "Beta").id());
    assertNotEquals(defaultE1, byTitle(out, "Alpha").id());
  }

  @Test
  void twoGroupsCompetingForOnePreviousIdGetDistinctIds() {
    Subject old = previousSubject("S1", List.of("e1", "e2"), range(1, 12));
    List<Subject> out =
        SubjectResolver.resolve(
            PROFILE,
            List.of(stat("e1", "alpha", 1, 6), stat("e2", "beta", 20, 28)),
            List.of(),
            List.of(old),
            Map.of(),
            0,
            5,
            10);
    assertUniqueIds(out);
    assertEquals("S1", byTitle(out, "Beta").id());
    assertNotEquals("S1", byTitle(out, "Alpha").id());
  }

  private static List<Subject> resolveWith(
      List<EntityStat> e, Map<String, String> sessions, int eligible) {
    return SubjectResolver.resolve(PROFILE, e, List.of(), List.of(), sessions, eligible, 5, 10);
  }

  @Test
  void entitiesWithEqualCompactKeysMergeIntoOneSubject() {
    List<Subject> out =
        resolve(
            List.of(
                stat("e1", "document-readers", 1, 6),
                stat("e2", "DocumentReaders", 20, 26),
                stat("e3", "document readers", 40, 46)),
            List.of());
    assertEquals(1, out.size());
    assertEquals(List.of("e1", "e2", "e3"), out.get(0).entityIds());
    assertEquals(20, out.get(0).support());
  }

  @Test
  void priorIsSupportTimesLogOnePlusPlaces() {
    Map<String, String> sessions = new java.util.HashMap<>();
    for (int i = 1; i <= 6; i++) {
      sessions.put("m" + i, i <= 3 ? "s1" : "s2");
    }
    Subject s = resolveWith(List.of(stat("e1", "alpha", 1, 6)), sessions, 100).get(0);
    assertEquals(2, s.places());
    assertEquals(6 * Math.log(3), s.prior(), 1e-9);
  }

  @Test
  void memoriesWithoutASessionCountAsTheirOwnPlace() {
    Subject s = resolveWith(List.of(stat("e1", "alpha", 1, 4)), Map.of(), 100).get(0);
    assertEquals(4, s.places());
    assertEquals(4 * Math.log(5), s.prior(), 1e-9);
  }

  @Test
  void shareIsAPercentageOfEligibleMemories() {
    Subject s = resolveWith(List.of(stat("e1", "alpha", 1, 22)), Map.of(), 100).get(0);
    assertEquals(22.0, s.share(), 0.0);
    assertEquals(600.0, resolveWith(List.of(stat("e1", "alpha", 1, 6)), Map.of(), 0).get(0).share(), 0.0);
  }

  @Test
  void subjectsAreOrderedByPriorThenId() {
    List<Subject> out =
        resolveWith(
            List.of(
                stat("e1", "alpha", 1, 6), stat("e2", "beta", 10, 25), stat("e3", "gamma", 30, 35)),
            Map.of(),
            100);
    assertEquals("Beta", out.get(0).title());
    assertTrue(out.get(0).prior() > out.get(1).prior());
    assertTrue(out.get(1).prior() == out.get(2).prior());
    assertTrue(out.get(1).id().compareTo(out.get(2).id()) < 0);
  }
}
