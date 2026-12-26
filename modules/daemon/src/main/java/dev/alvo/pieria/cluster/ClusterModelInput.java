package dev.alvo.pieria.cluster;

import dev.alvo.pieria.domain.dispute.Dispute;
import java.util.List;

/**
 * Bounded, deduplicated source evidence and validated child claims for one generation attempt. {@code disputes} are the
 * open ones touching the evidence; a counterpart in one of them may lie outside the cluster and cannot be cited.
 */
public record ClusterModelInput(String title,String scope,List<ClusterRepository.Evidence> evidence,
                                List<Child> children,List<Dispute> disputes,int maxOutputTokens) {
  public record Child(String clusterId,String synthesisId,List<ClusterRepository.Claim> claims) {}
  public record Draft(String body,List<DraftClaim> claims) {}
  public record DraftClaim(String text,List<String> supports,List<String> covers) {}
}
