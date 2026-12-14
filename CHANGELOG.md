# Changelog

## Unreleased

- Move global scheduler callbacks onto the Minecraft server thread after region-worker quiescence.
- Make global scheduler submission reject after shutdown and measure delayed tasks in server ticks.
- Prevent workers from starting queued tasks after shutdown begins and expose abandoned-task accounting.
- Correct chunk-regionization patch configuration and apply scheduler/ownership-index toggles to each world scheduler.
- Make staged queue batches target one chunk and redistribute them during region splits.
- Remove the staged-round overload path that discarded simulation bodies.
- Add a standalone Maven-published API module, API tests, and API guide.
- Replace unconditional stable publication with hashed release candidates and an explicit production evidence gate.
- Mark experimental regionized gameplay and player connection staging as opt-in by default.
- Clarify project status, compatibility limits, operator commands, configuration, and contributor guidance.
- Capture crawl (`stall-crawl-*.log`) and watchdog-drift (`stall-drift-*.log`) burn-site dumps with measured top frames; diagnostics only, no watchdog or gameplay changes.
- Add an automated fast-flight watchdog repro (protocol bot + RCON teleport storm, fresh world each run, loud crawl/kill verdict) and a repeatable compatibility matrix (`tools/freebuff/qa/compat_matrix.py`) that boots each mod combination on a fresh world, plays a scripted session, and fails loudly with the mod name and the exact error.
- Fixed the server dying when flying fast into new land. The server used to stall inside chunk generation until the watchdog killed it. A new opt-in setting, `gameplay.move-chunk-budget` (off by default), caps how much chunk-loading work player movement can demand per tick; extra travel waits for loading instead of killing the server. A second setting, `gameplay.move-chunks-per-tick` (default 16), sizes the cap. A 300-hop teleport storm into fresh land now passes with the budget on (TPS recovers to 20.00) and still kills with it off, proving the setting is what fixes it.
- Tested FabricFolia against 9 popular server mods on Minecraft 26.2 (Fabric Loader 0.19.3, Fabric API 0.161.2): Lithium, Krypton, FerriteCore, Carpet, Spark, Chunky, C2ME and VMP, plus a mod-free baseline. All 9 pass: clean boot with no errors, a scripted play session, and full speed afterwards. See COMPATIBILITY.md for the exact versions and the limits of what was tested.
