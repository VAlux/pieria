@AGENTS.md

## Compatibility

Pieria has no real users yet, so breaking changes are fine. Do not spend effort on backward
compatibility: no backfills or data fixes for existing rows, no keeping old API, config or schema
shapes working, no deprecation paths. A migration only has to produce the new schema. This stops
applying once real users exist; the owner will say when.
