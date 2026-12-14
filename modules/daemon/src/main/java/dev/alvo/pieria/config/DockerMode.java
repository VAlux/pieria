package dev.alvo.pieria.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Compose deployment settings. The loopback request filter applies in both modes. */
@Component
public record DockerMode(@Value("${pieria.daemon.docker-mode:false}") boolean enabled) {
  public static final String BIND_ADDRESS = "0.0.0.0";
  public static final String RESTART_COMMAND = "docker compose restart daemon";
}
