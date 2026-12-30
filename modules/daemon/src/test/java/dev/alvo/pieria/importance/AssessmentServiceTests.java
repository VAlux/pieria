package dev.alvo.pieria.importance;

import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.ImportanceProperties;
import dev.alvo.pieria.config.PieriaProperties;
import dev.alvo.pieria.config.ProfileConfigChanged;
import dev.alvo.pieria.config.ProfileConfigService;
import dev.alvo.pieria.api.request.RecallMode;
import dev.alvo.pieria.config.SleepProperties;
import dev.alvo.pieria.config.VerifyMode;
import dev.alvo.pieria.config.WikiProperties;
import dev.alvo.pieria.config.model.DaemonOverrides;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.importance.Importance;
import dev.alvo.pieria.domain.importance.AssessmentQueueEntry;
import dev.alvo.pieria.domain.profile.Profile;
import dev.alvo.pieria.model.FakeModelGateway;
import dev.alvo.pieria.model.provider.OllamaModelProviderAdapter;
import dev.alvo.pieria.model.slots.Slot;
import dev.alvo.pieria.model.slots.SlotRole;
import dev.alvo.pieria.model.slots.SlotSnapshot;
import dev.alvo.pieria.model.slots.TestSlots;
import dev.alvo.pieria.domain.error.NoFallbackException;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.importance.Assessment;
import dev.alvo.pieria.domain.importance.AssessmentQueueEntry;
import dev.alvo.pieria.task.TaskRegistry;
import dev.alvo.pieria.task.TaskSnapshot;
import dev.alvo.pieria.task.TaskStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Status, Re-assess and the priorities-change re-queue, over a temp SQLite store and the fake gateway. */
class AssessmentServiceTests {

  private NowFixture fx;
  private TaskRegistry tasks;
  private FakeModelGateway gateway;
  private AssessmentService service;
  private AssessmentWorker worker;
  private ProfileConfigService configService;
  private Profile parent;
  private Profile child;

  @BeforeEach
  void setUp() throws Exception {
    fx = new NowFixture();
    tasks = new TaskRegistry();
    gateway = new FakeModelGateway();
    var props = new ImportanceProperties("", 3, 2, 7, "UTC", 20, 3, 5000L, true);
    var resolver = new EffectiveConfigResolver(globalProps(),
      fx.store, WikiProperties.DEFAULT, SleepProperties.DEFAULT, props);
    worker = new AssessmentWorker(fx.store, new LocalImportanceClassifier(gateway), gateway,
      new PrioritiesChain(fx.store, resolver), props);
    service = new AssessmentService(fx.store, tasks, gateway, JsonMapper.builder().build(), TestSlots.of(null, null, null));
    configService = new ProfileConfigService(fx.store, resolver, event -> {
      if (event instanceof ProfileConfigChanged changed) {
        service.onConfigChanged(changed);
      }
    });
    parent = fx.profile("parent");
    child = fx.child("child", parent);
  }

  @AfterEach
  void tearDown() throws Exception {
    tasks.shutdown();
    fx.close();
  }

  private static PieriaProperties globalProps() {
    return new PieriaProperties(null, null, null,
      new PieriaProperties.Ingestion(10000, 2, 4, VerifyMode.ALWAYS, 1, 0, 0, false, 3, 3, 32, 5, false, 5000, true, 0.70),
      new PieriaProperties.Retrieval(true, 60, 3.0, 1.0, 1.0, 1.0, 0.5, 1.0, 2, 20, 8, 10, 3000, 1.0, 1.0, 2, 20, 8,
        "heuristic", RecallMode.SYNTHESIZED, 0.60, 0.78, false, 0.4, true, 30, 400, 4000L, 1.0),
      null);
  }

  private String assessedFact(Profile profile, String content) {
    String id = fx.fact(profile, content);
    fx.assess(profile, id, Importance.NORMAL, dev.alvo.pieria.domain.importance.Anchor.NONE);
    return id;
  }

  private long queued(Profile profile) {
    return fx.store.assessmentCounts(fx.store.profileSubtree(profile.id())).queued();
  }

  /** Drains the queue from this thread, as the background worker would, until the task ends. */
  private TaskSnapshot drainUntilDone(UUID taskId) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (System.nanoTime() < deadline) {
      TaskSnapshot snapshot = tasks.find(taskId).orElseThrow();
      if (snapshot.status() != TaskStatus.RUNNING) {
        return snapshot;
      }
      worker.drainOnce();
      Thread.sleep(25);
    }
    throw new AssertionError("task did not end within 15 s");
  }

  private TaskSnapshot awaitDone(UUID taskId) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    while (System.nanoTime() < deadline) {
      TaskSnapshot snapshot = tasks.find(taskId).orElseThrow();
      if (snapshot.status() != TaskStatus.RUNNING) {
        return snapshot;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("task did not end within 15 s");
  }

  private AssessmentService serviceWithSmallFallback() {
    var slots = TestSlots.of(null, null, null);
    var provider = TestSlots.provider("p", 4);
    var adapter = new OllamaModelProviderAdapter();
    slots.install(new SlotSnapshot(Slot.SMALL,
      TestSlots.member(Slot.SMALL, SlotRole.PRIMARY, provider, adapter, "m-primary", "none", "", null, null),
      TestSlots.member(Slot.SMALL, SlotRole.FALLBACK, provider, adapter, "m-fallback", "none", "", null, null)));
    return new AssessmentService(fx.store, tasks, gateway, JsonMapper.builder().build(), slots);
  }

  @Test
  void reassessWithFallbackBindsRole() throws Exception {
    gateway.setServingRole(SlotRole.PRIMARY);
    String id = assessedFact(parent, "parent fact");
    String childId = assessedFact(child, "child fact");

    AssessmentService.ReassessStart start = serviceWithSmallFallback().reassess("parent", SlotRole.FALLBACK);

    assertThat(fx.store.drainAssessmentQueue(10)).extracting(AssessmentQueueEntry::use)
      .containsExactly(SlotRole.FALLBACK, SlotRole.FALLBACK);
    // A worker built after the task started, as after a restart, still judges them with the fallback.
    TaskSnapshot done = drainUntilDone(start.taskId());

    assertThat(done.status()).isEqualTo(TaskStatus.SUCCEEDED);
    var assessments = fx.store.assessments(List.of(id, childId));
    assertThat(assessments.values()).extracting(Assessment::generatedRole).containsOnly("fallback");
    assertThat(assessments.values()).extracting(Assessment::generatedProvider).containsOnly("fake-fallback");
  }

  @Test
  void reassessEndsWhenTheForcedMemberKeepsFailing() throws Exception {
    gateway.setServingRole(SlotRole.PRIMARY);
    gateway.setFailingRole(SlotRole.FALLBACK);
    String id = assessedFact(parent, "parent fact");

    AssessmentService.ReassessStart start = serviceWithSmallFallback().reassess("parent", SlotRole.FALLBACK);
    TaskSnapshot done = drainUntilDone(start.taskId());

    assertThat(done.status()).isEqualTo(TaskStatus.SUCCEEDED);
    assertThat(queued(parent)).isZero();
    assertThat(fx.store.assessments(List.of(id)).get(id).generatedRole()).isEqualTo("primary");
  }

  @Test
  void reassessWithFallbackNeedsAFallbackAfterTheSpaceIsFound() {
    assertThatThrownBy(() -> service.reassess("parent", SlotRole.FALLBACK)).isInstanceOf(NoFallbackException.class);
    assertThatThrownBy(() -> service.reassess("nobody", SlotRole.FALLBACK)).isInstanceOf(NotFoundException.class);
  }

  @Test
  void reassessRequeuesTheSubtreeAndFinishesWhenTheQueueDrains() throws Exception {
    assessedFact(parent, "parent fact");
    assessedFact(child, "child fact");
    Profile other = fx.profile("other");
    assessedFact(other, "other fact");

    AssessmentService.ReassessStart start = service.reassess("parent", null);

    assertThat(start.alreadyRunning()).isFalse();
    assertThat(start.requeued()).isEqualTo(2);
    assertThat(queued(parent)).isEqualTo(2);
    assertThat(queued(other)).isZero();

    TaskSnapshot done = drainUntilDone(start.taskId());

    assertThat(done.status()).isEqualTo(TaskStatus.SUCCEEDED);
    assertThat(done.result().get("requeued").asInt()).isEqualTo(2);
    assertThat(done.result().get("remaining").asInt()).isZero();
    assertThat(done.result().get("cancelled").asBoolean()).isFalse();
    assertThat(queued(parent)).isZero();
    assertThat(service.status("parent").runningTaskId()).isNull();
  }

  @Test
  void aReassessWithAnotherUseWhileOneRunsIsRefusedNamingTheRunningRole() throws Exception {
    assessedFact(parent, "parent fact");

    AssessmentService.ReassessStart first = service.reassess("parent", dev.alvo.pieria.model.slots.SlotRole.PRIMARY);

    assertThatThrownBy(() -> service.reassess("parent", null))
      .isInstanceOf(dev.alvo.pieria.domain.error.ReassessRunningException.class)
      .hasMessageContaining("primary");
    AssessmentService.ReassessStart same = service.reassess("parent", dev.alvo.pieria.model.slots.SlotRole.PRIMARY);
    assertThat(same.alreadyRunning()).isTrue();
    assertThat(same.taskId()).isEqualTo(first.taskId());
    drainUntilDone(first.taskId());
  }

  @Test
  void secondReassessWhileRunningSharesTheTask() throws Exception {
    assessedFact(parent, "parent fact");

    AssessmentService.ReassessStart first = service.reassess("parent", null);
    AssessmentService.ReassessStart second = service.reassess("parent", null);

    assertThat(second.taskId()).isEqualTo(first.taskId());
    assertThat(second.alreadyRunning()).isTrue();
    assertThat(second.requeued()).isZero();
    assertThat(first.requeued()).isEqualTo(1);
    assertThat(service.status("parent").runningTaskId()).isEqualTo(first.taskId());

    drainUntilDone(first.taskId());
    AssessmentService.ReassessStart third = service.reassess("parent", null);
    assertThat(third.alreadyRunning()).isFalse();
    assertThat(third.taskId()).isNotEqualTo(first.taskId());
    drainUntilDone(third.taskId());
  }

  @Test
  void cancellingRemovesRequeuedRowsOfAssessedMemoriesOnly() throws Exception {
    assessedFact(parent, "assessed");
    String unassessed = fx.fact(child, "never assessed, queued at store time");

    AssessmentService.ReassessStart start = service.reassess("parent", null);
    assertThat(start.requeued()).isEqualTo(1);
    assertThat(queued(parent)).isEqualTo(2);

    tasks.cancel(start.taskId());
    TaskSnapshot done = awaitDone(start.taskId());

    assertThat(done.status()).isEqualTo(TaskStatus.CANCELLED);
    // The registry reports the cancellation at once; the task's own clean-up follows on its thread.
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (queued(parent) > 1 && System.nanoTime() < deadline) {
      Thread.sleep(25);
    }
    assertThat(fx.store.drainAssessmentQueue(10)).extracting(AssessmentQueueEntry::memoryId)
      .containsExactly(unassessed);
  }

  @Test
  void reassessAfterCancelWaitsForCleanUpSoItsRowsSurvive() throws Exception {
    String assessed = assessedFact(parent, "assessed");
    AssessmentService.ReassessStart first = service.reassess("parent", null);
    tasks.cancel(first.taskId());

    // The registry says CANCELLED already; the claim holds until the old task's clean-up is done.
    AssessmentService.ReassessStart next = service.reassess("parent", null);
    if (next.alreadyRunning()) {
      assertThat(next.taskId()).isEqualTo(first.taskId());
      assertThat(next.requeued()).isZero();
      long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (service.status("parent").runningTaskId() != null && System.nanoTime() < deadline) {
        Thread.sleep(10);
      }
      assertThat(service.status("parent").runningTaskId()).isNull();
      next = service.reassess("parent", null);
    }

    assertThat(next.alreadyRunning()).isFalse();
    assertThat(next.taskId()).isNotEqualTo(first.taskId());
    assertThat(next.requeued()).isEqualTo(1);
    TaskSnapshot done = drainUntilDone(next.taskId());
    assertThat(done.status()).isEqualTo(TaskStatus.SUCCEEDED);
    // Re-assessed afresh, so the old task's clean-up did not delete the new task's rows.
    assertThat(fx.store.assessments(java.util.List.of(assessed)).get(assessed).assessedAt())
      .isAfter(java.time.Instant.parse("2026-12-02T00:00:00Z"));
  }

  @Test
  void unusableModelFailsTheTaskBeforeRequeueing() throws Exception {
    assessedFact(parent, "parent fact");
    gateway.setExtractionModelMissing(true);

    AssessmentService.ReassessStart start = service.reassess("parent", null);
    TaskSnapshot done = awaitDone(start.taskId());

    assertThat(start.requeued()).isZero();
    assertThat(done.status()).isEqualTo(TaskStatus.FAILED);
    assertThat(done.errorKind()).isEqualTo("model-unavailable");
    assertThat(done.errorMessage()).contains("nothing was re-queued");
    assertThat(queued(parent)).isZero();
    assertThat(service.status("parent").runningTaskId()).isNull();
  }

  @Test
  void changingPrioritiesRequeuesTheSpaceAndItsDescendants() {
    assessedFact(parent, "parent fact");
    assessedFact(child, "child fact");
    assertThat(queued(parent)).isZero();

    configService.put("parent", notes("Family", null));
    assertThat(queued(parent)).isEqualTo(2);

    while (worker.drainOnce() > 0) {
      // Let the worker assess them again.
    }
    assertThat(queued(parent)).isZero();

    configService.put("parent", notes("Family", null));
    assertThat(queued(parent)).isZero();

    configService.put("parent", notes("Family", 5));
    assertThat(queued(parent)).isZero();

    configService.put("parent", notes("Work", 5));
    assertThat(queued(parent)).isEqualTo(2);
  }

  @Test
  void clearingOrDeletingTheNoteRequeuesToo() {
    assessedFact(parent, "parent fact");
    configService.put("parent", notes("Family", null));
    while (worker.drainOnce() > 0) {
      // Drain.
    }

    configService.put("parent", notes("  ", null));
    assertThat(queued(parent)).isEqualTo(1);
    while (worker.drainOnce() > 0) {
      // Drain.
    }

    configService.put("parent", notes("Family", null));
    while (worker.drainOnce() > 0) {
      // Drain.
    }
    configService.delete("parent");
    assertThat(queued(parent)).isEqualTo(1);
  }

  @Test
  void statusCountsTheSubtree() {
    assessedFact(parent, "assessed");
    fx.fact(parent, "queued");
    fx.fact(child, "queued in the child");
    fx.fact(fx.profile("other"), "elsewhere");

    AssessmentService.Status status = service.status("parent");

    assertThat(status.queued()).isEqualTo(2);
    assertThat(status.assessable()).isEqualTo(3);
    assertThat(status.failed()).isZero();
    assertThat(status.lastAssessedAt()).isNotNull();
    assertThat(status.runningTaskId()).isNull();
    assertThat(service.status("child").assessable()).isEqualTo(1);
    assertThatThrownBy(() -> service.status("nobody")).isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> service.reassess("nobody", null)).isInstanceOf(NotFoundException.class);
  }

  private static DaemonOverrides notes(String priorities, Integer deadlineDays) {
    return new DaemonOverrides(null, null, null, null,
      new DaemonOverrides.Importance(priorities, deadlineDays, null, null, null), null);
  }
}
