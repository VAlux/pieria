package dev.alvo.pieria.wiki;

import dev.alvo.pieria.wiki.WikiData.Section;
import dev.alvo.pieria.wiki.WikiData.Subject;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Pure outline arithmetic: how far the pages moved, and how to keep an outline current without a model. */
public final class Outlines {
  private Outlines() {}

  /** One minus the Jaccard similarity of the two id sets; two empty sets do not drift. */
  public static double drift(Set<String> previous, Set<String> current) {
    Set<String> union = new HashSet<>(previous);
    union.addAll(current);
    if (union.isEmpty()) {
      return 0.0;
    }
    Set<String> common = new HashSet<>(previous);
    common.retainAll(current);
    return 1.0 - (double) common.size() / union.size();
  }

  /**
   * Drops ids that are no longer pages (and sections left empty), then places each new page in the
   * section holding its first related page, else in "Other topics", created last if missing.
   */
  public static List<Section> reconcile(List<Section> sections, List<Subject> pages, Map<String, List<String>> related) {
    Set<String> pageIds = new LinkedHashSet<>();
    pages.forEach(p -> pageIds.add(p.id()));
    List<Mutable> tree = new ArrayList<>();
    for (Section section : sections) {
      Mutable pruned = prune(section, pageIds);
      if (pruned != null) {
        tree.add(pruned);
      }
    }
    Set<String> placed = new HashSet<>();
    tree.forEach(s -> s.collect(placed));
    for (String id : pageIds) {
      if (placed.contains(id)) {
        continue;
      }
      Mutable home = null;
      for (String candidate : related.getOrDefault(id, List.of())) {
        if (pageIds.contains(candidate) && placed.contains(candidate)) {
          home = holder(tree, candidate);
          break;
        }
      }
      if (home == null) {
        home = other(tree);
      }
      home.ids.add(id);
      placed.add(id);
    }
    return tree.stream().map(Mutable::freeze).toList();
  }

  private static Mutable prune(Section section, Set<String> pageIds) {
    Mutable result = new Mutable(section.title());
    section.subjectIds().stream().filter(pageIds::contains).forEach(result.ids::add);
    for (Section child : section.sections()) {
      Mutable pruned = prune(child, pageIds);
      if (pruned != null) {
        result.children.add(pruned);
      }
    }
    return result.ids.isEmpty() && result.children.isEmpty() ? null : result;
  }

  private static Mutable holder(List<Mutable> tree, String id) {
    for (Mutable section : tree) {
      Mutable found = section.holder(id);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static Mutable other(List<Mutable> tree) {
    for (Mutable section : tree) {
      if (section.title.equals(OutlineValidator.OTHER_TOPICS)) {
        return section;
      }
    }
    Mutable created = new Mutable(OutlineValidator.OTHER_TOPICS);
    tree.add(created);
    return created;
  }

  private static final class Mutable {
    final String title;
    final List<String> ids = new ArrayList<>();
    final List<Mutable> children = new ArrayList<>();

    Mutable(String title) {
      this.title = title;
    }

    void collect(Set<String> into) {
      into.addAll(ids);
      children.forEach(c -> c.collect(into));
    }

    Mutable holder(String id) {
      if (ids.contains(id)) {
        return this;
      }
      for (Mutable child : children) {
        Mutable found = child.holder(id);
        if (found != null) {
          return found;
        }
      }
      return null;
    }

    Section freeze() {
      return new Section(title, List.copyOf(ids), children.stream().map(Mutable::freeze).toList());
    }
  }
}
