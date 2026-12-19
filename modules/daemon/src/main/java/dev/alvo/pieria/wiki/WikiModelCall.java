package dev.alvo.pieria.wiki;

import dev.alvo.pieria.model.usage.InferenceUsageAccumulator;
import dev.alvo.pieria.model.usage.InferenceUsageSink;
import dev.alvo.pieria.task.TaskCancelledException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/** One wiki model call on a virtual thread, bounded by a timeout and recording its usage. */
final class WikiModelCall {
  /** The {@link WikiException} message of a call that outlived its timeout. */
  static final String TIMEOUT = "model_timeout";
  private static final ExecutorService CALLS = Executors.newVirtualThreadPerTaskExecutor();

  private WikiModelCall() {}

  /**
   * Runs {@code call} bounded by {@code timeoutSeconds}; a timeout fails as {@code 504 model_timeout}. The usage
   * binding is thread-local, so it is made on the thread that calls the model.
   *
   * @throws TaskCancelledException when this thread is interrupted while it waits
   */
  static String run(Supplier<String> call, InferenceUsageAccumulator usage, int timeoutSeconds) {
    Future<String> future = CALLS.submit(() -> {
      try (var ignored = InferenceUsageSink.bind(usage)) {
        return call.get();
      }
    });
    try {
      return future.get(timeoutSeconds, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      throw new WikiException(504, TIMEOUT);
    } catch (InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw new TaskCancelledException();
    } catch (ExecutionException e) {
      if (e.getCause() instanceof RuntimeException runtime) throw runtime;
      throw new IllegalStateException(e.getCause());
    }
  }
}
