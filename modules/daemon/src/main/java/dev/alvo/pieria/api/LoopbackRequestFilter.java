package dev.alvo.pieria.api;

import dev.alvo.pieria.config.LocalDaemonBinding;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;

/**
 * Refuses requests a web page could have sent to a daemon listening on loopback. Any site open in the
 * user's browser can aim requests at localhost, and this API installs and runs programs. A DNS-rebound
 * name still arrives in {@code Host}, and a cross-site request carries {@code Origin}, so both must
 * name a loopback address. Clients outside a browser send no {@code Origin}.
 *
 * <p>Applies to every path.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LoopbackRequestFilter extends OncePerRequestFilter {

  private static final String REFUSAL =
    "{\"error\":\"forbidden\",\"message\":\"this daemon only accepts requests addressed to its loopback name\"}";

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws ServletException, IOException {
    if (!(hostAllowed(request.getHeader("Host")) && originAllowed(request.getHeader("Origin")))) {
      response.setStatus(HttpServletResponse.SC_FORBIDDEN);
      response.setContentType(MediaType.APPLICATION_JSON_VALUE);
      response.setCharacterEncoding(StandardCharsets.UTF_8);
      response.getWriter().write(REFUSAL);
      return;
    }
    chain.doFilter(request, response);
  }

  private static boolean hostAllowed(String header) {
    return header == null || LocalDaemonBinding.isLoopbackHost(withoutPort(header.strip()));
  }

  private static boolean originAllowed(String header) {
    if (header == null) {
      return true;
    }
    try {
      String host = new URI(header.strip()).getHost();
      return host != null && LocalDaemonBinding.isLoopbackHost(host);
    } catch (URISyntaxException e) {
      return false;
    }
  }

  private static String withoutPort(String authority) {
    int end = authority.startsWith("[") ? authority.indexOf(']') + 1 : authority.indexOf(':');
    return end <= 0 ? authority : authority.substring(0, end);
  }

}
