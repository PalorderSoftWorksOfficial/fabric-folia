# Compatibility

## Pinned build target

| Component | Constraint |
|---|---|
| Minecraft | 26.2 |
| Fabric Loader | 0.19.3 or newer |
| Fabric API | Built against 0.161.0+26.2; metadata minimum `>=0.160.0+26.2` |
| Java | 25 or newer |

These are the build and metadata constraints in `gradle.properties` and `fabric/src/main/resources/fabric.mod.json`. They are not a claim that every version combination, modpack, or workload has passed a soak test.

The mod is server-side only (`"environment": "server"`). It is not a Bukkit/Paper plugin, does not provide the Folia plugin API, and does not make Bukkit plugins work on Fabric.

## Version currency (checked 2026-12-14)

- Minecraft 26.4 exists; this mod targets 26.2 only. Nothing below was tested on 26.4.
- Newest Fabric Loader is 0.20.1; this repo pins 0.19.3 (via Loom) and the matrix below ran on 0.19.3. Loader 0.20.x is untested with this mod.
- Newest Fabric API for 26.2 is 0.161.2+26.2, and the matrix below ran on exactly that build. The mod's metadata minimum (`>=0.160.0+26.2`) is satisfied by it.

## Tested matrix (2026-12-14, commit `2f48481`)

Nine boots, one per row, each with FabricFolia + Fabric API 0.161.2+26.2 + (for non-baseline rows) the named mod. Full log per row in the run output of `tools/freebuff/qa/compat_matrix.py`.

What every row did: fresh world, boot to `Done (` with zero mixin errors and `Fabric Folia is ready`, protocol-bot join + walk + place + break, RCON `setblock`/`tp` to fresh land, TPS sample via `time query gametime` deltas, `/folia status`, clean RCON stop with ports released.

Effective flags for every row (dev run config, recorded by the harness — staging was ON, not the default-off profile):
`stage-player-path=false, move-chunk-budget=false, regionized-gameplay=true, regionized-random-ticks=true, enabled=true`.

| Mod | Tested version | Result | TPS after fresh-land teleport |
|---|---|---|---|
| (baseline: FabricFolia + Fabric API only) | FAPI 0.161.2+26.2 | PASS | 20.00 |
| Lithium | mc26.2-0.25.3-fabric | PASS | 20.00 |
| Krypton | 0.3.1 | PASS | 20.00 |
| FerriteCore | 9.0.0-fabric | PASS | 20.00 |
| Carpet | 26.2 (`fabric-carpet-26.2+v260616`) | PASS | 20.08 |
| Spark | 1.10.199-fabric | PASS | 20.00 |
| Chunky | 1.5.116 | PASS | 20.00 |
| C2ME | 0.4.2-alpha.0.73+26.2 | PASS | 20.08 |
| VMP | 0.2.0+beta.7.236+26.2 | PASS | 20.00 |

No row needed a patch flag changed: all combinations pass with the flags above. No mixin conflicts were found, so no compat fixes were needed. C2ME's loader log lists its submodules (`c2me-base`, `c2me-client-uncapvd`, `c2me-fixes-chunkio-threading-issues`, …) loading normally alongside the engine.

Run it yourself with one command (downloads any missing jars from the pinned Modrinth URLs, then boots each combination in turn):

```
py -3 tools/freebuff/qa/compat_matrix.py
```

A row fails loudly (`COMPAT_FAIL <mod>: <exact error>`) and the run exits nonzero if any row fails.

## Not tested (do not treat as supported)

- Mod combinations (two or more of the above together), full modpacks, or any mod not in the table.
- Client-side-only mods.
- The default-off profile (all gameplay staging disabled) — the matrix ran with regionized gameplay and random ticks on.
- Any version other than the exact ones named above, including Loader 0.20.x and Minecraft 26.3/26.4.
- Long soaks, heavy entity counts, portals, respawn under load, explosions, or redstone contraptions with these mods installed.

## Prior per-mod notes

`docs/compatibility/` holds older per-mod notes for C2ME, FerriteCore, Krypton, Lithium, ScalableLux and VMP. Each note is evidence for the exact versions and scenario it names (September 2026 builds, e.g. Fabric API 0.160.0+26.2). It is not a current certification and does not extend to the versions in the table above — the table supersedes those notes where they overlap.

## What compatibility means here

Fabric-Folia ships with gameplay staging disabled. In the default profile the engine, region ownership services, diagnostics and API are initialized, but entity (including item entities), block-entity, scheduled-tick, random-tick and player-physics bodies run on vanilla's server thread. Compatibility risk rises only when an operator enables one of the staged paths.

| Profile | Execution model | Evidence status |
|---|---|---|
| Default (`general.enabled: true`, gameplay staging off) | Vanilla gameplay execution plus engine diagnostics and safe optimization patches | Automated tests only; live active-player verification still required |
| `general.regionized-gameplay: true` with entity/chunk patch gates enabled | Selected entity, block-entity and scheduled-tick bodies staged to region workers | Matrix above (9 combos, scripted session each) |
| `general.regionized-random-ticks: true` | Random-tick and precipitation bodies staged | Covered by the same matrix rows (random ticks were on) |
| `gameplay.stage-player-path: true` | Player connection tick and packet handling re-homed | Enabled during the 2026-11-16 smoke boot with no players connected; otherwise unvalidated |

No release matrix exists for any full modpack. Do not describe compatibility as "verified" for a mod or modpack unless the exact combination has been tested for the exact commit and versions in use.

## Known runtime handling

| Interaction | Behavior | Limit |
|---|---|---|
| C2ME detected | If `general.regionized-random-ticks` is also enabled, the random-tick slice is suppressed for the session and vanilla random ticks run instead | Suppression is not a compatibility claim for C2ME's other hooks |
| Lithium detected | `patches.minecraft.entity-collision-optimization` is force-disabled; vanilla or Lithium collision behavior applies | Other staged paths are unaffected; the matrix row above covers the tested versions only |

Fabric Loader enforces the metadata minimum for Fabric API before startup, but a newer API line can still change hook behavior. Check the startup log and `/folia status` for the effective state.

## Risk classes for undeclared mods

Audit for these before enabling regionized gameplay:

- Code that assumes `MinecraftServer.isSameThread()` or a specific thread name.
- Static mutable caches, `ThreadLocal` state, or lazy initialization not designed for concurrent region workers.
- Direct `PlayerList`, scoreboard, advancement, or global server-state mutation from entity or block-entity tick code.
- Synchronous chunk loading or unloaded-chunk access from tick code.
- Custom schedulers, executors, or `synchronized` waits that can block a region worker.
- Mixins or event handlers that replace the same vanilla instruction sequence Fabric-Folia targets.

Region ownership checks (`threads.thread-check-mode`) can expose some violations in a disposable world. They cannot prove a third-party mod is thread-safe, and `OFF` hides ownership bugs rather than fixing them.

## Not implemented or not region-safe

- Player login placement.
- Portal search and creation on the origin side; only the teleport transition is routed.
- Explosion block and entity damage across region boundaries. Explosions triggered from a staged body execute in that body's region context.
- Direct `PlayerList.respawn` callers from other mods and destination-region placement.
- Per-region redstone time, per-region chunk state ownership, and independent per-region world ticks.
- Region-aware redstone, hopper and other multi-block contraption semantics that span regions. Only the vanilla containers that remain server-thread-owned are serialized.

## Testing a modpack

1. Back up the world and test on a disposable copy.
2. Boot with all staged paths disabled and confirm the server reaches `Done (` with no mixin errors.
3. Run `/folia health`, `/folia status`, `/folia compat` and record the versions.
4. Enable one staged path at a time, starting with `general.regionized-gameplay`.
5. Exercise entity-heavy areas, chunk load/unload, teleport, respawn, portals, explosions, redstone, save and restart.
6. Record TPS from `time query gametime` deltas rather than log warning cadence.
7. Keep player connection staging off unless the player path has been tested separately.

Removing or updating any mod, Minecraft, Fabric Loader, or Fabric API version invalidates the result.
