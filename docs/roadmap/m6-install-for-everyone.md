# M6 — Install for everyone

- **Status:** proposed; not yet confirmed by the owner
- **Depends on:** [M0](m0-direction-and-groundwork.md) (developer pack off by default, plain
  language). It's best after [M5](m5-personal-connectors.md), when there's a full product to
  install.
- **Roadmap:** [README](README.md)

## Goal

A person who has never opened a terminal can install Pieria, set it up, connect their first
sources and use it.

## Why

Today installation means:

1. `curl … | bash` or `irm … | iex`;
2. a per-user background service;
3. installing Ollama and pulling models by hand;
4. using the `pieria` CLI for several tasks.

See the [README's installation section](../../README.md#installation). Every one of these steps
loses a non-developer.

## Scope

- **A desktop app:** a menu-bar or tray icon plus a window that hosts the console. It starts and
  stops the daemon and shows its health. It covers the three release targets: macOS aarch64,
  Linux x86_64 and Windows x86_64.
- **A setup wizard on first start:**
  - choose models: local (detect or install Ollama, pull the models with progress) or a hosted
    provider with a pasted key;
  - create the first spaces;
  - connect the first sources;
  - set each space's privacy policy ([M4](m4-privacy-controls.md)).
- **Everything a person needs is in the console.** Onboarding, sleep and sources already are. Updates
  move there too. The CLI stays for developers.
- **Signed and notarized builds** and automatic updates.

## Out of scope

- A phone app. Phone access is parked until after this milestone (roadmap
  [Parked and dropped](README.md#parked-and-dropped)).
- App stores.

## Exit criteria

- On a clean machine of each target platform, a non-developer goes from download to a working Now
  screen with no terminal, observed in at least one real session.
- Uninstall removes the app and the service and asks before deleting data.

## Builds on

- [`packaging/`](../../packaging/): `install.sh`, `install.ps1`, service registration, native
  libraries
- [Windows support](../WINDOWS_SUPPORT.md)
- The CLI's `update` command
  ([`modules/cli/src/main/java/dev/alvo/pieria/cli/command/update/`](../../modules/cli/src/main/java/dev/alvo/pieria/cli/command/update/))

## Sub-plans

| Sub-plan | Status | Link |
|---|---|---|
| Desktop shell and setup wizard (design) | not started | — |

## Open questions

- **Which desktop shell?** A system webview wrapper or a native shell. Decide in the design, for
  size, signing and native-image fit.
- **Should the wizard offer to bundle a small local model?** That avoids a separate Ollama install.
