package dev.alvo.pieria.client;

import dev.alvo.pieria.config.model.DaemonOverrides;
import dev.alvo.pieria.config.toml.ConfigCodec;

import java.time.Duration;

public final class ConfigClient {
  private final DaemonTransport transport;

  ConfigClient(DaemonTransport transport) {
    this.transport = transport;
  }

  public ConfigClient(String baseUrl) {
    this(new DaemonTransport(baseUrl));
  }

  public ConfigClient(String baseUrl, ClientIdentity identity) {
    this(new DaemonTransport(baseUrl, identity));
  }

  private String path(String profile) {
    return "/v1/profiles/" + DaemonTransport.segment(profile) + "/config";
  }

  public DaemonOverrides get(String profile) {
    return transport.parseConfig(transport.get(path(profile), Duration.ofSeconds(10)), DaemonOverrides.class);
  }

  public DaemonOverrides put(String profile, DaemonOverrides overrides) {
    return transport.parseConfig(
      transport.put(path(profile), overrides, Duration.ofSeconds(10), true),
      DaemonOverrides.class);
  }

  /**
   * Replaces the space's overrides with those of a config file. Whether the space counts usage stays as it is: that is the
   * person's choice, and the file may have come with a checkout.
   */
  public DaemonOverrides sync(String profile, DaemonOverrides file) {
    DaemonOverrides.Usage usage = get(profile).usage();
    boolean counts = usage != null && Boolean.TRUE.equals(usage.enabled());
    return put(profile, new DaemonOverrides(file.ingestion(), file.retrieval(), file.wiki(), file.sleep(), file.importance(),
      counts ? usage : null));
  }

  public String toJson(DaemonOverrides overrides) {
    return ConfigCodec.toJson(overrides);
  }
}
