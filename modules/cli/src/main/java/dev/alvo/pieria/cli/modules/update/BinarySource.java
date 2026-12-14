package dev.alvo.pieria.cli.modules.update;

/** Resolves a local or published CLI distribution. */
public interface BinarySource {
  StagedDist resolve();

  String describe();
}
