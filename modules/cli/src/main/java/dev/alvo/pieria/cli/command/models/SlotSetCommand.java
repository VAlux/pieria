package dev.alvo.pieria.cli.command.models;

import dev.alvo.pieria.api.request.SlotAssignmentRequest;
import dev.alvo.pieria.api.request.SlotUpdateRequest;
import dev.alvo.pieria.api.response.SlotUpdateResponse;
import dev.alvo.pieria.api.response.SlotsResponse;
import dev.alvo.pieria.client.ModelsClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * Sets a slot's primary and/or fallback. The daemon replaces an assignment in full, so any option not
 * passed is filled from the slot's current assignment; a member not named is left out of the request,
 * which keeps it. Efforts and prices apply to the primary when {@code --primary} is given, else to
 * the fallback.
 */
@Command(name = "set", description = "Set the primary and/or fallback model of a slot.", mixinStandardHelpOptions = true)
public final class SlotSetCommand extends AbstractModelsCommand {

  @Parameters(index = "0", paramLabel = "<slot>", description = "small, big or embedding.")
  String slot;

  @Option(names = "--primary", paramLabel = "<provider>/<model>", description = "The primary model.")
  String primary;

  @Option(names = "--fallback", paramLabel = "<provider>/<model>", description = "The fallback model.")
  String fallback;

  @Option(names = "--disabled-effort", description = "Reasoning effort when thinking is off, such as none.")
  String disabledEffort;

  @Option(names = "--enabled-effort", description = "Reasoning effort when thinking is on, such as medium.")
  String enabledEffort;

  @Option(names = "--input-price", paramLabel = "<n>", description = "Price per million prompt tokens.")
  Double inputPrice;

  @Option(names = "--output-price", paramLabel = "<n>", description = "Price per million completion tokens.")
  Double outputPrice;

  @Option(names = "--acknowledge-reembed", description = "Accept that a new embedding model re-embeds every memory after a restart.")
  boolean acknowledgeReembed;

  @Override
  protected int run(ModelsClient client) {
    ModelRefs.slot(slot);
    if (primary == null && fallback == null) {
      throw new IllegalArgumentException("Give --primary, --fallback or both.");
    }
    ModelRefs.Ref primaryRef = primary == null ? null : ModelRefs.parse(primary);
    ModelRefs.Ref fallbackRef = fallback == null ? null : ModelRefs.parse(fallback);
    SlotsResponse.SlotView current = client.slots().slots().stream().filter(s -> s.slot().equals(slot)).findFirst()
      .orElseThrow(() -> new IllegalArgumentException("The daemon does not report slot '" + slot + "'."));

    SlotAssignmentRequest primaryRequest = primaryRef == null ? null
      : assignment(client, primaryRef, current.primary(), true);
    SlotAssignmentRequest fallbackRequest = fallbackRef == null ? null
      : assignment(client, fallbackRef, current.fallback(), primaryRef == null);

    SlotUpdateResponse response = client.setSlot(slot,
      new SlotUpdateRequest(primaryRequest, fallbackRequest, null, acknowledgeReembed ? Boolean.TRUE : null));
    log.info("Set slot {}.", slot);
    if (response.restartRequired()) {
      log.info("The change takes effect after a daemon restart (pending restart).");
    }
    return 0;
  }

  private SlotAssignmentRequest assignment(ModelsClient client, ModelRefs.Ref ref,
                                           SlotsResponse.AssignmentView existing, boolean useOptions) {
    String providerId = provider(client, ref.provider()).id();
    String disabled = useOptions && disabledEffort != null ? disabledEffort : existing == null ? null : existing.disabledEffort();
    String enabled = useOptions && enabledEffort != null ? enabledEffort : existing == null ? null : existing.enabledEffort();
    Double input = useOptions && inputPrice != null ? inputPrice : existing == null ? null : existing.inputPricePerMillion();
    Double output = useOptions && outputPrice != null ? outputPrice : existing == null ? null : existing.outputPricePerMillion();
    return new SlotAssignmentRequest(providerId, ref.model(), disabled, enabled, input, output);
  }
}
