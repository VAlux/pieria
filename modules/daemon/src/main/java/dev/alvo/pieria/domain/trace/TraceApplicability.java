package dev.alvo.pieria.domain.trace;

import dev.alvo.pieria.tools.Hash;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * When a remedy learned from traces applies. Java writes it from what it verified in the batch; the model only points at
 * the calls. A condition that isn't known is null, and constrains nothing.
 *
 * @param module   the module the command named, repository-relative
 * @param stack    the build tools the command ran, sorted
 * @param failure  the class of the failure, see {@code FailureClassifier}
 * @param role     the role the caller declared for the work, never a guess
 * @param evidence the outcome memories behind it: the failure, then the later success. Empty when nothing supports it
 */
public record TraceApplicability(String commandSignature, String module, List<String> stack, String failure, String role,
                                 List<String> evidence) {

  public static final String FIELD = "applicability";
  private static final int SCHEMA = 1;
  private static final ObjectMapper JSON = new ObjectMapper();

  /** What a request says about the work at hand, with its module already in the form the index knows. */
  public record Work(String commandSignature, String module, List<String> stack, String failure, String role) {
  }

  public TraceApplicability {
    stack = stack == null ? List.of() : stack.stream().distinct().sorted().toList();
    evidence = evidence == null ? List.of() : List.copyOf(evidence);
  }

  /** A claimed remedy whose calls don't show a failure and a later success. It can be read, never recommended. */
  public static TraceApplicability unsupported(String commandSignature) {
    return new TraceApplicability(commandSignature, null, List.of(), null, null, List.of());
  }

  /** Whether it may be recommended at all: a remedy answers a failure, so the failure must be known and shown fixed. */
  public boolean recommendable() {
    return failure != null && evidence.size() == 2;
  }

  /** Identifies the conditions, whatever the advice and its evidence, so a corrected remedy replaces the old one. */
  public String scopeDigest() {
    return evidence.isEmpty() ? "unsupported"
      : Hash.hash128(JSON.writeValueAsString(new Object[] {module, stack, failure, role}));
  }

  /**
   * The conditions {@code work} satisfies, or empty when it misses one. A field the request lacks is a miss.
   *
   * @param canonical turns a module name into the indexed path, for a remedy learned before the code was indexed
   */
  public List<String> matched(Work work, UnaryOperator<String> canonical) {
    if (!recommendable() || !commandSignature.equals(work.commandSignature) || !failure.equals(work.failure)
      || module != null && !canonical.apply(module).equals(work.module) || role != null && !role.equals(work.role)
      || !work.stack.containsAll(stack)) {
      return List.of();
    }
    List<String> matched = new ArrayList<>(List.of("command " + commandSignature, "failure " + failure));
    if (module != null) matched.add("module " + module);
    if (!stack.isEmpty()) matched.add("stack " + String.join(", ", stack));
    if (role != null) matched.add("role " + role);
    return matched;
  }

  public void writeTo(ObjectNode payload) {
    ObjectNode node = payload.putObject(FIELD);
    node.put("schema", SCHEMA);
    node.put("commandSignature", commandSignature);
    if (module != null) node.put("module", module);
    if (!stack.isEmpty()) stack.forEach(node.putArray("stack")::add);
    if (failure != null) node.put("failure", failure);
    if (role != null) node.put("role", role);
    evidence.forEach(node.putArray("evidence")::add);
  }

  /** Empty for a memory without conditions. Conditions this version can't read count as unsupported, never as none. */
  public static Optional<TraceApplicability> parse(String payload) {
    if (payload == null || !payload.contains("\"" + FIELD + "\"")) return Optional.empty();
    try {
      JsonNode node = JSON.readTree(payload).path(FIELD);
      if (node.isMissingNode()) return Optional.empty();
      String signature = text(node, "commandSignature");
      return Optional.of(signature == null || node.path("schema").asInt(0) != SCHEMA ? unsupported("")
        : new TraceApplicability(signature, text(node, "module"), texts(node, "stack"), text(node, "failure"), text(node, "role"),
          texts(node, "evidence")));
    } catch (RuntimeException e) {
      return Optional.of(unsupported(""));
    }
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isString() ? value.asString() : null;
  }

  private static List<String> texts(JsonNode node, String field) {
    List<String> values = new ArrayList<>();
    node.path(field).forEach(value -> values.add(value.asString()));
    return values;
  }
}
