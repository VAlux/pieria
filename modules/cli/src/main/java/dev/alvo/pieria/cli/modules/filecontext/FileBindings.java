package dev.alvo.pieria.cli.modules.filecontext;

import dev.alvo.pieria.tools.io.FileOps;
import dev.alvo.pieria.tools.os.AppDirs;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * The {@link FileBinding}s of this user, in one file under the user's own configuration. It never lies in a repository, so
 * a checkout cannot switch itself on, choose the profile it reads or name another daemon.
 */
public final class FileBindings {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final Path file;

  public FileBindings(Path file) {
    this.file = file;
  }

  public static FileBindings ofUser() {
    return new FileBindings(AppDirs.defaultConfigDir(AppDirs.defaultDataRoot()).resolve("file-context.json"));
  }

  /** @throws IOException when the file exists and cannot be read, so that a write never replaces what it could not see */
  public List<FileBinding> all() throws IOException {
    if (!Files.exists(file)) {
      return List.of();
    }
    try {
      List<FileBinding> bindings = new ArrayList<>();
      for (JsonNode node : JSON.readTree(Files.readString(file)).path("bindings")) {
        bindings.add(new FileBinding(Path.of(node.required("root").asString()), node.required("harness").asString(),
          node.required("profile").asString(), node.required("repository").asString(), node.required("daemonUrl").asString(),
          Math.clamp(node.required("timeoutMs").asInt(), 1, FileBinding.MAX_TIMEOUT_MS)));
      }
      return bindings;
    } catch (RuntimeException e) {
      throw new IOException("cannot read " + file + ": " + e.getMessage(), e);
    }
  }

  /** The innermost checkout around {@code directory}. Empty when two bindings claim it, because neither can be preferred. */
  public Optional<FileBinding> around(Path directory, String harness) throws IOException {
    Path real = directory.toRealPath();
    List<FileBinding> around = all().stream().filter(b -> b.harness().equals(harness) && real.startsWith(b.root()))
      .sorted(Comparator.comparingInt((FileBinding b) -> b.root().getNameCount()).reversed()).toList();
    return around.isEmpty() || around.size() > 1 && around.get(1).root().equals(around.getFirst().root()) ? Optional.empty()
      : Optional.of(around.getFirst());
  }

  /** Replaces what the same checkout and harness had. */
  public void put(FileBinding binding) throws IOException {
    List<FileBinding> kept = without(binding.root(), binding.harness());
    kept.add(binding);
    write(kept);
  }

  /** Whether there was anything to remove. */
  public boolean remove(Path root, String harness) throws IOException {
    List<FileBinding> kept = without(root, harness);
    if (kept.size() == all().size()) {
      return false;
    }
    write(kept);
    return true;
  }

  private List<FileBinding> without(Path root, String harness) throws IOException {
    return new ArrayList<>(all().stream().filter(b -> !b.root().equals(root) || !b.harness().equals(harness)).toList());
  }

  private void write(List<FileBinding> bindings) throws IOException {
    var document = JSON.createObjectNode();
    ArrayNode list = document.putArray("bindings");
    for (FileBinding b : bindings) {
      list.addObject().put("root", b.root().toString()).put("harness", b.harness()).put("profile", b.profile())
        .put("repository", b.repository()).put("daemonUrl", b.daemonUrl()).put("timeoutMs", b.timeoutMs());
    }
    // A hook may read at any moment, so the file is replaced whole.
    Path next = file.resolveSibling(file.getFileName() + ".new");
    FileOps.writeFile(next, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(document) + "\n");
    Files.move(next, file, StandardCopyOption.REPLACE_EXISTING);
  }
}
