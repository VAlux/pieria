package dev.alvo.pieria.api.response;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** The wiki as the console reads it: an outline of page cards, one article per page, and the tasks that write them. */
public final class WikiResponse {

  private WikiResponse() {}

  /**
   * One page, the Home page or a glossary entry in a list.
   *
   * @param id      the subject id, or {@code home}
   * @param kind    {@code entity}, {@code cluster}, {@code code} or {@code home}
   * @param support how many memories the subject rests on; for Home, the number of pages
   * @param article {@code current}, {@code stale}, {@code absent} or {@code writing}
   */
  public record Card(String id, String title, String kind, int support, String article, GeneratedBy generatedBy) {}

  /** An outline section; sections nest at most two deep. */
  public record Section(String title, List<Card> pages, List<Section> sections) {}

  /**
   * The wiki's navigation. When the wiki is disabled or has no outline yet, {@code sections} is empty and
   * {@code outlineSource} is null.
   *
   * @param outlineSource {@code model} or {@code fallback}
   */
  public record Overview(boolean enabled, Card home, List<Section> sections, String outlineSource) {}

  /** Counts over the resolved subjects; {@code writing} lists the subject ids a write task is running for. */
  public record Status(boolean enabled, Instant resolvedAt, int subjects, int pages, int glossary, int current,
                       int stale, int absent, String outlineSource, List<String> writing) {}

  /**
   * An evidence item an article cites, read as it stands now.
   *
   * @param ref    {@code E<n>}, as the article cites it
   * @param origin {@code direct}, {@code recall}, {@code past} or {@code conflict} (the other side of a reported conflict)
   * @param source the outside source the memory came from, null for the person's own
   */
  public record Citation(String ref, String memoryId, String excerpt, String type, String origin,
                         List<TemporalValidity> validity, MemoryOrigin source) {}

  /**
   * A subject's article. {@code body} is null for a glossary or hidden subject and for a page not yet written.
   *
   * @param state    {@code page}, {@code glossary} or {@code hidden}; Home is a {@code page}. Only a page can be
   *                 written
   * @param parent   the page a glossary entry belongs to, else null
   * @param glossary the glossary entries on this page
   * @param related  the pages sharing the most memories with this one
   * @param conflicts the open conflicts now on the memories the article was written from; omitted when none
   * @param outsideSources the distinct outside sources the citations rest on, in citation order; empty when none
   */
  public record Page(Card card, String state, List<String> aliases, String body, Instant writtenAt, List<Citation> citations,
                     Card parent, List<Card> glossary, List<Card> related,
                     List<MemoryOrigin> outsideSources,
                     @JsonInclude(JsonInclude.Include.NON_NULL) List<ConflictResponse.Notice> conflicts) {}

  /** A started task; {@code alreadyRunning} when the same work was already under way and this is its task. */
  public record TaskStarted(UUID taskId, boolean alreadyRunning) {}
}
