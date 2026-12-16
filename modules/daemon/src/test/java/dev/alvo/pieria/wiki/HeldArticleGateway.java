package dev.alvo.pieria.wiki;

import dev.alvo.pieria.model.FakeModelGateway;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Holds every article write open until {@link #hold} is counted down. */
public final class HeldArticleGateway extends FakeModelGateway {
  public volatile CountDownLatch hold;

  @Override
  public String writeWikiArticle(String prompt, int maxTokens) {
    CountDownLatch latch = hold;
    if (latch != null) {
      try {
        latch.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    return super.writeWikiArticle(prompt, maxTokens);
  }
}
