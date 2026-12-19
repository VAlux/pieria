package dev.alvo.pieria.wiki;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.alvo.pieria.wiki.WikiData.Decision;
import dev.alvo.pieria.wiki.WikiData.Kind;
import dev.alvo.pieria.wiki.WikiData.State;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class CurationTests {

  private static Subject subject(String id, double prior, List<String> memories) {
    return subject(id, prior, memories, List.of(), State.PAGE, null);
  }

  private static Subject subject(
      String id, double prior, List<String> memories, List<String> aliases, State state, String parent) {
    Set<String> ids = new TreeSet<>(memories);
    return new Subject(id, Kind.ENTITY, "Title " + id, "Title " + id, aliases, "tool", List.of("e-" + id),
        List.of("c-" + id), List.of("s-" + id), ids, ids.size(), prior, 2, 1.5, state, parent,
        SubjectResolver.signature(ids, List.of("s-" + id)));
  }

  private static Decision decision(String id, String action, String title, String into) {
    return new Decision(id, action, title, into, "r", 1, "h", null, null);
  }

  private static Map<String, Decision> decisions(Decision... all) {
    Map<String, Decision> map = new HashMap<>();
    for (Decision d : all) {
      map.put(d.subjectId(), d);
    }
    return map;
  }

  private static Subject find(List<Subject> out, String id) {
    return out.stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
  }

  @Test
  void aTopicBecomesAPageWithItsDecidedTitle() {
    List<Subject> out = Curation.apply(List.of(subject("a", 3, List.of("m1", "m2"))), Set.of("a"),
        decisions(decision("a", "topic", "Nice name", null)));
    assertEquals(State.PAGE, find(out, "a").state());
    assertEquals("Nice name", find(out, "a").title());
    assertEquals(2, find(out, "a").support());
  }

  @Test
  void aRenamedTopicKeepsItsRawNameAsAnAlias() {
    List<Subject> out = Curation.apply(List.of(subject("a", 3, List.of("m1"), List.of("aa"), State.PAGE, null)),
        Set.of("a"), decisions(decision("a", "topic", "Nice name", null)));
    Subject page = find(out, "a");
    assertEquals("Nice name", page.title());
    assertEquals("Title a", page.name());
    assertEquals(List.of("aa", "Title a"), page.aliases());
  }

  @Test
  void aTopicWhoseDecidedTitleOnlyChangesCaseGainsNoAlias() {
    List<Subject> out = Curation.apply(List.of(subject("a", 3, List.of("m1"))), Set.of("a"),
        decisions(decision("a", "topic", "TITLE A", null)));
    assertEquals(List.of(), find(out, "a").aliases());
  }

  @Test
  void aRenamedChildKeepsItsRawNameAsAGlossaryAlias() {
    Subject parent = subject("p", 5, List.of("m1"));
    Subject child = subject("c", 1, List.of("m2"), List.of("cc"), State.PAGE, null);
    List<Subject> out = Curation.apply(List.of(parent, child), Set.of("p", "c"),
        decisions(decision("p", "topic", null, null), decision("c", "child", "Kid", "p")));
    Subject c = find(out, "c");
    assertEquals("Kid", c.title());
    assertEquals("Title c", c.name());
    assertEquals(List.of("cc", "Title c"), c.aliases());
  }

  @Test
  void aChildKeepingItsOwnTitleGainsNoAlias() {
    Subject parent = subject("p", 5, List.of("m1"));
    Subject child = subject("c", 1, List.of("m2"), List.of("cc"), State.PAGE, null);
    List<Subject> out = Curation.apply(List.of(parent, child), Set.of("p", "c"),
        decisions(decision("p", "topic", null, null), decision("c", "child", null, "p")));
    assertEquals(List.of("cc"), find(out, "c").aliases());
  }

  @Test
  void aMergeAddsMemoriesAndAliasesToItsTargetAndHidesItself() {
    Subject target = subject("bash", 5, List.of("m1", "m2"), List.of("sh"), State.PAGE, null);
    Subject other = subject("x", 1, List.of("m2", "m3"), List.of("xx", "Title bash"), State.PAGE, null);
    List<Subject> out = Curation.apply(List.of(target, other), Set.of("bash", "x"),
        decisions(decision("bash", "topic", null, null), decision("x", "merge", null, "bash")));
    Subject page = find(out, "bash");
    Subject merged = find(out, "x");
    assertEquals(State.HIDDEN, merged.state());
    assertNull(merged.parentId());
    assertEquals(Set.of("m1", "m2", "m3"), page.memoryIds());
    assertEquals(3, page.support());
    assertEquals(List.of("c-bash", "c-x"), page.clusterIds());
    assertEquals(List.of("s-bash", "s-x"), page.synthesisIds());
    assertTrue(page.aliases().containsAll(List.of("sh", "xx", "Title x")));
    assertTrue(!page.aliases().contains("Title bash"));
    assertEquals(SubjectResolver.signature(page.memoryIds(), page.synthesisIds()), page.signature());
  }

  @Test
  void aChildBecomesGlossaryUnderItsParentAndAddsItsMemories() {
    Subject parent = subject("p", 5, List.of("m1"));
    Subject child = subject("c", 1, List.of("m2"));
    List<Subject> out = Curation.apply(List.of(parent, child), Set.of("p", "c"),
        decisions(decision("p", "topic", null, null), decision("c", "child", "Kid", "p")));
    Subject c = find(out, "c");
    assertEquals(State.GLOSSARY, c.state());
    assertEquals("p", c.parentId());
    assertEquals("Kid", c.title());
    assertEquals(Set.of("m1", "m2"), find(out, "p").memoryIds());
    assertNotEquals(parent.signature(), find(out, "p").signature());
  }

  @Test
  void aChainEndingInADropHidesEveryCandidateOnIt() {
    List<Subject> out = Curation.apply(
        List.of(subject("bash", 5, List.of("m1")), subject("x", 1, List.of("m2"))),
        Set.of("bash", "x"),
        decisions(decision("bash", "drop", null, null), decision("x", "merge", null, "bash")));
    assertEquals(State.HIDDEN, find(out, "bash").state());
    assertEquals(State.HIDDEN, find(out, "x").state());
    assertTrue(out.stream().noneMatch(s -> s.state() == State.PAGE));
  }

  @Test
  void aChainEndingInAnUndecidedCandidateHidesItForNow() {
    List<Subject> out = Curation.apply(
        List.of(subject("u", 5, List.of("m1")), subject("x", 1, List.of("m2"))),
        Set.of("u", "x"),
        decisions(decision("x", "child", null, "u")));
    assertEquals(State.HIDDEN, find(out, "x").state());
    assertEquals(State.HIDDEN, find(out, "u").state());
  }

  @Test
  void anIntoOutsideTheCandidatesLeavesTheCandidateUndecidedAndHidden() {
    List<Subject> out = Curation.apply(
        List.of(subject("t", 5, List.of("m1")), subject("x", 1, List.of("m2")), subject("n", 0.1, List.of("m3"))),
        Set.of("t", "x"),
        decisions(decision("t", "topic", null, null), decision("x", "merge", null, "n")));
    assertEquals(State.HIDDEN, find(out, "x").state());
    assertNull(find(out, "x").parentId());
    assertEquals(Set.of("m1"), find(out, "t").memoryIds());
  }

  @Test
  void aMergeIntoAChildOfATopicJoinsTheTopicAndTheChildIsItsGlossary() {
    Subject topic = subject("t", 9, List.of("m1"), List.of("tt"), State.PAGE, null);
    Subject child = subject("c", 5, List.of("m2"));
    Subject merged = subject("x", 1, List.of("m3"), List.of("xx"), State.PAGE, null);
    List<Subject> out = Curation.apply(List.of(topic, child, merged), Set.of("t", "c", "x"),
        decisions(decision("t", "topic", null, null), decision("c", "child", null, "t"),
            decision("x", "merge", null, "c")));
    Subject page = find(out, "t");
    assertEquals(State.PAGE, page.state());
    assertEquals(Set.of("m1", "m2", "m3"), page.memoryIds());
    assertTrue(page.aliases().containsAll(List.of("tt", "xx", "Title x")));
    assertEquals(State.GLOSSARY, find(out, "c").state());
    assertEquals("t", find(out, "c").parentId());
    assertEquals(State.HIDDEN, find(out, "x").state());
  }

  @Test
  void aLoopPromotesItsHighestPriorCandidate() {
    Subject a = subject("a", 1, List.of("m1"));
    Subject b = subject("b", 9, List.of("m2"));
    Subject c = subject("c", 2, List.of("m3"));
    List<Subject> out = Curation.apply(List.of(a, b, c), Set.of("a", "b", "c"),
        decisions(decision("a", "merge", null, "b"), decision("b", "merge", "Ignored", "c"),
            decision("c", "child", null, "a")));
    Subject page = find(out, "b");
    assertEquals(State.PAGE, page.state());
    assertEquals("Title b", page.title());
    assertEquals(State.HIDDEN, find(out, "a").state());
    assertEquals(State.GLOSSARY, find(out, "c").state());
    assertEquals("b", find(out, "c").parentId());
    assertEquals(Set.of("m1", "m2", "m3"), page.memoryIds());
  }

  @Test
  void entityIdsStayRaw() {
    List<Subject> out = Curation.apply(
        List.of(subject("t", 5, List.of("m1")), subject("x", 1, List.of("m2"))), Set.of("t", "x"),
        decisions(decision("t", "topic", null, null), decision("x", "merge", null, "t")));
    assertEquals(List.of("e-t"), find(out, "t").entityIds());
    assertEquals(List.of("e-x"), find(out, "x").entityIds());
    assertEquals(5, find(out, "t").prior());
    assertEquals(2, find(out, "t").places());
  }

  @Test
  void nonCandidatesFollowTheHalfShareParentRule() {
    Subject page1 = subject("p1", 5, List.of("m1", "m2", "m3", "m4"));
    Subject page2 = subject("p2", 4, List.of("m5", "m6"));
    Subject inside = subject("n1", 1, List.of("m1", "m2", "z1"), List.of(), State.GLOSSARY, "old");
    Subject elsewhere = subject("n2", 1, List.of("m1", "z2", "z3"), List.of(), State.PAGE, null);
    List<Subject> out = Curation.apply(List.of(page1, page2, inside, elsewhere), Set.of("p1", "p2"),
        decisions(decision("p1", "topic", null, null), decision("p2", "topic", null, null)));
    assertEquals(State.GLOSSARY, find(out, "n1").state());
    assertEquals("p1", find(out, "n1").parentId());
    assertEquals(State.HIDDEN, find(out, "n2").state());
    assertNull(find(out, "n2").parentId());
    assertEquals(4, find(out, "p1").memoryIds().size());
  }

  @Test
  void outputIsOrderedByPriorThenId() {
    List<Subject> out = Curation.apply(
        List.of(subject("b", 1, List.of("m1")), subject("a", 1, List.of("m2")), subject("c", 7, List.of("m3"))),
        Set.of("a", "b", "c"),
        decisions(decision("a", "topic", null, null), decision("b", "topic", null, null),
            decision("c", "topic", null, null)));
    assertEquals(List.of("c", "a", "b"), out.stream().map(Subject::id).toList());
  }

  @Test
  void budgetIsSqrtOfEligibleMemoriesClamped() {
    assertEquals(10, limitFor(100, 80));
    assertEquals(32, limitFor(1000, 80));
    assertEquals(80, limitFor(27000, 80));
    assertEquals(8, limitFor(20, 80));
  }

  /** The number of pages kept out of 100 candidates. */
  private static long limitFor(int eligible, int maxPages) {
    List<Subject> pages = new ArrayList<>();
    for (int i = 0; i < 100; i++) {
      pages.add(subject(String.format("p%03d", i), 100 - i, List.of("m" + i)));
    }
    return Curation.budget(pages, eligible, maxPages, Map.of()).stream()
        .filter(s -> s.state() == State.PAGE).count();
  }

  @Test
  void overBudgetPagesBecomeGlossaryUnderTheNearestPageWithoutMemories() {
    List<Subject> pages = new ArrayList<>();
    Map<String, float[]> centroids = new HashMap<>();
    for (int i = 0; i < 8; i++) {
      String id = "k" + i;
      pages.add(subject(id, 100 - i, List.of("m" + i)));
      centroids.put(id, new float[] {1, 0, 0});
    }
    centroids.put("k3", new float[] {0, 1, 0});
    pages.add(subject("over", 1, List.of("o1")));
    pages.add(subject("kid", 0.5, List.of("o2"), List.of(), State.GLOSSARY, "over"));
    centroids.put("over", new float[] {0, 1, 0.1f});
    List<Subject> out = Curation.budget(pages, 20, 80, centroids);
    Subject over = find(out, "over");
    assertEquals(State.GLOSSARY, over.state());
    assertEquals("k3", over.parentId());
    assertEquals("k3", find(out, "kid").parentId());
    assertEquals(State.GLOSSARY, find(out, "kid").state());
    assertEquals(1, find(out, "k3").memoryIds().size());
    assertEquals(pages.get(3).signature(), find(out, "k3").signature());
    assertEquals(State.PAGE, find(out, "k0").state());
  }

  @Test
  void overBudgetPagesWithNoNearPageAreHiddenWithTheirChildren() {
    List<Subject> pages = new ArrayList<>();
    Map<String, float[]> centroids = new HashMap<>();
    for (int i = 0; i < 8; i++) {
      pages.add(subject("k" + i, 100 - i, List.of("m" + i)));
      centroids.put("k" + i, new float[] {1, 0, 0});
    }
    pages.add(subject("over", 1, List.of("o1")));
    pages.add(subject("kid", 0.5, List.of("o2"), List.of(), State.GLOSSARY, "over"));
    centroids.put("over", new float[] {0, 1, 0});
    List<Subject> out = Curation.budget(pages, 20, 80, centroids);
    assertEquals(State.HIDDEN, find(out, "over").state());
    assertNull(find(out, "over").parentId());
    assertEquals(State.HIDDEN, find(out, "kid").state());
    assertNull(find(out, "kid").parentId());
  }
}
