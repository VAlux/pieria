package dev.alvo.pieria.cli.modules.stack;

import java.nio.file.Path;
import java.util.List;

/** A {@code pieria} Compose project Docker already knows about, from {@code docker compose ls}. */
public record ExistingProject(String status, List<Path> configFiles) {

  public ExistingProject {
    status = status == null ? "" : status;
    configFiles = List.copyOf(configFiles);
  }

  /** The directory the project runs from: that of its first Compose file, or {@code null}. */
  public Path directory() {
    return configFiles.isEmpty() ? null : configFiles.getFirst().toAbsolutePath().getParent();
  }

  public boolean running() {
    return status.startsWith("running");
  }

  /** Whether the project runs from {@code dir}, so this CLI already manages it. */
  public boolean managedBy(Path dir) {
    Path own = directory();
    return own != null && own.normalize().equals(dir.toAbsolutePath().normalize());
  }
}
