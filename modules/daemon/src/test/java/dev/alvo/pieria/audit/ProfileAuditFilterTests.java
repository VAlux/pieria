package dev.alvo.pieria.audit;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class ProfileAuditFilterTests {

  @ParameterizedTest
  @CsvSource({
    "GET, memories, memory.list",
    "POST, context, context",
    "POST, context/expand, context.expand",
    "POST, context/deliveries/d1/ack, context.ack",
    "DELETE, context/deliveries/d1, context.release",
    "DELETE, context/sessions/s1, context.reset",
    "GET, memories/search, memory.search",
    "GET, memories/abc, memory.get",
    "DELETE, memories/abc, memory.forget",
    "GET, memories/abc/history, memory.history",
    "POST, memories/abc/revisions, memory.revise",
    "GET, sessions, session.list",
    "GET, topic-keys, topic-key.search",
    "GET, graph/neighborhood, graph.neighborhood",
    "GET, graph/entities/e1, graph.entities",
    "GET, clusters, cluster.list",
    "GET, clusters/links, cluster.links",
    "POST, clusters/c1/rename, cluster.update",
    "POST, clustering/runs, clustering.update",
    "GET, wiki/status, wiki.status",
    "POST, wiki/build, wiki.build",
    "GET, wiki/pages/p1, wiki.read",
    "POST, wiki/pages/p1/write, wiki.write",
    "GET, config/detail, config.detail",
    "PUT, '', profile.create",
    "PATCH, '', profile.update",
    "DELETE, '', profile.delete",
    "POST, sleep/async, sleep.async",
    "GET, sleep, sleep.status",
    "GET, sleep/runs, sleep.runs",
    "GET, freshness, dependency.list",
    "GET, dependencies/targets, dependency.targets",
    "GET, dependencies/suggestions, dependency.suggestions",
    "POST, dependencies, dependency.link",
    "POST, dependencies/dismissals, dependency.dismiss",
    "POST, dependencies/d1/review, dependency.review",
    "GET, memories/m1/dependencies, dependency.read",
    "POST, memories/m1/dependencies, dependency.create"
  })
  void namesConsoleOperations(String method, String rest, String expected) {
    assertThat(ProfileAuditFilter.operation(method, rest)).isEqualTo(expected);
  }
}
