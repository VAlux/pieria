package dev.alvo.pieria.cluster;

/**
 * A cluster that cannot be synthesised from what is eligible now: fewer than three eligible originals, or a
 * child synthesis it rests on is hidden or unwritten. Dormancy is a normal state, not a failure: the worker
 * clears the cluster's dirty mark and leaves its old synthesis in place, hidden by the provenance rule, until a
 * source switched back on or new evidence dirties it again. Callers outside the worker see an invalid request.
 */
public class ClusterDormantException extends IllegalArgumentException {
  public ClusterDormantException(String message) { super(message); }
}
