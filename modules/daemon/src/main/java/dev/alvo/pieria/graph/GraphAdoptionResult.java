package dev.alvo.pieria.graph;

/**
 * Tally of a graph-adoption run.
 *
 * @param memoriesScanned orphans examined (all now stamped {@code graph_adopted_at})
 * @param memoriesAdopted of those, how many yielded at least one entity/edge and joined the graph
 * @param entitiesAdded   entities extracted across the run (including pre-existing upserts)
 * @param edgesAdded      edges (triples) extracted across the run
 */
public record GraphAdoptionResult(int memoriesScanned, int memoriesAdopted, int entitiesAdded, int edgesAdded) {

  public static final GraphAdoptionResult EMPTY = new GraphAdoptionResult(0, 0, 0, 0);

  public GraphAdoptionResult plus(GraphAdoptionResult other) {
    return new GraphAdoptionResult(memoriesScanned + other.memoriesScanned,
      memoriesAdopted + other.memoriesAdopted, entitiesAdded + other.entitiesAdded,
      edgesAdded + other.edgesAdded);
  }
}
