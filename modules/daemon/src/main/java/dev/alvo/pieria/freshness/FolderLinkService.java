package dev.alvo.pieria.freshness;

import dev.alvo.pieria.domain.error.NotFoundException;
import dev.alvo.pieria.domain.freshness.FolderLink;
import dev.alvo.pieria.storage.MemoryStore;
import org.springframework.stereotype.Service;

import java.util.List;

/** Ties claims to folders of a checkout, in one named profile. Only a person does this, as with every link to code. */
@Service
public class FolderLinkService {

  private final MemoryStore store;

  public FolderLinkService(MemoryStore store) {
    this.store = store;
  }

  public List<FolderLink> ofMemory(String profile, String memoryId, String asOf, String knownAsOf) {
    String profileId = profileId(profile);
    return store.folderLinks(profileId, memoryId, store.temporalSnapshot(asOf, knownAsOf));
  }

  public FolderLink.Attached attach(String profile, String memoryId, String revisionId, String repository, String path) {
    return store.attachFolder(profileId(profile), memoryId, revisionId, repository, path);
  }

  public void detach(String profile, String id) {
    store.detachFolder(profileId(profile), id);
  }

  private String profileId(String name) {
    return store.findProfile(name).orElseThrow(() -> NotFoundException.profile(name)).id();
  }
}
