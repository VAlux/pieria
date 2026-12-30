package dev.alvo.pieria.usage;

import dev.alvo.pieria.api.request.UsageReportRequest;
import dev.alvo.pieria.api.response.UsageResponse;
import dev.alvo.pieria.api.response.UsageResponse.Counts;
import dev.alvo.pieria.config.EffectiveConfigResolver;
import dev.alvo.pieria.config.ProfileConfigChanged;
import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.memory.MemoryType;
import dev.alvo.pieria.storage.MemoryStore;
import dev.alvo.pieria.storage.SqliteUsageStore;
import dev.alvo.pieria.storage.SqliteUsageStore.Event;
import dev.alvo.pieria.storage.SqliteUsageStore.Row;
import dev.alvo.pieria.tools.Hash;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * Counts what clients did with delivered memories, for spaces that switched it on. It only watches: events are written
 * by one background thread, and one that can't be written is dropped and counted, so no delivery waits or fails for it.
 *
 * <p>Receipts and runs live in memory, guarded by {@code this}. No storage call runs under that lock.
 */
@Service
public class UsageService implements MemoryStore.RemovalListener {
  private static final Logger log = LoggerFactory.getLogger(UsageService.class);

  static final Duration LIFETIME = Duration.ofHours(24);
  static final int MAX_VERSIONS = 100;
  private static final int MAX_RECEIPTS = 4096;
  private static final int MAX_HANDLES = 16384;
  private static final int MAX_WAITING = 1000;
  private static final int EXCERPT = 200;
  private static final Set<String> CLIENTS = Set.of("console", "cli", "gateway", "hook", "api");

  /** One section of a memory that was handed over: {@code index} of {@code parts}. */
  public record Piece(String handle, String ownerId, String memoryId, List<String> revisions, int index, int parts) {
  }

  private record RunKey(String rootId, String client, String name) {
  }

  /** One stretch of work of one client. Its stored id is random, whatever the client called it. */
  private static final class Run {
    private final String id;
    private final Map<List<String>, Set<Integer>> received = new HashMap<>();
    private Instant expiresAt;

    private Run(String id) {
      this.id = id;
    }
  }

  private static final class Receipt {
    private final String rootId;
    private final String client;
    private final Run run;
    private final Map<String, Piece> pieces;
    private final Set<String> reports;
    private final Instant expiresAt;
    private boolean confirmed;

    private Receipt(String rootId, String client, Run run, Map<String, Piece> pieces, Set<String> reports, Instant expiresAt) {
      this.rootId = rootId;
      this.client = client;
      this.run = run;
      this.pieces = pieces;
      this.reports = reports;
      this.expiresAt = expiresAt;
    }
  }

  private record Opened(String rootId, String client, Run run) {
  }

  private final MemoryStore store;
  private final SqliteUsageStore usage;
  private final EffectiveConfigResolver config;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();
  private final Map<String, Receipt> receipts = new LinkedHashMap<>();
  private final Map<RunKey, Run> runs = new LinkedHashMap<>();
  /** Which run a handle was offered in, so that opening it later counts as that run's. */
  private final Map<String, Opened> handles = new LinkedHashMap<>();
  private final Map<String, AtomicLong> dropped = new ConcurrentHashMap<>();
  private final AtomicInteger waiting = new AtomicInteger();
  private final ExecutorService writer = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("usage-writer").factory());

  public UsageService(MemoryStore store, SqliteUsageStore usage, EffectiveConfigResolver config, PlatformTransactionManager transactions,
                      Clock clock) {
    this.store = store;
    this.usage = usage;
    this.config = config;
    this.tx = new TransactionTemplate(transactions);
    this.clock = clock;
    store.onRemoval(this);
  }

  // ---- collecting ----

  /**
   * Remembers what an answer holds until its client confirms the handoff.
   *
   * @param run        the client's name for its run, or null when this answer is a run of its own
   * @param reports    the follow-up signals the client says it will send
   * @param deliveryId the id the answer already has, or null to make one
   * @param offered    handles the answer names without their text
   * @return the id to confirm with, or null when nothing is measured
   */
  public String track(String rootId, String client, String run, Collection<String> reports, String deliveryId, List<Piece> pieces,
                      List<String> offered) {
    try {
      if (!enabled(rootId)) return null;
      Map<String, Boolean> owners = new HashMap<>();
      Map<String, Piece> measured = new LinkedHashMap<>();
      for (Piece piece : pieces) {
        if (owners.computeIfAbsent(piece.ownerId, this::enabled)) measured.put(piece.handle, piece);
      }
      if (measured.isEmpty()) return null;
      String id = deliveryId == null ? randomId() : deliveryId;
      synchronized (this) {
        Instant now = clock.instant();
        Run current = run(new RunKey(rootId, client, run == null ? id : run), now);
        receipts.put(id, new Receipt(rootId, client, current, measured, Set.copyOf(reports), now.plus(LIFETIME)));
        trim(receipts, MAX_RECEIPTS);
        measured.keySet().forEach(handle -> handles.put(handle, new Opened(rootId, client, current)));
        offered.forEach(handle -> handles.put(handle, new Opened(rootId, client, current)));
        trim(handles, MAX_HANDLES);
      }
      return id;
    } catch (RuntimeException e) {
      lost(rootId, 1, e);
      return null;
    }
  }

  /** The client has the text, or never got it. Like the delivery itself, an id that fits nothing is ignored. */
  public void settle(String id, String rootId, String client, boolean delivered) {
    List<Event> events = new ArrayList<>();
    synchronized (this) {
      Receipt receipt = receipts.get(id);
      if (receipt == null || receipt.confirmed || !belongs(receipt, rootId, client)) return;
      if (!delivered) {
        receipts.remove(id);
        return;
      }
      receipt.confirmed = true;
      Map<List<String>, Piece> memories = new LinkedHashMap<>();
      for (Piece piece : receipt.pieces.values()) {
        receipt.run.received.computeIfAbsent(piece.revisions, _ -> new HashSet<>()).add(piece.index);
        memories.put(piece.revisions, piece);
      }
      for (Piece piece : memories.values()) {
        boolean complete = receipt.run.received.get(piece.revisions).size() >= piece.parts;
        for (String revision : piece.revisions) {
          events.add(new Event(piece.ownerId, receipt.run.id, revision, "delivered", actor(client), piece.memoryId, category(client),
            complete, receipt.reports.contains("mentioned"), receipt.reports.contains("applied")));
        }
      }
    }
    write(events);
  }

  /** @throws NotFoundException the receipt or one of the handles is unknown, expired, unconfirmed or someone else's */
  public void report(String name, String client, UsageReportRequest request) {
    String rootId = profileId(name);
    List<Event> events = new ArrayList<>();
    synchronized (this) {
      Receipt receipt = receipts.get(request.receipt());
      if (receipt == null || !receipt.confirmed || !belongs(receipt, rootId, client)) throw unknown();
      for (UsageReportRequest.Event event : request.events()) {
        Piece piece = receipt.pieces.get(event.handle());
        if (piece == null) throw unknown();
        if (!receipt.reports.contains(event.signal())) {
          throw new IllegalArgumentException("the request for this context did not say that it reports '" + event.signal() + "'");
        }
        for (String revision : piece.revisions) {
          events.add(followUp(piece.ownerId, receipt.run.id, revision, event.signal(), client, piece.memoryId));
        }
      }
    }
    write(events);
  }

  /** A client opened a piece and got its text, which names {@code next} to go on with. */
  public void opened(String rootId, String client, Piece piece, List<String> next) {
    try {
      if (!enabled(rootId) || !enabled(piece.ownerId)) return;
      String run;
      synchronized (this) {
        Opened known = handles.get(piece.handle);
        if (known == null || !known.rootId.equals(rootId) || !known.client.equals(client)) {
          known = new Opened(rootId, client, new Run(randomId()));
          handles.put(piece.handle, known);
        }
        for (String handle : next) handles.putIfAbsent(handle, known);
        trim(handles, MAX_HANDLES);
        run = known.run.id;
      }
      write(piece.revisions.stream().map(revision -> followUp(piece.ownerId, run, revision, "opened", client, piece.memoryId)).toList());
    } catch (RuntimeException e) {
      lost(piece.ownerId, 1, e);
    }
  }

  /** A person looked at a memory in the console. Reading it again on the same day is the same inspection. */
  public void viewed(String name, String client, String memoryId, Collection<String> revisions) {
    if (!category(client).equals("console")) return;
    try {
      String profileId = profileId(name);
      if (!enabled(profileId)) return;
      String run;
      synchronized (this) {
        run = run(new RunKey(profileId, client, "view:" + LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)), clock.instant()).id;
      }
      write(revisions.stream().map(revision -> followUp(profileId, run, revision, "opened", client, memoryId)).toList());
    } catch (RuntimeException e) {
      log.debug("usage: a view was not counted ({})", e.toString());
    }
  }

  private static Event followUp(String profileId, String run, String revision, String signal, String client, String memoryId) {
    return new Event(profileId, run, revision, signal, actor(client), memoryId, category(client), false, false, false);
  }

  private boolean belongs(Receipt receipt, String rootId, String client) {
    return receipt.rootId.equals(rootId) && receipt.client.equals(client) && clock.instant().isBefore(receipt.expiresAt);
  }

  private Run run(RunKey key, Instant now) {
    runs.values().removeIf(run -> !now.isBefore(run.expiresAt));
    receipts.values().removeIf(receipt -> !now.isBefore(receipt.expiresAt));
    Run run = runs.computeIfAbsent(key, _ -> new Run(randomId()));
    run.expiresAt = now.plus(LIFETIME);
    trim(runs, MAX_RECEIPTS);
    return run;
  }

  private static void trim(Map<?, ?> map, int size) {
    var oldest = map.keySet().iterator();
    while (map.size() > size) {
      oldest.next();
      oldest.remove();
    }
  }

  private String randomId() {
    byte[] bytes = new byte[16];
    random.nextBytes(bytes);
    return Hash.hex(bytes);
  }

  /** Only the console is used by a person alone. The caller declares who it is, as everywhere on this local API. */
  private static String actor(String client) {
    return category(client).equals("console") ? "person" : "agent";
  }

  /** Anything a caller may put into the header is reduced to a known kind, so it can't end up in the data. */
  private static String category(String client) {
    int slash = client.indexOf('/');
    String kind = slash < 0 ? client : client.substring(0, slash);
    return CLIENTS.contains(kind) ? kind : "other";
  }

  private boolean enabled(String profileId) {
    return config.resolve(profileId).usage();
  }

  private String profileId(String name) {
    return store.findProfile(name).orElseThrow(() -> NotFoundException.profile(name)).id();
  }

  private static NotFoundException unknown() {
    return new NotFoundException("Usage receipt or handle not found");
  }

  // ---- writing ----

  private void write(List<Event> events) {
    if (events.isEmpty()) return;
    String profileId = events.getFirst().profileId();
    if (waiting.incrementAndGet() > MAX_WAITING) {
      waiting.decrementAndGet();
      lost(profileId, events.size(), null);
      return;
    }
    Instant now = clock.instant();
    try {
      writer.execute(() -> {
        try {
          tx.executeWithoutResult(_ -> events.forEach(event -> usage.record(event, now)));
        } catch (RuntimeException e) {
          events.stream().collect(Collectors.groupingBy(Event::profileId, Collectors.counting()))
            .forEach((owner, count) -> lost(owner, count, e));
        } finally {
          waiting.decrementAndGet();
        }
      });
    } catch (RuntimeException e) {
      waiting.decrementAndGet();
      lost(profileId, events.size(), e);
    }
  }

  private void lost(String profileId, long events, RuntimeException cause) {
    dropped.computeIfAbsent(profileId, _ -> new AtomicLong()).addAndGet(events);
    log.debug("usage: dropped {} events", events, cause);
  }

  /** Runs after everything already queued, so no earlier event can turn up afterwards. */
  private <T> T settled(java.util.function.Supplier<T> work) {
    try {
      return writer.submit(work::get).get(30, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      throw e.getCause() instanceof RuntimeException cause ? cause : new IllegalStateException(e.getCause());
    } catch (TimeoutException e) {
      throw new IllegalStateException("usage data is busy", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  // ---- controlling ----

  @EventListener
  public void onConfigChanged(ProfileConfigChanged event) {
    apply(event.profileId());
  }

  private void apply(String profileId) {
    boolean on = enabled(profileId);
    if (!on) discard(profileId);
    settled(() -> {
      if (on) usage.start(profileId, clock.instant());
      else tx.executeWithoutResult(_ -> usage.stop(profileId));
      return null;
    });
  }

  /** Removes what was collected and starts over; the setting stays. */
  public void clear(String name) {
    String profileId = profileId(name);
    discard(profileId);
    settled(() -> {
      tx.executeWithoutResult(_ -> {
        usage.stop(profileId);
        if (enabled(profileId)) usage.start(profileId, clock.instant());
      });
      return null;
    });
    dropped.remove(profileId);
  }

  /** Also catches up with a setting that changed while the daemon could not act on it. */
  @Scheduled(initialDelay = 1, fixedDelay = 1440, timeUnit = TimeUnit.MINUTES)
  public void maintain() {
    try {
      store.listProfiles().forEach(entry -> apply(entry.profile().id()));
      settled(() -> {
        usage.expire(clock.instant());
        return null;
      });
    } catch (RuntimeException e) {
      log.warn("usage: daily clean-up failed", e);
    }
  }

  @PreDestroy
  void close() {
    writer.close();
  }

  /** Drops every receipt of the space and every piece it owns in other spaces' receipts. */
  private synchronized void discard(String profileId) {
    receipts.values().removeIf(receipt -> receipt.rootId.equals(profileId));
    runs.keySet().removeIf(key -> key.rootId.equals(profileId));
    handles.values().removeIf(opened -> opened.rootId.equals(profileId));
    receipts.values().forEach(receipt -> receipt.pieces.values().removeIf(piece -> piece.ownerId.equals(profileId)));
  }

  @Override
  public synchronized void memoryForgotten(String memoryId) {
    receipts.values().forEach(receipt -> receipt.pieces.values().removeIf(piece -> piece.memoryId.equals(memoryId)));
  }

  @Override
  public void profileDeleted(String profileId) {
    discard(profileId);
    dropped.remove(profileId);
  }

  // ---- reporting ----

  public UsageResponse report(String name, int days) {
    if (days < 1 || days > SqliteUsageStore.KEPT_DAYS) {
      throw new IllegalArgumentException("days must be between 1 and " + SqliteUsageStore.KEPT_DAYS);
    }
    String profileId = profileId(name);
    if (!enabled(profileId)) return new UsageResponse(false, null, days, 0, List.of(), List.of(), List.of(), false);
    Instant[] since = new Instant[1];
    List<Row> found = settled(() -> {
      since[0] = usage.startedAt(profileId);
      return usage.rows(profileId, days, clock.instant());
    });
    var snapshot = store.temporalSnapshot(null, null);
    Map<String, Boolean> readable = new HashMap<>();
    // A synthesis whose source is switched off is hidden, so its numbers are too.
    List<Row> rows = found.stream().filter(row -> !row.type().equals(MemoryType.CLUSTER.wire()) || readable.computeIfAbsent(row.memoryId(),
      id -> store.eligibleClusterMemory(profileId, id, snapshot, false))).toList();

    Map<String, Counts> totals = new TreeMap<>(Comparator.reverseOrder());
    record Group(String day, String client, String actor) {
    }
    Map<Group, Counts> cohorts = new HashMap<>();
    record Key(String revision, String actor) {
    }
    Map<Key, UsageResponse.Version> versions = new LinkedHashMap<>();
    for (Row row : rows) {
      totals.merge(row.actor(), row.counts(), Counts::plus);
      cohorts.merge(new Group(row.day(), row.client(), row.actor()), row.counts(), Counts::plus);
      versions.merge(new Key(row.revisionId(), row.actor()), new UsageResponse.Version(row.memoryId(), row.revisionId(),
        excerpt(row.content()), row.current(), row.actor(), row.counts()), (a, b) -> new UsageResponse.Version(a.memoryId(), a.revisionId(),
        a.excerpt(), a.current(), a.actor(), a.counts().plus(b.counts())));
    }
    List<UsageResponse.Version> ranked = versions.values().stream().sorted(Comparator
      .comparingInt((UsageResponse.Version v) -> -v.counts().applied()).thenComparingInt(v -> -v.counts().mentioned())
      .thenComparingInt(v -> -v.counts().delivered()).thenComparingInt(v -> -v.counts().inspected())
      .thenComparing(UsageResponse.Version::revisionId)).toList();
    AtomicLong lost = dropped.get(profileId);
    return new UsageResponse(true, since[0], days, lost == null ? 0 : lost.get(),
      totals.entrySet().stream().map(e -> new UsageResponse.Total(e.getKey(), e.getValue())).toList(),
      cohorts.entrySet().stream().map(e -> new UsageResponse.Cohort(e.getKey().day, e.getKey().client, e.getKey().actor, e.getValue()))
        .sorted(Comparator.comparing(UsageResponse.Cohort::day).reversed().thenComparing(UsageResponse.Cohort::client)
          .thenComparing(UsageResponse.Cohort::actor)).toList(),
      ranked.stream().limit(MAX_VERSIONS).toList(), ranked.size() > MAX_VERSIONS);
  }

  private static String excerpt(String content) {
    String line = content.strip().replaceAll("\\s+", " ");
    return line.length() <= EXCERPT ? line : line.substring(0, line.offsetByCodePoints(0, Math.min(EXCERPT, line.codePointCount(0, line.length())))) + "…";
  }
}
