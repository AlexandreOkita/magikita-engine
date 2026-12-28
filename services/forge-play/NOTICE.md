# Forge

This directory contains an experimental GPL human-controller service under
`bridge/`, written for DeckBench on 2026-11-04. It reuses Forge's
`PlayerControllerHuman` through a headless `IGuiGame` adapter. It is **not yet a
complete playable Team-Up service** and is not connected to the public lobby.
New Java adapter and test files are GPL-3.0-or-later, as indicated by their SPDX
headers. Unsupported decisions stop the session instead of making automatic choices.

- Forge: https://github.com/Card-Forge/forge
  - Release tag `forge-2.0.16`, revision 583714b8bfbd9cb04f8bc39ad95861190caf7691. The image applies
    [performance patches](forge-patches/README.md) to `forge-core`, `forge-game` and `forge-ai` under the same GPL-3.0
    license as Forge. The diffs in `distribution/forge-patches/` list every modified file.
    The patched source stays in `/opt/forge-source/forge`.
    `--build-arg FORGE_PATCHES=0` builds Forge unmodified.
  - Until 2026-11-11 the bridge built Forge 2.0.13 with the public Endstep patch series
    (https://github.com/Neur0nz/endstep-forge-patches). None of it was in use: the SharedLibrary
    variant was never enabled and each JVM hosts one match.
- License: GNU GPL v3; preserve applicable upstream notices and any later-version permissions on individual files.

No Endstep code is included. Sources are downloaded to an
ignored isolated checkout by `scripts/forge-play-prepare.ts`. Preserve original
copyright notices. Any Forge-derived adapter distributed here must carry the
applicable GPL license and modification notices.

The browser's engine (`wasm/`) is this same Forge and bridge, compiled to WebAssembly. The source of the deployed
versions is released at https://github.com/AlexandreOkita/magikita-engine.

Before shipping a JAR/container, bundle the exact corresponding source,
adapter sources, build/install scripts, this notice and LICENSE.
Provide source access alongside binaries, without additional restrictions.
See docs/play-2v2.md for implementation status and distribution requirements.
