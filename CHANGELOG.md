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
- Add an automated fast-flight watchdog repro (protocol bot + RCON teleport storm, fresh world each run, loud crawl/kill verdict).
- Add a repeatable compatibility matrix (`tools/freebuff/qa/compat_matrix.py`): fresh-world boot + scripted session (bot join/walk/place/break, RCON setblock, fresh-land teleport, TPS sample, `/folia status`, clean stop) for FabricFolia + Fabric API 0.161.2+26.2 plus Lithium, Krypton, FerriteCore, Carpet, Spark, Chunky, C2ME and VMP — 9/9 pass with staging on. `COMPATIBILITY.md` rewritten as that tested matrix with a not-tested section.
- Add an opt-in per-tick movement chunk budget (`gameplay.move-chunk-budget`, default off; `gameplay.move-chunks-per-tick`, default 16) that refuses unbudgeted synchronous chunk generation for server-thread player movement and per-tick player physics, with a slow-generation cooldown, bounded memory (no queue; refused touches retry next tick), and an admitted/deferred/over-budget metrics line. The 300-hop teleport storm passes with the budget on (no watchdog kill, recovery TPS 20.00) and still kills with it off.
