package dev.alvo.pieria.cli.command.init;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Resolves host paths before assembling Linux paths, including on a Windows host. */
record OnboardPathMap(Path host, String container) {

  static List<OnboardPathMap> parse(List<String> roots) {
    List<OnboardPathMap> mappings = new ArrayList<>();
    Set<Path> seen = new HashSet<>();
    for (int i = 0; i < roots.size(); i += 2) {
      Path host = realPath(roots.get(i));
      if (!Files.isDirectory(host)) {
        throw new IllegalArgumentException("--path-map host root must be a directory: " + host);
      }
      if (!seen.add(host)) {
        throw new IllegalArgumentException("Duplicate --path-map host root: " + host);
      }
      String container = roots.get(i + 1);
      List<String> parts = new ArrayList<>();
      if (!container.startsWith("/")) {
        throw new IllegalArgumentException("--path-map container root must be an absolute Linux path: " + container);
      }
      for (String part : container.split("/")) {
        if (part.equals("..")) {
          throw new IllegalArgumentException("--path-map container root must name the mount point: " + container);
        }
        if (!part.isEmpty() && !part.equals(".")) {
          parts.add(part);
        }
      }
      mappings.add(new OnboardPathMap(host, "/" + String.join("/", parts)));
    }
    mappings.sort(Comparator.comparingInt((OnboardPathMap map) -> map.host().getNameCount()).reversed());
    return mappings;
  }

  static String translate(String root, List<OnboardPathMap> mappings) {
    Path path = realPath(root);
    for (OnboardPathMap map : mappings) {
      if (path.startsWith(map.host())) {
        StringBuilder result = new StringBuilder(map.container());
        for (Path part : map.host().relativize(path)) {
          if (!part.toString().isEmpty()) {
            if (result.charAt(result.length() - 1) != '/') {
              result.append('/');
            }
            result.append(part);
          }
        }
        return result.toString();
      }
    }
    throw new IllegalArgumentException("No --path-map covers " + root
      + ". Add a read-only Compose mount and pass --path-map <host-root> <container-root>.");
  }

  private static Path realPath(String path) {
    try {
      return Path.of(path).toRealPath();
    } catch (IOException e) {
      throw new IllegalArgumentException("Cannot resolve host path " + path + ": " + e.getMessage(), e);
    }
  }
}
