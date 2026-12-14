/*
 * Fabric-Folia — regionized multithreaded execution for vanilla Minecraft.
 * Copyright 2026 Palorder Softworks. Apache-2.0 — see LICENSE.
 */

package com.palordersoftworks.fabricfolia.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * The typed schema of Fabric-Folia's configuration (spec section 11).
 *
 * <p><strong>Design:</strong> each option is an {@link Option} carrying its key,
 * type, default, validator, and the full documentation comment that appears in
 * the generated file. The schema is the single source of truth: the default file
 * is <em>generated from it</em>, values are validated against it, and unknown
 * keys are detected by diffing against it. Adding a config option is adding one
 * Option — documentation cannot drift from behavior because it is the same data.</p>
 *
 * <p><strong>Minimum option set (spec 11):</strong> enabled, region section size,
 * worker threads (with auto), thread-check mode, debug/profiling/metrics toggles.
 * No tuning knobs beyond what the implementation actually uses — options appear
 * only when a real administrator-relevant knob emerges.</p>
 */
public final class ConfigSchema {

	/** The current config-version. Bump on schema change; migrations map older versions. */
	public static final int CURRENT_VERSION = 2;

	// Key name constants — used by schema definition, loader, migration, and save.
	public static final String KEY_ENABLED = "general.enabled";
	public static final String KEY_RANDOM_TICKS = "general.regionized-random-ticks";
	public static final String KEY_GAMEPLAY = "general.regionized-gameplay";
	public static final String KEY_SECTION_SIZE = "regions.region-section-size";
	public static final String KEY_WORKER_THREADS = "threads.worker-threads";
	public static final String KEY_THREAD_CHECK = "threads.thread-check-mode";
	public static final String KEY_DEBUG = "diagnostics.debug";
	public static final String KEY_DEBUG_LOGGING = "diagnostics.debug-logging";
	public static final String KEY_PROFILING = "diagnostics.profiling";
	public static final String KEY_METRICS = "diagnostics.metrics";
	public static final String KEY_WATCHDOG = "diagnostics.watchdog";
	public static final String KEY_PLAYER_PATH = "gameplay.stage-player-path";
	public static final String KEY_MOVE_CHUNK_BUDGET = "gameplay.move-chunk-budget";
	public static final String KEY_MOVE_CHUNKS_PER_TICK = "gameplay.move-chunks-per-tick";
	public static final String KEY_PATCHES_ENABLED = "patches.enabled";
	public static final String KEY_OVERRIDE_VANILLA = "patches.override-vanilla";
	public static final String KEY_PATCH_ENTITY_TICK = "patches.minecraft.entity-tick-optimization";
	public static final String KEY_PATCH_CHUNK_TICK = "patches.minecraft.chunk-tick-optimization";
	public static final String KEY_PATCH_RANDOM_TICK = "patches.minecraft.random-tick-optimization";
	public static final String KEY_PATCH_PACKET_DISPATCH = "patches.network.packet-dispatch";
	public static final String KEY_PATCH_ALLOCATION_REDUCTION = "patches.network.allocation-reduction";
	public static final String KEY_PATCH_CHUNK_REGIONIZATION = "patches.fabricfolia.chunk-regionization";
	public static final String KEY_PATCH_REGION_LOOKUP = "patches.fabricfolia.region-lookup";
	public static final String KEY_PATCH_SCHEDULER_DISPATCH = "patches.fabricfolia.scheduler-dispatch";
	public static final String KEY_PATCH_TASK_QUEUE = "patches.fabricfolia.task-queue";
	public static final String KEY_PATCH_ENTITY_COLLISION_OPT = "patches.minecraft.entity-collision-optimization";
	public static final String KEY_PATCH_HARD_HITBOX_COLLISION = "patches.minecraft.hard-hitbox-entity-collision";
	public static final String KEY_GPU_ENABLED = "gpu.enabled";
	public static final String KEY_GPU_DEVICE = "gpu.device";
	public static final String KEY_GPU_VERIFY = "gpu.verify-on-boot";
	public static final String KEY_VERSION = "config-version";
	public static final String KEY_SERVER_BRAND = "general.server-brand";
	public static final String KEY_SERVER_BRAND_NAME = "general.server-brand-name";

	private final Map<String, Option<?>> options = new LinkedHashMap<>();

	private ConfigSchema() {
		define();
	}

	/** @return the schema singleton. */
	public static ConfigSchema get() {
		return Holder.INSTANCE;
	}

	private static final class Holder {
		static final ConfigSchema INSTANCE = new ConfigSchema();
	}

	/** A single configuration option: identity, typing, validation, documentation. */
	public static final class Option<T> {
		private final String key;
		private final Class<T> type;
		private final T defaultValue;
		private final Function<T, T> validator;
		private final String[] commentLines;

		Option(String key, Class<T> type, T defaultValue,
		       Function<T, T> validator, String[] commentLines) {
			this.key = Objects.requireNonNull(key, "key");
			this.type = Objects.requireNonNull(type, "type");
			this.defaultValue = Objects.requireNonNull(defaultValue, "defaultValue");
			this.validator = Objects.requireNonNull(validator, "validator");
			this.commentLines = Objects.requireNonNull(commentLines, "commentLines");
		}

		public String key() {
			return key;
		}

		public Class<T> type() {
			return type;
		}

		public T defaultValue() {
			return defaultValue;
		}

		public String[] commentLines() {
			return commentLines.clone();
		}

		/**
		 * Validates an already type-resolved value.
		 *
		 * @throws ConfigException on validator rejection
		 */
		T validate(T value) {
			return validator.apply(value);
		}
	}

	private static <T> Option<T> opt(String key, Class<T> type, T def,
	                                 Function<T, T> validator, String[] comment) {
		return new Option<>(key, type, def, validator, comment);
	}

	private void define() {
		add(opt(KEY_ENABLED, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"Master switch for loading the Fabric-Folia engine and runtime integration.",
				"",
				"When false, the engine does not attach worlds, run region schedulers,",
				"or install its gameplay interception runtime; all patches resolve inactive",
				"and vanilla execution remains.",
				"When true, the engine and its region-ownership services are initialized.",
				"This does NOT enable staged entity or block-entity gameplay by itself.",
				"",
				"Feature-specific execution gates remain independent:",
				"  general.regionized-gameplay (default false)",
				"  general.regionized-random-ticks (default false)",
				"  gameplay.stage-player-path (default false)",
				"",
				"Default: true",
				"Valid values: true, false",
				"Restart required: yes."
		}));

		add(opt(KEY_SERVER_BRAND, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"Controls whether Fabric-Folia overrides the Minecraft server brand.",
				"",
				"What it does:",
				"  When true, getServerModName() returns the configured server-brand-name.",
				"  When false, Fabric-Folia does not modify the server brand and",
				"  Minecraft's normal server brand is returned.",
				"",
				"Default: true",
				"Valid values: true, false",
				"Performance: no measurable impact.",
				"Compatibility: disabling this restores vanilla server branding.",
				"Restart required: no."
		}));
		add(opt(KEY_SERVER_BRAND_NAME, String.class, "fabricFolia", v -> {
			if (v == null || v.isBlank()) {
				throw new ConfigException("server-brand-name must not be empty");
			}
			if (v.length() > 64) {
				throw new ConfigException("server-brand-name must be 64 characters or fewer");
			}
			return v;
		}, new String[] {
				"Name returned by MinecraftServer#getServerModName() when server-brand is enabled.",
				"",
				"Default: fabricFolia",
				"Valid values: any non-empty string up to 64 characters.",
				"Restart required: no."
		}));
		add(opt(KEY_GAMEPLAY, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"Regionized gameplay execution (mandates 15/21/27/37).",
				"",
				"What it does:",
				"  When requested, entity and block-entity tick bodies would execute",
				"  on the owning region's worker instead of the server thread. The",
				"  R4 safety interlock currently overrides this request and keeps",
				"  built-in mutation-bearing bodies on the vanilla server thread.",
				"",
				"  Scheduled block/fluid tick DRAINS stay on the server thread",
				"  this phase: their BiConsumer writes cross regions freely, so",
				"  server-thread execution is the correct owner-confined choice",
				"  (the drain itself is already O(due), not O(world)).",
				"",
				"  Player connection staging is a separate request. The current R4",
				"  interlock also forces it off; all built-in player physics and",
				"  packet mutation paths remain on the vanilla server thread.",
				"",
				"Default: false. Worker-side world mutation is currently blocked by the",
				"R4 safety interlock until a synchronous cross-region mutation protocol exists.",
				"Valid values: true, false",
				"Restart required: yes.",
				"Experimental: yes. Not production-certified."}));
		add(opt(KEY_RANDOM_TICKS, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"Regionized random-tick execution.",
				"",
				"When requested, per-chunk random ticks would be routed to the",
				"owning region worker. The R4 safety interlock currently overrides",
				"this request and keeps random ticks on the vanilla server thread",
				"until a synchronous cross-region mutation protocol is implemented.",
				"",
				"Default: false",
				"Valid values: true, false",
				"Restart required: yes."
		}));

		add(opt(KEY_SECTION_SIZE, Integer.class, 8, v -> {
			if (v < 1 || v > 32 || Integer.bitCount(v) != 1) {
				throw new ConfigException(String.format(
						"region-section-size must be a power of two between 1 and 32 (got %d)", v));
			}
			return v;
		}, new String[] {
				"Region SECTION size in chunks (NxN grid), the internal bookkeeping",
				"granularity of the regionizer.",
				"",
				"IMPORTANT (see REGIONS.md): this is NOT the size or shape of a tick",
				"region. Regions are dynamic, mergeable, splittable groups of these",
				"sections; final regions may be much larger or smaller than NxN.",
				"\"8x8\" here only means the default bookkeeping cell size.",
				"",
				"What it does:",
				"  The regionizer groups chunks into NxN-chunk sections and builds",
				"  regions out of whole sections. Larger sections = coarser, cheaper",
				"  bookkeeping but potentially more empty-buffer area kept loaded",
				"  around activity; smaller = finer parallelism, more bookkeeping.",
				"",
				"Default: 8 (i.e. 8x8 = 64 chunks per section)",
				"Valid values: any power of two from 1 to 32",
				"Performance: 8 is a balanced default; 4 halves bookkeeping cell area.",
				"Compatibility: safe at any supported value; this is internal",
				"  bookkeeping only and does not change game behavior.",
				"Safety: values outside the supported powers of two are rejected.",
				"Restart required: yes (affects live region geometry)."
		}));

		add(opt(KEY_WORKER_THREADS, Integer.class, -1, v -> {
			if (v < -1 || v == 0) {
				throw new ConfigException(String.format(
						"worker-threads must be a positive integer, or -1 for auto (got %d)", v));
			}
			return v;
		}, new String[] {
				"Number of worker threads in the region execution pool.",
				"",
				"What it does:",
				"  Regions are dispatched onto this bounded pool as they become due",
				"  (earliest-start-time-first, like Folia's scheduler). Regions are",
				"  NOT pinned to threads; a region may run on different workers on",
				"  different ticks.",
				"",
				"Default: -1 = auto. Auto resolves to roughly 50% of available CPU",
				"  cores, minimum 2, following Folia's guidance that region threads",
				"  should not exceed ~80% of cores (they compete with network and",
				"  chunk-IO threads).",
				"",
				"Valid values: -1 (auto), or any integer >= 1.",
				"Performance: more workers = more concurrent regions but more",
				"  contention with chunk loading and network IO. Extra workers sit",
				"  idle (cheap) when there are fewer regions than workers.",
				"Compatibility: none specific.",
				"Safety: too-high values can starve chunk IO on small-core machines.",
				"Restart required: yes."
		}));

		add(opt(KEY_THREAD_CHECK, String.class, "WARN", v -> {
			String upper = String.valueOf(v).toUpperCase(Locale.ROOT);
			return switch (upper) {
				case "STRICT", "WARN", "OFF" -> upper;
				default -> throw new ConfigException(String.format(
						"thread-check-mode must be one of STRICT, WARN, OFF (got %s)", v));
			};
		}, new String[] {
				"Thread-ownership violation checking (see THREADING.md).",
				"",
				"What it does:",
				"  Detects code touching region-owned state from the wrong context -",
				"  including from OTHER MODS - and reports it with an actionable",
				"  diagnostic naming the operation, both regions involved, the",
				"  physical thread, and the scheduler entry point that should have",
				"  been used instead.",
				"",
				"STRICT: throw immediately at the violating access. Use in",
				"  development; catches bugs at the exact call site. Has real",
				"  per-access cost.",
				"WARN: log the violation with full diagnostics and continue.",
				"  Intended production default.",
				"OFF: no checks at all, zero runtime cost.",
				"",
				"Default: WARN (production). Development builds of this mod run",
				"  STRICT via the dev config profile, not this file.",
				"Valid values: STRICT, WARN, OFF (case-insensitive)",
				"Performance: STRICT > WARN > OFF (roughly).",
				"Compatibility: your primary tool for diagnosing mod incompatibility",
				"  - a stream of violations naming another mod's classes is a",
				"  compatibility bug to report to that mod, not to ignore.",
				"Safety: OFF hides ownership bugs; do not use OFF unless you accept",
				"  silent world corruption as a possible outcome.",
				"Restart required: yes."
		}));

		add(opt(KEY_DEBUG, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"Verbose debug logging from the regionizer and schedulers.",
				"",
				"What it does: logs region creation, merge, split, tick scheduling",
				"decisions, and task queue depths at DEBUG level. Very chatty.",
				"",
				"Default: false",
				"Valid values: true, false",
				"Performance: noticeable logging overhead; development only.",
				"Restart required: no - applies live."
		}));

		add(opt(KEY_DEBUG_LOGGING, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"Per-tick diagnostic logging for troubleshooting (default OFF).",
				"",
				"What it does: when true, logs what normal operation stays quiet",
				"  about - per-tick region dispatch lines, worker-thread execution",
				"  evidence, and the full installed-mod classification table.",
				"",
				"  When false (default), normal server operation is clean: the only",
				"  regular output is startup, the compatibility summary, command",
				"  replies, and WARN-level diagnostics.",
				"",
				"Default: false",
				"Valid values: true, false",
				"Performance: noticeable log volume at high chunk counts; enable",
				"  only while investigating. Never needed for normal operation.",
				"Compatibility: no effect on behavior - logging only.",
				"Restart required: no - applies live."
		}));

		add(opt(KEY_PROFILING, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"Per-region tick timing diagnostics.",
				"",
				"What it does: tracks and logs per-region tick durations, letting you",
				"identify which regions are slow. A slow region only slows itself;",
				"see THREADING.md for the independence guarantee.",
				"",
				"Default: false",
				"Valid values: true, false",
				"Performance: small constant overhead per region tick.",
				"Restart required: yes."
		}));

		add(opt(KEY_WATCHDOG, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"Region-aware stall watchdog.",
				"",
				"What it does: scans every 10s for regions stuck in the TICKING",
				"state far past their own next-tick deadline and reports them with",
				"region id, tick count, last duration, and overdue time - the",
				"information needed to find the blocking frame in a thread dump.",
				"There is no single main thread to watch; each region is watched",
				"independently, and one stalled region never masks another.",
				"",
				"Default: true",
				"Valid values: true, false",
				"Performance: one lock-free region scan per 10s.",
				"Restart required: no - use /folia reload while the server is running."
		}));

		add(opt(KEY_PLAYER_PATH, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"Regionize the player path: stage each player's connection tick",
				"(packet drain, connection state, physics chain) onto the region",
				"owning the player's chunk, and route re-homed packet handlers",
				"there too.",
				"",
				"What it does: gives a player exactly one owning context per tick",
				"(the region), so packet handling and movement are serialized with",
				"the region's other work and parallel across regions. Two verified",
				"server-thread couplings inside the staged body (chunk-view move,",
				"game-mode tick) are bounced to the server thread automatically.",
				"",
				"Default: false. Requests are currently blocked by the R4 safety interlock.",
				"Valid values: true, false",
				"Performance: one region-queue enqueue per player per tick.",
				"Experimental: yes. Restart required: yes."
		}));

		add(opt(KEY_MOVE_CHUNK_BUDGET, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"Cap synchronous chunk work per tick for player movement. When a",
				"player move (or wall check) would synchronously generate more",
				"chunks than the tick has left, the move is skipped for this tick",
				"and retried on a later tick once chunk loading catches up.",
				"Loaded terrain is never affected: moves that touch no unloaded",
				"chunk are always admitted free.",
				"",
				"What it does: bounds the server-thread chunk-generation storms",
				"that fast travel into fresh terrain causes (the watchdog-kill",
				"shape: getChunk managedBlock under Entity.move/isInWall).",
				"Travel over fresh land slows to chunk-generation speed instead",
				"of killing the server. No queue, no replay: the next client",
				"packet or physics tick retries the move.",
				"",
				"Default: false (vanilla pacing, unchanged).",
				"Valid values: true, false",
				"Requires: patches.enabled (global patch switch).",
				"Experimental: yes. Restart required: yes."
			}));

		add(opt(KEY_MOVE_CHUNKS_PER_TICK, Integer.class, 16, v -> {
				if (v < 1 || v > 256) {
					throw new ConfigException(String.format(
							"move-chunks-per-tick must be between 1 and 256 (got %d)", v));
				}
				return v;
			}, new String[] {
				"Synchronous chunk generations admitted per tick for player",
				"movement while gameplay.move-chunk-budget is on.",
				"",
				"Default: 16",
				"Valid values: 1-256",
				"Restart required: yes."
			}));

		add(opt(KEY_PATCHES_ENABLED, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"FabricFolia performance patches (the toggleable optimization layer).",
				"",
				"When false, every registered optimization patch falls back to its",
				"original path. Regionization, ownership checks and thread safety",
				"remain active.",
				"",
				"Default: true",
				"Restart required: yes."
		}));
		add(opt(KEY_OVERRIDE_VANILLA, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"Enables opt-in performance overrides of vanilla Minecraft code.",
				"",
				"When false, vanilla collision and entity-query implementations are",
				"used. When true, compatible vanilla overrides are enabled, subject",
				"to their individual safety and compatibility checks.",
				"",
				"Default: false",
				"Restart required: yes.",
				"Emergency switch: /folia vanilla kill disables this layer until restart."
		}));
		add(opt(KEY_PATCH_ENTITY_TICK, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"Minecraft layer: entity tick staging executes on the owning",
				"region's worker instead of the server thread. This includes item",
				"entity pickup, movement, merging and despawn logic.",
				"",
				"Default: false. Requests are currently blocked by the R4 safety interlock.",
				"Restart required: yes. When disabled, all entity ticking stays",
				"on the vanilla server thread. Keep disabled for main-thread-only",
				"entity mods and mechanisms."
		}));
		add(opt(KEY_PATCH_CHUNK_TICK, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"Minecraft layer: block-entity and scheduled block/fluid tick",
				"bodies execute on the owning region's worker instead of the",
				"server thread. These include many redstone and interactive-block",
				"update chains.",
				"",
				"Default: false. Requests are currently blocked by the R4 safety interlock.",
				"Restart required: yes. When disabled, block entities and",
				"scheduled block/fluid ticks use vanilla server-thread execution.",
				"Keep disabled for redstone and main-thread-only block mods."
		}));
		add(opt(KEY_PATCH_RANDOM_TICK, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"Minecraft layer: per-chunk random ticks (crop growth, fire, melt,",
				"decay) execute on the owning region's worker.",
				"",
				"Default: false. Requests are currently blocked by the R4 safety interlock.",
				"Restart required: yes. Takes effect only when",
				"general.regionized-random-ticks is also true; when disabled,",
				"vanilla server-thread random ticking is used."
		}));
		add(opt(KEY_PATCH_PACKET_DISPATCH, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"Network layer: packet re-home dispatch routes to the owning region",
				"instead of the server thread where ownership allows.",
				"",
				"Default: true. Requests are currently blocked by the R4 safety interlock.",
				"Restart required: yes. When disabled, vanilla packet queueing is",
				"used. Protocol correctness is preserved either way."
		}));
		add(opt(KEY_PATCH_ALLOCATION_REDUCTION, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"Network layer: drain-path allocation reduction (empty-drain",
				"short-circuit, zero-allocation sizing of drain buffers).",
				"",
				"Default: true",
				"Restart required: yes. When disabled, the original drain-path",
				"allocation behavior is used."
		}));
		add(opt(KEY_PATCH_CHUNK_REGIONIZATION, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"FabricFolia layer: register loaded chunks with their world's regionizer.",
				"This is the prerequisite for region ownership and staged gameplay.",
				"",
				"Default: true",
				"Restart required: yes. Disabling it disables region-owned staging."
		}));
		add(opt(KEY_PATCH_REGION_LOOKUP, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"FabricFolia layer: an O(1) section-to-region ownership index",
				"replaces the linear scan in ownerOfChunk (the hot ownership",
				"lookup on every staged body and packet re-home).",
				"",
				"Default: true",
				"Restart required: yes. When disabled, the original linear-scan",
				"lookup is used. Ownership answers are identical either way."
		}));
		add(opt(KEY_PATCH_SCHEDULER_DISPATCH, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"FabricFolia layer: scheduler tick-bookkeeping allocation reduction",
				"(zero-allocation liveRegions scan in the dispatch loop).",
				"",
				"Default: true",
				"Restart required: yes. When disabled, the original",
				"allocating-per-scan behavior is used."
		}));
		add(opt(KEY_PATCH_TASK_QUEUE, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"FabricFolia layer: region task-queue drain sizing and the queue's",
				"O(1) size counter (replaces O(n) scans in backpressure checks).",
				"",
				"Default: true",
				"Restart required: yes. When disabled, the original O(n) size",
				"scan and fixed-size drain buffers are used."
		}));
		add(opt(KEY_PATCH_ENTITY_COLLISION_OPT, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"Minecraft layer: directional fast-movement collision query.",
				"It targets fast diagonal movement where the swept 3D box is much",
				"larger than the union of the three per-axis swept slabs. Each slab",
				"is inflated for oversized block shapes and clipped to vanilla's",
				"original search bounds. Vanilla's Shapes.collide calculation is",
				"unchanged; only the block-shape candidate count is reduced.",
				"",
				"Default: true when patches.override-vanilla is enabled.",
				"Restart required: yes.",
				"Compatibility: disabled when Lithium is installed."
		}));
		add(opt(KEY_PATCH_HARD_HITBOX_COLLISION, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"Minecraft layer: index entities with hard hitboxes per entity section.",
				"Entity collision queries can skip entities that cannot supply a",
				"hard collision hitbox. Boat and minecart queries keep the full list.",
				"The section index uses a concurrent set for worker-side reads.",
				"",
				"Default: true when patches.override-vanilla is enabled.",
				"Restart required: yes; sections must be created with the index.",
				"Compatibility: disabled with Lithium, C2ME or Async. Modded entity",
				"hitbox implementations may require adding their entity type."
		}));

		add(opt(KEY_GPU_ENABLED, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"EXPERIMENTAL: OpenCL GPU acceleration master switch.",
				"",
				"What it does: when true, at startup the mod probes for an OpenCL",
				"runtime (OpenCL.dll / libOpenCL.so.1 / OpenCL.framework — shipped",
				"with GPU drivers), selects a device, compiles its compute kernels,",
				"and runs a CPU-vs-GPU parity verification battery before the GPU",
				"is allowed to serve anything. Kernels currently accelerate bulk",
				"AABB overlap filtering (entity broadphase math); the CPU reference",
				"path is always present.",
				"",
				"Failure handling is designed in, not best-effort: any failure -",
				"missing runtime, no device, build error, verification mismatch, or",
				"a mid-flight kernel error - degrades to the CPU reference backend",
				"with the reason recorded in /folia metrics. Queries never fail",
				"because of the GPU.",
				"",
				"Default: false (strictly opt-in; vanilla/CPU behavior unchanged).",
				"Valid values: true, false",
				"Performance: GPU only wins above the per-batch crossover size; run",
				"  /folia gpu bench on your hardware to measure it.",
				"Compatibility: no gameplay path depends on the GPU; disabling",
				"  restores the exact vanilla code path.",
				"Restart required: yes (OpenCL context lifecycle is startup-bound)."
		}));
		add(opt(KEY_GPU_DEVICE, String.class, "", v -> {
			if (v.length() > 256) {
				throw new ConfigException("gpu.device must be 256 characters or fewer");
			}
			return v;
		}, new String[] {
				"Which OpenCL device to use when gpu.enabled=true.",
				"",
				"What it does: selects the compute device. Empty string = auto",
				"(prefer a GPU; fall back to any device with fp64 support).",
				"\"gpu\"/\"cpu\" select by type; any other string matches the",
				"device, vendor, or platform name case-insensitively",
				"(e.g. \"RTX\", \"Radeon\", \"Apple\" - see /folia gpu for",
				"the discovered list).",
				"",
				"Default: empty string (auto-select preferred GPU)",
				"Valid values: empty, \"gpu\", \"cpu\", or a name substring.",
				"Restart required: yes."
		}));
		add(opt(KEY_GPU_VERIFY, Boolean.class, Boolean.TRUE, v -> v, new String[] {
				"Run the CPU-vs-GPU parity battery at startup.",
				"",
				"What it does: after kernel compilation, executes hand-picked edge",
				"cases (touching faces, NaN, denormals, extreme magnitudes) and",
				"seeded random batches through both the GPU kernel and the CPU",
				"reference, requiring bit-exact agreement. A mismatch refuses the",
				"GPU backend (CPU fallback with the mismatch in the reason).",
				"",
				"Why you might disable it: it adds well under one second at boot.",
				"Only disable if a driver bug makes it falsely fail on healthy",
				"hardware - and then please report the mismatch.",
				"",
				"Default: true",
				"Valid values: true, false",
				"Restart required: yes."
		}));

		add(opt(KEY_METRICS, Boolean.class, Boolean.FALSE, v -> v, new String[] {
				"Lightweight metrics: TPS per region, worker utilization,",
				"cross-region operation counts, queue depths.",
				"",
				"What it does: keeps rolling counters readable via /folia status.",
				"This is not a full metrics-export system (no Prometheus etc.) -",
				"it exists to back the benchmark methodology in the project docs.",
				"",
				"Default: false",
				"Valid values: true, false",
				"Performance: negligible.",
				"Restart required: yes."
		}));
	}

	private void add(Option<?> option) {
		Option<?> existing = options.putIfAbsent(option.key, option);
		if (existing != null) {
			throw new IllegalStateException("Duplicate config key: " + option.key);
		}
	}

	/** @return the option for {@code key}, or null if unknown. */
	public Option<?> option(String key) {
		return options.get(key);
	}

	/** @return all options in declaration order (drives the generated file layout). */
	public Collection<Option<?>> options() {
		return Collections.unmodifiableCollection(options.values());
	}

	/** Builds the canonical ordered map of section -> ordered keys (file layout). */
	Map<String, List<String>> layout() {
		Map<String, List<String>> layout = new LinkedHashMap<>();
		for (Option<?> o : options.values()) {
			String section = o.key().substring(0, o.key().indexOf('.'));
			layout.computeIfAbsent(section, k -> new ArrayList<>()).add(o.key());
		}
		return layout;
	}
}
