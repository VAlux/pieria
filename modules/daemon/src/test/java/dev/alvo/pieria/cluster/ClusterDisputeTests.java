package dev.alvo.pieria.cluster;

import dev.alvo.pieria.dispute.DisputeFixture;
import dev.alvo.pieria.domain.dispute.Dispute;
import dev.alvo.pieria.domain.memory.SourceFilter;
import dev.alvo.pieria.model.ModelGateway;
import dev.alvo.pieria.model.slots.ServedBy;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.usage.InferenceUsageSink;
import dev.alvo.pieria.retrieval.model.RecallCandidate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** A cluster's synthesis states the open disputes on its originals, and is never read once it states a wrong one. */
class ClusterDisputeTests {
  @TempDir Path temp;
  private DisputeFixture fx;
  private final List<ClusterModelInput> inputs = new ArrayList<>();
  private final List<List<String>> verified = new ArrayList<>();
  private List<String> members;
  private String cluster;

  @BeforeEach void setUp() {
    fx = new DisputeFixture(temp);
    members = Stream.of("Ships in May", "Uses SQLite", "Runs on a laptop").map(fx::own).toList();
    cluster = fx.store.writeClusters(c -> c.create(fx.profile, "Release", "release scope",
      members.stream().map(id -> new ClusterRepository.Member("memory", id)).toList(), "test")).id();
  }

  @AfterEach void tearDown() { fx.close(); }

  private ModelGateway model() {
    return new ModelGateway() {
      @Override public float[] embed(String text) { return new float[] {1, 0, 0}; }
      @Override public String synthesizeRecall(String query, List<RecallCandidate> candidates) { return ""; }
      @Override public boolean validateClusterGroup(String title, String scope, List<ClusterRepository.Evidence> originals) { return true; }
      @Override public boolean validateClusterClaim(String claim, List<ClusterRepository.Evidence> originals) {
        verified.add(originals.stream().map(ClusterRepository.Evidence::content).toList());
        return true;
      }
      @Override public boolean validateClusterCoverage(ClusterRepository.Evidence original, String claim) { return true; }
      @Override public ClusterModelInput.Draft synthesizeCluster(ClusterModelInput input) {
        inputs.add(input);
        InferenceUsageSink.current().recordServed(new ServedBy(Slot.BIG, SlotRole.PRIMARY, "fake", "fake-large"));
        var ids = input.evidence().stream().map(ClusterRepository.Evidence::memoryId).toList();
        return new ClusterModelInput.Draft("Text " + inputs.size(), List.of(new ClusterModelInput.DraftClaim("Claim " + inputs.size(), ids, ids)));
      }
    };
  }

  private void generate() { new ClusterGenerationService(fx.store, model()).generate("work", cluster, 1); }

  private void sleep() {
    fx.store.writeClusters(repo -> repo.startRun(fx.profile, "sleep"));
    new ClusterWorker(fx.store, new ClusterGenerationService(fx.store, model())).tick();
  }

  private String body() {
    var snapshot = fx.store.temporalSnapshot(null, null);
    return fx.store.readClusters(repo -> repo.synthesis(fx.profile, cluster, snapshot)).map(ClusterRepository.Synthesis::body).orElse(null);
  }

  private List<String> found(SourceFilter filter) {
    var snapshot = fx.store.temporalSnapshot(null, null);
    return fx.store.<List<String>>atSourceFilter(filter, () -> fx.store.atSnapshot(snapshot,
      () -> fx.store.searchMemoriesFts(fx.profile, "claim", 10).stream().map(dev.alvo.pieria.domain.memory.Memory::id).toList()));
  }

  private String fingerprint() { return fx.store.readClusters(repo -> repo.fingerprint(fx.profile, cluster)); }

  private String synthesisMemory() {
    return fx.jdbc.sql("SELECT memory_id FROM cluster_syntheses WHERE cluster_id=? ORDER BY recorded_sequence DESC LIMIT 1")
      .param(cluster).query(String.class).single();
  }

  private List<Dispute.Notice> notices() {
    return fx.store.readClusters(repo -> repo.disputes(fx.profile, cluster, null));
  }

  @Test void aNewDisputeKeepsTheOldTextWithANoticeUntilTheNextRunStatesBothSides() {
    generate();
    String before = fingerprint();
    fx.dispute(members.getFirst(), fx.own("Ships in July"), "Two dates");

    assertThat(body()).isEqualTo("Claim 1");
    assertThat(notices()).singleElement().satisfies(n -> assertThat(n.memoryIds()).containsExactly(members.getFirst()));
    // The synthesis is what a recall returns, so it is marked too.
    assertThat(fx.notices(synthesisMemory())).hasSize(1);
    assertThat(fingerprint()).isNotEqualTo(before);

    sleep();

    assertThat(body()).isEqualTo("Claim 2");
    assertThat(inputs.getLast().disputes()).singleElement()
      .satisfies(d -> assertThat(ClusterPrompts.synthesis(inputs.getLast())).contains("Ships in July", "\"reason\":\"Two dates\""));
    assertThat(verified.getLast()).contains("Ships in May", "Ships in July");
  }

  @Test void anExplainedDisputeHidesTheTextWrittenFromItAndTheNextRunDropsIt() {
    String before = fingerprint();
    Dispute opened = fx.dispute(members.getFirst(), fx.own("Ships in July"), "Two dates");
    generate();
    assertThat(body()).isEqualTo("Claim 1");

    fx.store.explainDispute(fx.profile, opened.id(), opened.version().id(), "It slipped");
    assertThat(body()).isNull();
    assertThat(fingerprint()).isEqualTo(before);

    sleep();
    assertThat(body()).isEqualTo("Claim 2");
    assertThat(inputs.getLast().disputes()).isEmpty();
  }

  @Test void aCorrectedCounterpartOutsideTheClusterRegeneratesIt() {
    String other = fx.own("Ships in July");
    fx.dispute(members.getFirst(), other, "Two dates");
    generate();
    fx.jdbc.sql("DELETE FROM cluster_dirty").update();

    fx.correct(other, "Ships in May as planned");
    assertThat(body()).isNull();

    sleep();
    assertThat(body()).isEqualTo("Claim 2");
    assertThat(inputs.getLast().disputes()).isEmpty();
  }

  @Test void textStatingAnOutsideCounterpartFollowsThatSourcesFilterAndSwitch() {
    fx.dispute(members.getFirst(), fx.outside("Ships in July"), "Two dates");
    generate();

    var read = fx.store.readClusters(repo -> repo.synthesis(fx.profile, cluster, null)).orElseThrow();
    assertThat(read.derivedFrom()).extracting("sourceId").containsExactly("jira-a");
    var ownOnly = SourceFilter.of(null, List.of("jira-a"));
    var snapshot = fx.store.temporalSnapshot(null, null);
    assertThat(fx.store.atSourceFilter(ownOnly, () -> fx.store.openDisputes(List.of(synthesisMemory()), snapshot))).isEmpty();
    assertThat(found(SourceFilter.NONE)).contains(synthesisMemory());
    assertThat(found(ownOnly)).doesNotContain(synthesisMemory());

    fx.synthesisSwitch(false);
    assertThat(body()).isNull();
    assertThat(notices()).isEmpty();
    sleep();
    assertThat(body()).isEqualTo("Claim 2");
    assertThat(inputs.getLast().disputes()).isEmpty();
  }

  @Test void forgettingACounterpartErasesTheTextThatStatedIt() {
    String other = fx.own("Ships in July");
    fx.dispute(members.getFirst(), other, "Two dates");
    generate();
    String memory = synthesisMemory();

    fx.store.forgetMemory(fx.profile, other);

    assertThat(body()).isNull();
    assertThat(fx.jdbc.sql("SELECT body FROM cluster_syntheses").query(String.class).single()).isEmpty();
    assertThat(fx.jdbc.sql("SELECT content FROM memories WHERE id=?").param(memory).query(String.class).single()).isEmpty();
    sleep();
    assertThat(body()).isEqualTo("Claim 2");
  }

  @Test void aClusterWithNoDisputeIsNotRegenerated() {
    generate();
    sleep();
    fx.dispute(fx.own("Elsewhere A"), fx.own("Elsewhere B"), "Unrelated");
    int before = inputs.size();
    sleep();
    assertThat(inputs).hasSize(before);
  }
}
