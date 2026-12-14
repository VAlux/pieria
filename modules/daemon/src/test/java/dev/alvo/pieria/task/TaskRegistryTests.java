package dev.alvo.pieria.task;

import dev.alvo.pieria.audit.AuditCaller;
import dev.alvo.pieria.audit.AuditRecorder;
import dev.alvo.pieria.audit.AuditRequestContext;
import dev.alvo.pieria.model.ModelUnavailableException;
import dev.alvo.pieria.task.TaskRegistry.CancelOutcome;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Tests for {@link TaskRegistry}: submitted work runs on a background thread, its terminal state and
 * result become observable through {@link TaskRegistry#find}/{@link TaskRegistry#all}, failures are
 * classified so a polling client can map them to the right outcome, and {@link TaskRegistry#cancel}
 * stops a running task cooperatively.
 */
class TaskRegistryTests {

  private final ObjectMapper mapper = JsonMapper.builder().build();
  private final TaskRegistry registry = new TaskRegistry();

  private TaskSnapshot awaitTerminal(UUID id) throws InterruptedException {
    long deadline = System.nanoTime() + 5_000_000_000L;
    while (System.nanoTime() < deadline) {
      TaskSnapshot s = registry.find(id).orElseThrow(() -> new AssertionError("task vanished"));
      if (s.isTerminal()) {
        return s;
      }
      Thread.sleep(10);
    }
    throw new AssertionError("task did not reach a terminal state in time");
  }

  @Test
  void successfulTaskExposesResult() throws InterruptedException {
    UUID id = registry.submit("ingest", "p", progress -> {
      progress.lane("ingest").onPhase("extract", 1, 1);
      return mapper.valueToTree(Map.of("count", 3));
    });

    TaskSnapshot s = awaitTerminal(id);
    assertThat(s.status()).isEqualTo(TaskStatus.SUCCEEDED);
    assertThat(s.result().get("count").asInt()).isEqualTo(3);
    assertThat(s.errorKind()).isNull();
    assertThat(s.lanes()).singleElement().satisfies(lane -> {
      assertThat(lane.name()).isEqualTo("ingest");
      assertThat(lane.state()).isEqualTo(TaskLaneState.COMPLETED);
    });
  }

  @Test
  void workSeesTheIdOfTheTaskItRunsAsAlsoWhenRetried() throws InterruptedException {
    java.util.List<UUID> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
    UUID first = registry.submit("sleep", "p", progress -> {
      seen.add(progress.taskId());
      throw new IllegalStateException("boom");
    });
    awaitTerminal(first);

    UUID retried = registry.retry(first);
    awaitTerminal(retried);

    assertThat(retried).isNotEqualTo(first);
    assertThat(seen).containsExactly(first, retried);
  }

  @Test
  void runtimeFailureIsRecordedAsFailure() throws InterruptedException {
    UUID id = registry.submit("ingest", "p", progress -> {
      throw new IllegalStateException("boom");
    });

    TaskSnapshot s = awaitTerminal(id);
    assertThat(s.status()).isEqualTo(TaskStatus.FAILED);
    assertThat(s.errorKind()).isEqualTo("failure");
    assertThat(s.errorMessage()).contains("boom");
  }

  @Test
  void errorFromWorkIsRecordedAsFailureNotStrandedRunning() throws InterruptedException {
    // A non-RuntimeException Throwable (e.g. a GraalVM MissingReflectionRegistrationError from
    // serializing an unregistered result record) must still drive the task to a terminal state,
    // never leave it stuck RUNNING with the Throwable swallowed by the unread Future.
    UUID id = registry.submit("ingest", "p", progress -> {
      throw new AssertionError("simulated Error escaping the work body");
    });

    TaskSnapshot s = awaitTerminal(id);
    assertThat(s.status()).isEqualTo(TaskStatus.FAILED);
    assertThat(s.errorKind()).isEqualTo("failure");
    assertThat(s.errorMessage()).contains("simulated Error");
  }

  @Test
  void modelUnavailableIsClassified() throws InterruptedException {
    UUID id = registry.submit("ingest", "p", progress -> {
      throw new ModelUnavailableException("provider down");
    });

    TaskSnapshot s = awaitTerminal(id);
    assertThat(s.status()).isEqualTo(TaskStatus.FAILED);
    assertThat(s.errorKind()).isEqualTo("model-unavailable");
  }

  @Test
  void modelUnavailableKeepsAnAuthFailuresProviderTextOutOfTheTaskError() throws InterruptedException {
    var unauthorized = com.openai.errors.UnauthorizedException.builder()
      .headers(com.openai.core.http.Headers.builder().build())
      .error(com.openai.models.ErrorObject.builder()
        .message("Incorrect API key provided: sk-abc…wxyz. See https://platform.example.com/account")
        .type("invalid_request_error").code("401").param((String) null).build())
      .build();
    UUID id = registry.submit("ingest", "p", progress -> {
      throw new ModelUnavailableException("model extraction failed", unauthorized);
    });

    TaskSnapshot s = awaitTerminal(id);
    assertThat(s.errorKind()).isEqualTo("model-unavailable");
    assertThat(s.errorMessage()).isEqualTo("unauthorized (HTTP 401)");
  }

  @Test
  void stalledIngestRecordsItsLastProgressAndCanBeRetriedAfterStopping() throws Exception {
    AuditRecorder audit = mock(AuditRecorder.class);
    AuditRequestContext origin = new AuditRequestContext("p", "ingest.transcript.async", "trace-1",
      new AuditCaller("cli", "codex", "cli", null, "127.0.0.1"));
    TaskRegistry watched = new TaskRegistry(audit, "PT0.2S");
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    CountDownLatch finishCleanup = new CountDownLatch(1);
    AtomicInteger attempts = new AtomicInteger();
    try (var ignored = AuditRequestContext.bind(origin)) {
      UUID id = watched.submitIngest("ingest-transcript", "p", progress -> {
        if (attempts.incrementAndGet() == 1) {
          var lane = progress.lane("ingest");
          lane.onPhase("extract", 0, 2);
          var originalProgress = watched.find(progress.taskId()).orElseThrow().lastProgressAt();
          lane.onPhase("extract", 0, 2);
          assertThat(watched.find(progress.taskId()).orElseThrow().lastProgressAt()).isEqualTo(originalProgress);
          started.countDown();
          try {
            finishCleanup.await();
          } catch (InterruptedException e) {
            interrupted.countDown();
            await(finishCleanup);
          }
        }
        return mapper.createObjectNode();
      });

      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      watched.startSweeper();
      Awaitility.await().atMost(Duration.ofSeconds(5))
        .until(() -> watched.find(id).orElseThrow().status() == TaskStatus.FAILED);
      var failed = watched.findInfo(id).orElseThrow();
      assertThat(failed.snapshot().errorKind()).isEqualTo("task-stalled");
      assertThat(failed.snapshot().errorMessage()).contains("No progress", "extract (0/2)");
      assertThat(failed.snapshot().lanes()).extracting(TaskLaneSnapshot::state).containsExactly(TaskLaneState.FAILED);
      assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(failed.retryable()).isFalse();
      assertThat(watched.retryFailed(List.of(id))).isZero();
      Awaitility.await().untilAsserted(() -> verify(audit).recordTaskTerminal(eq(origin), eq(id.toString()),
        eq("ingest-transcript"), any(), any(), eq("FAILED"), isNull(), eq("task-stalled"), eq(failed.snapshot().errorMessage())));

      finishCleanup.countDown();
      Awaitility.await().until(() -> watched.findInfo(id).orElseThrow().retryable());
      UUID retried = watched.retry(id);
      Awaitility.await().until(() -> watched.find(retried).orElseThrow().status() == TaskStatus.SUCCEEDED);
      assertThat(watched.find(id).orElseThrow().errorKind()).isEqualTo("task-stalled");
      assertThat(watched.retryFailed(List.of(id))).isZero();
      assertThat(attempts).hasValue(2);
    } finally {
      finishCleanup.countDown();
      watched.shutdown();
    }
  }

  @Test
  void unknownTaskIsEmpty() {
    assertThat(registry.find(UUID.randomUUID())).isEmpty();
  }

  @Test
  void listExposesMetadataForFinishedTask() throws InterruptedException {
    UUID id = registry.submit("onboard", "pieria", progress -> mapper.valueToTree(Map.of("count", 0)));
    awaitTerminal(id);

    var info = registry.all().stream().filter(i -> i.id().equals(id)).findFirst().orElseThrow();
    assertThat(info.kind()).isEqualTo("onboard");
    assertThat(info.profile()).isEqualTo("pieria");
    assertThat(info.snapshot().status()).isEqualTo(TaskStatus.SUCCEEDED);
  }

  @Test
  void cancelStopsRunningTaskAtNextTick() throws InterruptedException {
    CountDownLatch started = new CountDownLatch(1);
    UUID id = registry.submit("ingest", "p", progress -> {
      started.countDown();
      TaskLane lane = progress.lane("ingest");
      for (int i = 0; i < 100_000; i++) {
        lane.onPhase("extract", i, 100_000);
        try {
          Thread.sleep(5);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new RuntimeException(e);
        }
      }
      return mapper.valueToTree(Map.of("count", 0));
    });

    started.await();
    assertThat(registry.cancel(id)).isEqualTo(CancelOutcome.CANCELLED);

    TaskSnapshot s = awaitTerminal(id);
    assertThat(s.status()).isEqualTo(TaskStatus.CANCELLED);
    assertThat(s.errorKind()).isEqualTo("cancelled");
  }

  @Test
  void cancelUnknownTaskReportsNotFound() {
    assertThat(registry.cancel(UUID.randomUUID())).isEqualTo(CancelOutcome.NOT_FOUND);
  }

  @Test
  void cancelFinishedTaskReportsAlreadyTerminal() throws InterruptedException {
    UUID id = registry.submit("ingest", "p", progress -> mapper.valueToTree(Map.of("count", 0)));
    awaitTerminal(id);
    assertThat(registry.cancel(id)).isEqualTo(CancelOutcome.ALREADY_TERMINAL);
  }

  @Test
  void laneTransitionsThroughQueuedRunningWaitingAndCompleted() throws Exception {
    CountDownLatch queued = new CountDownLatch(1);
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch running = new CountDownLatch(1);
    CountDownLatch wait = new CountDownLatch(1);
    CountDownLatch waiting = new CountDownLatch(1);
    CountDownLatch complete = new CountDownLatch(1);
    UUID id = registry.submit("graph", "p", progress -> {
      TaskLane lane = progress.lane("graph");
      queued.countDown();
      await(start);
      lane.start();
      running.countDown();
      await(wait);
      lane.waiting("dependency");
      waiting.countDown();
      await(complete);
      lane.complete();
      return tools.jackson.databind.node.JsonNodeFactory.instance.nullNode();
    });

    assertThat(queued.await(1, TimeUnit.SECONDS)).isTrue();
    assertThat(registry.find(id).orElseThrow().lanes().getFirst().state()).isEqualTo(TaskLaneState.QUEUED);
    start.countDown();
    assertThat(running.await(1, TimeUnit.SECONDS)).isTrue();
    assertThat(registry.find(id).orElseThrow().lanes().getFirst().state()).isEqualTo(TaskLaneState.RUNNING);
    wait.countDown();
    assertThat(waiting.await(1, TimeUnit.SECONDS)).isTrue();
    assertThat(registry.find(id).orElseThrow().lanes().getFirst()).satisfies(lane -> {
      assertThat(lane.state()).isEqualTo(TaskLaneState.WAITING);
      assertThat(lane.phase()).isEqualTo("dependency");
    });
    complete.countDown();
    assertThat(awaitTerminal(id).lanes().getFirst().state()).isEqualTo(TaskLaneState.COMPLETED);
  }

  @Test
  void taskFailureMarksEveryUnfinishedLaneFailed() throws InterruptedException {
    UUID id = registry.submit("onboard", "p", progress -> {
      progress.lane("content").start();
      progress.lane("code");
      throw new IllegalStateException("boom");
    });

    assertThat(awaitTerminal(id).lanes()).extracting(TaskLaneSnapshot::state)
      .containsExactly(TaskLaneState.FAILED, TaskLaneState.FAILED);
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new TaskCancelledException();
    }
  }
}
