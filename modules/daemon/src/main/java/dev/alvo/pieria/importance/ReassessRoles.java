package dev.alvo.pieria.importance;

import dev.alvo.pieria.model.slots.SlotRole;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The member of the small slot a running re-assess asked to judge its spaces, by space. The
 * background worker reads it while it drains the queue the re-assess filled, so the role travels
 * with the re-assess and ends with it. It is held in memory only: a re-assess ends with the daemon.
 */
@Component
public class ReassessRoles {

  private final ConcurrentHashMap<String, SlotRole> roles = new ConcurrentHashMap<>();

  /** Ask for {@code role} to judge {@code profileIds}; a null role asks for nothing. */
  void force(Collection<String> profileIds, SlotRole role) {
    if (role != null) {
      profileIds.forEach(id -> roles.put(id, role));
    }
  }

  /** Stop asking for a member for {@code profileIds}. */
  void release(Collection<String> profileIds) {
    profileIds.forEach(roles::remove);
  }

  /** The role asked for {@code profileId}, or null when the slot chooses. */
  SlotRole forProfile(String profileId) {
    return roles.get(profileId);
  }
}
