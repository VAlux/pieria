package dev.alvo.pieria.client;

import dev.alvo.pieria.api.response.AssessmentStatusResponse;
import dev.alvo.pieria.api.response.NowResponse;
import dev.alvo.pieria.api.response.ReassessResponse;

import java.time.Duration;
import java.util.Map;

/** Client for the Now view and the importance assessment: read the groups, read progress, re-assess. */
public final class ImportanceClient {
  private final DaemonTransport transport;

  ImportanceClient(DaemonTransport transport) {
    this.transport = transport;
  }

  public ImportanceClient(String baseUrl) {
    this(new DaemonTransport(baseUrl));
  }

  public ImportanceClient(String baseUrl, ClientIdentity identity) {
    this(new DaemonTransport(baseUrl, identity));
  }

  /** Read the Now view; every argument but {@code profile} is optional and sent only when non-null. */
  public NowResponse now(String profile, String asOf, Integer group, Integer limit, String cursor) {
    String path = DaemonTransport.withQuery(
      "/v1/profiles/" + DaemonTransport.segment(profile) + "/now",
      "asOf", asOf,
      "group", group == null ? null : String.valueOf(group),
      "limit", limit == null ? null : String.valueOf(limit),
      "cursor", cursor);
    return transport.parse(transport.get(path, Duration.ofSeconds(10)), NowResponse.class);
  }

  /** How many memories wait for, failed, and can take an assessment, and the running re-assess if any. */
  public AssessmentStatusResponse status(String profile) {
    String path = "/v1/profiles/" + DaemonTransport.segment(profile) + "/assessment/status";
    return transport.parse(transport.get(path, Duration.ofSeconds(10)), AssessmentStatusResponse.class);
  }

  /** Start a re-assess task (or learn the one already running); returns the body of the 202. */
  public ReassessResponse reassess(String profile) {
    String path = "/v1/profiles/" + DaemonTransport.segment(profile) + "/assessment/reassess";
    return transport.parse(transport.post(path, Map.of(), Duration.ofSeconds(10)), ReassessResponse.class);
  }
}
