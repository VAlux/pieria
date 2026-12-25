package dev.alvo.pieria.sleep;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class SleepActivityFilterTests {
  private final SleepActivityTracker tracker = new SleepActivityTracker();
  private final SleepActivityFilter filter = new SleepActivityFilter(providerOf(tracker));

  private static ObjectProvider<SleepActivityTracker> providerOf(SleepActivityTracker tracker) {
    DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
    beans.registerSingleton("tracker", tracker);
    return beans.getBeanProvider(SleepActivityTracker.class);
  }

  /** Sends the request and reports whether the tracker moved. */
  private boolean touched(String method, String uri) throws Exception {
    Instant before = tracker.lastActivity();
    Thread.sleep(5);
    MockFilterChain chain = new MockFilterChain();
    filter.doFilter(new MockHttpServletRequest(method, uri), new MockHttpServletResponse(), chain);
    assertThat(chain.getRequest()).as("the request always passes on").isNotNull();
    return tracker.lastActivity().isAfter(before);
  }

  @ParameterizedTest
  @ValueSource(strings = {"ingest", "ingest/async", "ingest/transcript", "ingest/transcript/async", "recall",
    "context", "context/expand", "memories"})
  void postRecallAndIngestTouch(String rest) throws Exception {
    assertThat(touched("POST", "/v1/profiles/work/" + rest)).isTrue();
  }

  @Test
  void aProfileNameWithEncodedCharactersStillCounts() throws Exception {
    assertThat(touched("POST", "/v1/profiles/my%20work/recall")).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"memories/search", "memories", "recall", "sessions", "sleep", "stats"})
  void getsDoNotTouch(String rest) throws Exception {
    assertThat(touched("GET", "/v1/profiles/work/" + rest)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"sleep/async", "memories/search", "memories/abc/revisions", "config",
    "clusters", "sources", "onboard/async", "code"})
  void otherPostsDoNotTouch(String rest) throws Exception {
    assertThat(touched("POST", "/v1/profiles/work/" + rest)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"/v1/harvesters", "/v1/profiles", "/v1/profiles/work", "/v1/tasks/recall", "/recall"})
  void requestsOutsideAProfileDoNotTouch(String uri) throws Exception {
    assertThat(touched("POST", uri)).isFalse();
  }

  @Test
  void aFailingRequestStillCounts() throws Exception {
    Instant before = tracker.lastActivity();
    Thread.sleep(5);
    MockFilterChain failing = new MockFilterChain() {
      @Override
      public void doFilter(jakarta.servlet.ServletRequest request, jakarta.servlet.ServletResponse response) {
        throw new IllegalStateException("boom");
      }
    };

    try {
      filter.doFilter(new MockHttpServletRequest("POST", "/v1/profiles/work/ingest"), new MockHttpServletResponse(),
        failing);
    } catch (Exception expected) {
      // the filter must not swallow it
    }

    assertThat(tracker.lastActivity()).isAfter(before);
  }
}
