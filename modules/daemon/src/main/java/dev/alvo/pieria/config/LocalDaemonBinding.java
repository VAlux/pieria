package dev.alvo.pieria.config;

import org.springframework.boot.web.server.AbstractConfigurableWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;

import java.net.InetAddress;

/** Validates the effective bind address after Spring applies its server properties. */
@Component
public class LocalDaemonBinding implements WebServerFactoryCustomizer<AbstractConfigurableWebServerFactory>, Ordered {

  private final DockerMode docker;

  public LocalDaemonBinding(DockerMode docker) {
    this.docker = docker;
  }

  @Override
  public int getOrder() {
    return LOWEST_PRECEDENCE;
  }

  @Override
  public void customize(AbstractConfigurableWebServerFactory factory) {
    if (docker.enabled()) {
      factory.setAddress(InetAddress.ofLiteral(DockerMode.BIND_ADDRESS));
      return;
    }
    InetAddress address = factory.getAddress();
    if (address == null || !address.isLoopbackAddress()) {
      throw new IllegalArgumentException("'server.address' must be a loopback address in local mode");
    }
  }

  static void requireLoopbackHost(String host) {
    if (!isLoopbackHost(host.strip())) {
      throw new IllegalArgumentException("'pieria.daemon.host' must be a loopback address in local mode");
    }
  }

  /** Recognizes the loopback name and numeric addresses without resolving arbitrary hostnames. */
  public static boolean isLoopbackHost(String host) {
    if (host.equalsIgnoreCase("localhost")) {
      return true;
    }
    try {
      return InetAddress.ofLiteral(host).isLoopbackAddress();
    } catch (IllegalArgumentException e) {
      return false;
    }
  }
}
