package dev.alvo.pieria.sleep;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * Tells the {@link SleepActivityTracker} when a client is using the daemon. Only the calls that write
 * or read memories on a user's behalf count: ingest (including execution traces, which arrive through
 * it), recall and storing a memory. Console polling is a {@code GET}, and the sleep, task and
 * configuration endpoints are not use, so none of them keep the daemon awake. The call counts whatever
 * its outcome.
 */
@Component
public class SleepActivityFilter extends OncePerRequestFilter {
  private static final String PREFIX = "/v1/profiles/";
  private static final Set<String> ACTIVE = Set.of("ingest", "ingest/async", "ingest/transcript",
    "ingest/transcript/async", "recall", "context", "context/expand", "memories");

  private final SleepActivityTracker tracker;

  /** The tracker is optional so that web slices, which scan filters but not services, still start. */
  public SleepActivityFilter(ObjectProvider<SleepActivityTracker> tracker) {
    this.tracker = tracker.getIfAvailable();
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return tracker == null || !counts(request.getMethod(), request.getRequestURI());
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws ServletException, IOException {
    tracker.touch();
    chain.doFilter(request, response);
  }

  private static boolean counts(String method, String path) {
    if (!"POST".equals(method) || !path.startsWith(PREFIX)) {
      return false;
    }
    int slash = path.indexOf('/', PREFIX.length());
    return slash > 0 && ACTIVE.contains(path.substring(slash + 1));
  }
}
