package dev.alvo.pieria.domain.importance;

import java.time.Instant;

/**
 * The judgement of one memory by a model or a rule. The person's corrections are kept apart, in
 * {@link Attention}, and always win.
 *
 * @param classifier    what judged it: {@code local} model, {@code rule}
 * @param model         the model that judged it, when one did: the member that served the call
 * @param generatedRole {@code primary} or {@code fallback}: the role of the member that judged it
 * @param generatedProvider the name of the provider of the member that judged it
 * @param prioritiesHash which priorities text the judgement saw
 */
public record Assessment(String memoryId, String profileId, Importance importance, Anchor anchor, String reason,
                         String classifier, String model, String generatedRole, String generatedProvider,
                         String prioritiesHash, Instant assessedAt) {
}
