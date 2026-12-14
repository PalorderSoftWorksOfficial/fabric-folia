/*
 * Fabric-Folia — regionized multithreaded execution for vanilla Minecraft.
 * Copyright 2026 Palorder Softworks. Apache-2.0 — see LICENSE.
 */

package com.palordersoftworks.fabricfolia.engine;

import com.palordersoftworks.fabricfolia.api.ValidationMode;
import com.palordersoftworks.fabricfolia.config.FoliaConfig;
import com.palordersoftworks.fabricfolia.metrics.RegionMetrics;
import com.palordersoftworks.fabricfolia.region.Region;
import com.palordersoftworks.fabricfolia.region.RegionizerConfig;
import com.palordersoftworks.fabricfolia.region.WorldRegionizer;
import com.palordersoftworks.fabricfolia.region.WorldRegionizerRegistry;
import com.palordersoftworks.fabricfolia.scheduler.AsyncSchedulerImpl;
import com.palordersoftworks.fabricfolia.scheduler.GlobalSchedulerImpl;
import com.palordersoftworks.fabricfolia.scheduler.RegionDataHub;
import com.palordersoftworks.fabricfolia.scheduler.RegionPendingTicks;
import com.palordersoftworks.fabricfolia.scheduler.RegionScheduler;
import com.palordersoftworks.fabricfolia.thread.ThreadContextImpl;
import com.palordersoftworks.fabricfolia.thread.ViolationReporter;

import java.util.List;

/**
 * Fabric-side holder for the engine: the shared worker pool with one scheduler
 * per dimension, the global context, and the thread-context diagnostics.
 *
 * <p><strong>Multi-world model (integration phase):</strong> each dimension
 * gets its own {@link WorldRegionizer} (regions never span worlds — the
 * spec's invariant 1 is per-world) and its own {@link RegionScheduler}
 * coordinator, all sharing ONE bounded worker pool (spec 10: regions are
 * schedulable onto a bounded worker pool; the pool is world-agnostic).
 * {@link #attachWorld} creates the pair at server start for every live
 * dimension; the vanilla intercept layer resolves worlds through
 * {@link #regionizerFor}.</p>
 *
 * <p><strong>Interception status (honest, spec 17):</strong> with
 * {@code regionized-random-ticks} enabled, the per-chunk random-tick pass
 * (and its precipitation pass) of every attached dimension executes on region
 * worker threads — see {@code ServerChunkCacheTickMixin} and
 * {@link RegionTickInterceptor}. Everything else (entities, block entities,
 * scheduled ticks, worldgen, spawning) remains on the server thread; that
 * boundary is logged at attach time and reported by the commands.</p>
 */
public final class FabricFoliaEngine {

	private final FoliaConfig config;
	private volatile FoliaConfig runtimeConfig;
	/** Legacy dispatch policy (mandate §39): where undeclared work runs. */
	private final com.palordersoftworks.fabricfolia.scheduler.LegacyDispatchPolicy legacyDispatchPolicy =
			new com.palordersoftworks.fabricfolia.scheduler.LegacyDispatchPolicy();
	/** The one bounded worker pool every world's scheduler dispatches onto. */
	private final com.palordersoftworks.fabricfolia.scheduler.WorkerPool workerPool;
	private final int workerThreadCount;
	private final WorldRegionizerRegistry regionizers = new WorldRegionizerRegistry();
	/** Per-world schedulers sharing {@link #workerPool} (one per dimension). */
	private final java.util.concurrent.ConcurrentHashMap<String, RegionScheduler> schedulersByWorld =
			new java.util.concurrent.ConcurrentHashMap<>();
	/** Per-world region-data hubs (region-local data lifecycle fan-out). */
	private final java.util.concurrent.ConcurrentHashMap<String, com.palordersoftworks.fabricfolia.scheduler.RegionDataHub> hubsByWorld =
			new java.util.concurrent.ConcurrentHashMap<>();
	/** Per-world entity-ownership trackers (mandate §15, live vanilla hooks). */
	private final java.util.concurrent.ConcurrentHashMap<String, com.palordersoftworks.fabricfolia.entity.EntityRegionTracker> entityTrackersByWorld =
			new java.util.concurrent.ConcurrentHashMap<>();
	/** Per-world entity schedulers (mandate §14 — follow the owning region). */
	private final java.util.concurrent.ConcurrentHashMap<String, com.palordersoftworks.fabricfolia.scheduler.EntitySchedulerImpl> entitySchedulersByWorld =
			new java.util.concurrent.ConcurrentHashMap<>();
	private final GlobalSchedulerImpl global;
	private final AsyncSchedulerImpl async;
	private final ThreadContextImpl threadContext;
	private final ViolationReporter reporter;
	private final java.util.function.Consumer<String> info;
	private final java.util.function.Consumer<String> error;
	private RegionTickInterceptor interceptor;
	/** Per-world gameplay staging hubs (entity/block-entity bodies to region workers, mandate 27). */
	private final java.util.concurrent.ConcurrentHashMap<String, RegionStageHub> stagingHubsByWorld =
			new java.util.concurrent.ConcurrentHashMap<>();
	/**
	 * Per-world pending-tick ledgers (mandate 21), keyed "world:container"
	 * (block / fluid): region-owned accounting of captured scheduled ticks.
	 */
	private final java.util.concurrent.ConcurrentHashMap<String, com.palordersoftworks.fabricfolia.scheduler.RegionPendingTicks> pendingTickLedgersByWorld =
			new java.util.concurrent.ConcurrentHashMap<>();
	/** Server-wide gameplay metrics (mandate 35; reported by /folia metrics). */
	private RegionMetrics metrics;
	/** Previous tick-phase start (loop-to-loop MSPT pairing; 0 until first tick). */
	private long lastTickPhaseStartNanos;
	/** Full begin-to-begin cycle of the previous tick (health gating only). */
	private volatile long lastCycleNanos;
	/** Previous tick's recorded work duration (sleep = cycle − work). */
	private volatile long lastTickWorkNanos;
	/** This tick's phase durations, paired at recordTickWork(). */
	private long thisTickQuiesceNanos;
	private long lastTickFlushNanos;
	private long lastTickDrainNanos;
	/** Guards recordTickWork against double-recording within one tick. */
	private boolean tickWorkRecorded;
	/** Ticks where the drain was skipped because workers already had a sleep window. */
	private final java.util.concurrent.atomic.AtomicLong drainSkippedBySleepWindow =
			new java.util.concurrent.atomic.AtomicLong();
	/**
	 * Sleep in the previous cycle at or above which the inter-tick drain is
	 * redundant: vanilla's own sleep already gave workers that window.
	 * Non-final for tests (session-stable otherwise — no runtime flip API).
	 */
	static volatile long DRAIN_SLEEP_FLOOR_NANOS = 5_000_000L;
	/** The public mod-facing API (mandate 41); created at bootstrap. */
	private FabricFoliaApiImpl api;
	/**
	 * Why the regionized-random-ticks intercept was suppressed at startup, or
	 * null when it armed normally. Pure presentation state: the Mixin consults
	 * suppression (not config) per tick pass, so what the admin is told is
	 * exactly what runs.
	 */
	private volatile String interceptSuppressedReason;
	/** Region-aware stall watchdog (created+started at bootstrap). */
	private com.palordersoftworks.fabricfolia.scheduler.RegionWatchdog watchdog;

	private FabricFoliaEngine(FoliaConfig config,
	                          com.palordersoftworks.fabricfolia.scheduler.WorkerPool workerPool,
	                          int workerThreadCount,
	                          GlobalSchedulerImpl global,
	                          AsyncSchedulerImpl async,
	                          ThreadContextImpl threadContext,
	                          ViolationReporter reporter,
	                          java.util.function.Consumer<String> info,
	                          java.util.function.Consumer<String> error) {
		this.config = config;
		this.runtimeConfig = config;
		this.metrics = new RegionMetrics(FoliaConfig.WorkerThreads.resolve(config.workerThreads()));
		this.api = new FabricFoliaApiImpl(this);
		this.workerPool = workerPool;
		this.workerThreadCount = workerThreadCount;
		this.global = global;
		this.async = async;
		this.threadContext = threadContext;
		this.reporter = reporter;
		this.info = info;
		this.error = error;
	}

	/**
	 * Bootstraps the engine from validated config.
	 *
	 * @param info info-level log sink
	 * @param error error-level log sink
	 */
	public static FabricFoliaEngine bootstrap(FoliaConfig config,
	                                          java.util.function.Consumer<String> info,
	                                          java.util.function.Consumer<String> error) {
		ValidationMode mode = ValidationMode.valueOf(config.threadCheckMode());
		int workerThreads = FoliaConfig.WorkerThreads.resolve(config.workerThreads());

		// The engine owns the shared worker pool directly: worlds attach through
		// attachWorld() and their schedulers share it. There is no primary
		// scheduler — a pool owner that never receives chunks is not a concept.
		com.palordersoftworks.fabricfolia.scheduler.WorkerPool workerPool =
				new com.palordersoftworks.fabricfolia.scheduler.WorkerPool(workerThreads, "FabricFolia-Worker");

		GlobalSchedulerImpl global = new GlobalSchedulerImpl();

		// The async scheduler (mandate §12): distinct pool from the global
		// dispatch thread and region workers — async load must never stall
		// global state progression. Task failures are reported through the
		// diagnostics sink (same convention as region task failures).
		AsyncSchedulerImpl async = new AsyncSchedulerImpl(workerThreads, info::accept);
		info.accept("Initializing asynchronous scheduler (" + workerThreads + " dedicated async threads).");

		ViolationReporter reporter = new ViolationReporter(mode,
				(message, throwable) -> {
					error.accept(message);
					if (throwable != null) {
						info.accept(String.valueOf(throwable));
					}
				});
		ViolationReporter.installProcessReporter(reporter);
		ThreadContextImpl threadContext = new ThreadContextImpl(reporter);

		// Region workers get their own RandomSource instances while the engine
		// lives (measured LegacyRandomSource cross-thread defect — see
		// WorkerRandoms); deactivation restores vanilla's single-instance
		// behavior exactly at shutdown. Inert whenever the engine is disabled.
		com.palordersoftworks.fabricfolia.thread.WorkerRandoms.activate();

		FabricFoliaEngine bootstrapped = new FabricFoliaEngine(config, workerPool, workerThreads,
				global, async, threadContext, reporter, info, error);
		bootstrapped.adoptLegacyDispatchPolicy(
				com.palordersoftworks.fabricfolia.FabricFoliaMod.pendingDispatchPolicy());
		// Region-aware stall detection (mandate §26): watches all attached
		// worlds' regions for overdue TICKING states and reports with
		// region/ownership context.
		bootstrapped.watchdog = new com.palordersoftworks.fabricfolia.scheduler.RegionWatchdog(
				() -> {
					java.util.List<com.palordersoftworks.fabricfolia.region.Region> all =
							new java.util.ArrayList<>();
					for (RegionScheduler s : bootstrapped.schedulersByWorld.values())	{
						all.addAll(s.liveRegions());
					}
					return all;
				},
				workerPool::keepaliveSnapshot,
				info::accept,
				com.palordersoftworks.fabricfolia.scheduler.RegionWatchdog.DEFAULT_INTERVAL_MILLIS);
		if (config.watchdog()) {
			bootstrapped.watchdog.start();
		}
		// Global-state ownership registration (mandate §11): the global
		// dispatch context owns the server-wide domains; regions own the rest.
		GlobalStateRegistry.reset();
		GlobalStateRegistry.activate(GlobalStateRegistry.Domain.DAYLIGHT_TIME, "MinecraftServer tick thread (GLOBAL context)");
		GlobalStateRegistry.activate(GlobalStateRegistry.Domain.WEATHER, "MinecraftServer tick thread (GLOBAL context)");
		GlobalStateRegistry.activate(GlobalStateRegistry.Domain.WORLD_BORDER, "MinecraftServer tick thread (GLOBAL context)");
		GlobalStateRegistry.activate(GlobalStateRegistry.Domain.GAME_RULES, "MinecraftServer tick thread (GLOBAL context)");
		GlobalStateRegistry.activate(GlobalStateRegistry.Domain.PLAYER_LIST, "MinecraftServer tick thread (GLOBAL context)");
		GlobalStateRegistry.activate(GlobalStateRegistry.Domain.SCOREBOARD, "MinecraftServer tick thread (GLOBAL context)");
		return bootstrapped;
	}

	/**
	 * Wires the intercept layer (called once by the mod entrypoint after
	 * bootstrap; the engine needs it before the first tick pass).
	 */
	public void setInterceptor(RegionTickInterceptor interceptor) {
		this.interceptor = interceptor;
	}

	/**
	 * Attaches a live dimension: creates its regionizer (derived from the
	 * effective simulation distance) and its scheduler (sharing the worker
	 * pool), and — when the intercept is opted in — wires the region tick
	 * body that executes vanilla random ticks on region workers.
	 *
	 * <p><strong>Contract:</strong> called once per dimension from the server
	 * start event (server thread). Idempotent per world name; a later call for
	 * an already-attached world returns the existing attachment unchanged
	 * (config is applied at creation, per-world).</p>
	 *
	 * @param worldName stable name of the dimension (e.g. {@code minecraft:overworld})
	 * @param simulationDistanceChunks the dimension's effective simulation distance
	 * @param interceptor the vanilla intercept hook for this world, or null if
	 *                    the intercept is disabled (regionizer still attached
	 *                    so diagnostics and commands see real structure)
	 */
	public void attachWorld(String worldName, int simulationDistanceChunks,
	                        RegionTickInterceptor interceptor) {
		boolean interceptActive = config.regionizedRandomTicks() && interceptor != null;
		RegionizerConfig regionizerConfig = RegionizerConfig.derive(simulationDistanceChunks);
		WorldRegionizer regionizer = regionizers.getOrCreate(worldName, name -> regionizerConfig);

		RegionScheduler scheduler = schedulersByWorld.computeIfAbsent(worldName, name -> {
			RegionScheduler shared = new RegionScheduler(regionizer,
					workerPool,
					workerThreadCount,
					ValidationMode.valueOf(config.threadCheckMode()),
					interceptActive ? interceptor.regionTickBody(worldName) : region -> { },
					message -> info.accept(message));
			shared.setMetrics(metrics);
			shared.setSchedulerDispatchPatch(
					com.palordersoftworks.fabricfolia.patches.PatchRegistry.isEnabled("scheduler-dispatch"));
			shared.setOwnerLookupIndex(
					com.palordersoftworks.fabricfolia.patches.PatchRegistry.isEnabled("region-lookup"));
			shared.start();
			return shared;
		});

		// Region-local data hub for this world (created once; the entity
		// registry and future per-region systems register with it).
		hubsByWorld.computeIfAbsent(worldName, name -> {
			com.palordersoftworks.fabricfolia.scheduler.RegionDataHub hub =
					new com.palordersoftworks.fabricfolia.scheduler.RegionDataHub();
			hub.attachTo(regionizer);
			return hub;
		});

		// Ownership-check authority (mandates §7/§8): the regionizer is the
		// single source for reverse ownership lookups (checks, commands).
		com.palordersoftworks.fabricfolia.thread.RegionChecks.installAuthority(worldName, regionizer);

		// Structural + chunk lifecycle metrics (mandate §35): the regionizer
		// fires the sinks; the engine maps them onto the shared metric
		// registry. Per-world regionizers share one counter set — totals.
		regionizer.setChunkMetricSink(new WorldRegionizer.ChunkMetricSink() {
			@Override
			public void chunkRegistered() {
					metrics.increment(RegionMetrics.Counter.CHUNK_REGISTRATIONS);
				}

				@Override
				public void chunkUnregistered() {
					metrics.increment(RegionMetrics.Counter.CHUNK_UNREGISTRATIONS);
				}
		});
		regionizer.setStructuralMetricSink(new WorldRegionizer.StructuralMetricSink() {
			@Override
			public void regionMerged() {
				metrics.increment(RegionMetrics.Counter.REGION_MERGES);
			}

			@Override
			public void regionSplit() {
				metrics.increment(RegionMetrics.Counter.REGION_SPLITS);
			}

			@Override
			public void regionAborted() {
				metrics.increment(RegionMetrics.Counter.REGION_ABORTS);
			}
		});

		boolean suppressed = interceptSuppressedReason != null;
		if (interceptActive && suppressed) {
			info.accept("World attached: " + worldName
					+ " (regionized random ticks SUPPRESSED - vanilla execution for this slice; "
					+ suppressionDetailLine() + ").");
		} else if (interceptActive) {
			interceptor.onWorldAttached(worldName, regionizer, scheduler);
			info.accept("World attached: " + worldName
					+ " (regionized random ticks ACTIVE on worker threads; "
					+ "section size " + config.regionSectionSize()
					+ ", merge/creation radii derived from simulation distance "
					+ simulationDistanceChunks + ").");
		} else {
			info.accept("World attached: " + worldName
					+ " (structure-only: regionized random ticks disabled, vanilla execution untouched).");
		}
	}

	/**
	 * Routes a vanilla chunk-unload event to the owning world's regionizer
	 * (mandate §20): the section loses its chunk registration, may empty and
	 * die, and the tick-end split path gains its real input. Called from the
	 * server-thread unload hook; defensive no-op when the world is unknown.
	 *
	 * @param levelContextHolder the ServerLevel whose chunk unloaded (mixin
	 *                          {@code this}, cast here to keep MC types out of
	 *                          mixin signatures)
	 * @param chunk             the chunk being unloaded
	 */
	public void onChunkUnloaded(Object levelContextHolder, net.minecraft.world.level.chunk.LevelChunk chunk) {
		net.minecraft.server.level.ServerLevel level =
				(net.minecraft.server.level.ServerLevel) levelContextHolder;
		String worldName = level.dimension().identifier().toString();
		var pos = chunk.getPos();
		ChunkResidency.markUnresident(worldName, pos.x(), pos.z());
		WorldRegionizer regionizer = regionizers.get(worldName);
		if (regionizer == null) {
			return;
		}
		regionizer.removeChunk(pos.x(), pos.z());
	}

	/**
	 * Attaches entity-ownership tracking to a live dimension (mandate §15):
	 * creates the per-world entity registry on the region-data hub, backfills
	 * every entity vanilla has already loaded, and wires the entity scheduler
	 * that follows entities across region migrations.
	 *
	 * <p><strong>Contract:</strong> called once per dimension AFTER
	 * {@link #attachWorld} (the hub and regionizer must exist), from the
	 * server thread. Idempotent per world name.</p>
	 *
	 * @param level the dimension to track
	 */
	public void attachEntityTracking(net.minecraft.server.level.ServerLevel level) {
		String worldName = level.dimension().identifier().toString();
		com.palordersoftworks.fabricfolia.scheduler.RegionDataHub hub = hubsByWorld.get(worldName);
		WorldRegionizer regionizer = regionizers.get(worldName);
		RegionScheduler scheduler = schedulersByWorld.get(worldName);
		if (hub == null || regionizer == null || scheduler == null) {
			// World not attached (engine disabled mid-startup): no tracking.
			return;
		}
		entityTrackersByWorld.computeIfAbsent(worldName, name -> {
			com.palordersoftworks.fabricfolia.entity.EntityRegionTracker tracker =
					new com.palordersoftworks.fabricfolia.entity.EntityRegionTracker(
							level, name, regionizer, hub, info::accept);
			tracker.backfillExisting();
			return tracker;
		});
		// The entity scheduler follows the registry's resolver: tasks resolve
		// the owning region at execution time (mandate §14).
		entitySchedulersByWorld.computeIfAbsent(worldName, name ->
				new com.palordersoftworks.fabricfolia.scheduler.EntitySchedulerImpl(
						scheduler, entityTrackersByWorld.get(name).resolver()));
		// Ownership-check entity resolver (mandate §7): the registry's
		// migration protocol is the entity-ownership authority.
		com.palordersoftworks.fabricfolia.scheduler.EntitySchedulerImpl.EntityResolver resolver =
				entityTrackersByWorld.get(worldName).resolver();
		com.palordersoftworks.fabricfolia.thread.RegionChecks.installEntityResolver(resolver::apply);
		info.accept("  Entity ownership tracking active for " + worldName
				+ " (add/remove/move hooks live).");

		// Regionized gameplay staging (mandates 15/27): entity tick bodies
		// and block-entity tick bodies execute on the owning region's worker.
		// Vanilla still decides WHAT to tick (its passes run on the server
		// thread); only the bodies move. The scheduled-tick deferral buffers
		// worker-side scheduleTick calls and replays them server-thread.
		// Quiesce/shutdown pump coverage for this level (independent of the
		// gameplay-staging gate below — random-tick workers also join).
		pumpLevels.put(worldName, level);
		if (config.regionizedGameplay()) {
			RegionStageHub stageHub = stagingHubsByWorld.computeIfAbsent(worldName, name ->
					new RegionStageHub(level, regionizer, scheduler, metrics, info::accept));
			ScheduledTickDeferral.registerLevel(level);
			// Region-owned pending-tick ledgers (mandate 21): one per
			// container, registered with the deferral so worker capture
			// records into them and drain execution releases from them.
			RegionDataHub worldHub = hubsByWorld.get(worldName);
			RegionPendingTicks blockLedger = pendingTickLedgersByWorld
					.computeIfAbsent(worldName + ":block", name ->
							new RegionPendingTicks(name, regionizer, worldHub));
			RegionPendingTicks fluidLedger = pendingTickLedgersByWorld
					.computeIfAbsent(worldName + ":fluid", name ->
							new RegionPendingTicks(name, regionizer, worldHub));
			ScheduledTickDeferral.registerLedger(level.getBlockTicks(), blockLedger);
			ScheduledTickDeferral.registerLedger(level.getFluidTicks(), fluidLedger);
			RegionStageHub.activate(level, stageHub);
			ScheduledTickDeferral.activate();
			info.accept("  Regionized gameplay ACTIVE for " + worldName
					+ " (entity and block-entity tick bodies execute on region workers; "
					+ "scheduled-tick writes from workers are deferred to the server thread; "
					+ "see THREADING.md).");
		}
	}

	/**
	 * End-of-server-tick gameplay flush (mandates 15/27/21): dispatch each
	 * world's staged entity/block-entity bodies to their owning regions and
	 * replay the scheduled ticks region workers deferred. Server thread
	 * (the END_SERVER_TICK event fires there). Inert when gameplay staging
	 * never activated.
	 */
	public void flushGameplay() {
		long start = System.nanoTime();
		try {
			for (RegionStageHub hub : stagingHubsByWorld.values()) {
				hub.flushStaged();
			}
			com.palordersoftworks.fabricfolia.engine.ScheduledTickDeferral.replayOnServerThread();
		} finally {
			lastTickFlushNanos = System.nanoTime() - start;
			metrics.recordFlush(lastTickFlushNanos);
		}
	}

	/**
	 * Tick-phase quiesce (the single-writer rule): called at
	 * processPacketsAndTick HEAD — before vanilla's packet drain and world
	 * passes — to close the worker execution gate and wait (bounded) for
	 * in-flight region work. After this returns, only the server thread
	 * touches gameplay state until {@link #endTickPhase()} reopens at the
	 * end of tick.
	 */
	private static final long QUIESCE_TIMEOUT_MILLIS = 1_000L;
	private final java.util.concurrent.atomic.AtomicLong quiesceWaits =
			new java.util.concurrent.atomic.AtomicLong();
	private final java.util.concurrent.atomic.AtomicLong quiesceTimeouts =
			new java.util.concurrent.atomic.AtomicLong();
	private final java.util.concurrent.atomic.AtomicLong quiesceWaitNanos =
			new java.util.concurrent.atomic.AtomicLong();
	/** Tasks the quiesce pump ran for waiting workers (diagnostics). */
	private final java.util.concurrent.atomic.AtomicLong quiescePumpedTasks =
			new java.util.concurrent.atomic.AtomicLong();
	/** Times the barrier invoked the pump (diagnostics: pump-not-running detection). */
	private final java.util.concurrent.atomic.AtomicLong quiescePumpCalls =
			new java.util.concurrent.atomic.AtomicLong();
	/** Pump invocations that threw (diagnostics: silent-swallow detection). */
	private final java.util.concurrent.atomic.AtomicLong quiescePumpErrors =
			new java.util.concurrent.atomic.AtomicLong();
	/** First pump failure message (diagnostics: reported once with the timeout). */
	private volatile String quiescePumpLastError;
	/**
	 * {@code BlockableEventLoop.pendingRunnables} — the chunk executor's task
	 * queue — resolved once for direct draining (see {@link #pumpChunkExecutors()}).
	 * Vanilla's {@code MainThreadExecutor.pollTask()} runs a distance-manager
	 * round FIRST and returns true without ever touching that queue when the
	 * round reports work; live evidence (2026-10-06) showed it returning true
	 * 21,552 consecutive times while the queue held exactly the one supplier
	 * task a parked worker needed — so a pollTask-based pump can never drain
	 * under that load. Reflective field access into the unnamed module is the
	 * escape hatch: this queue is otherwise unreachable from mod code.
	 */
	private static final java.lang.reflect.Field CHUNK_EXECUTOR_QUEUE_FIELD = resolveChunkExecutorQueueField();

	private static java.lang.reflect.Field resolveChunkExecutorQueueField() {
		try {
			java.lang.reflect.Field field = net.minecraft.util.thread.BlockableEventLoop.class
					.getDeclaredField("pendingRunnables");
			field.setAccessible(true);
			return field;
		} catch (Throwable t) {
			// Fall back to pollTask-only pumping (works when the distance
			// branch converges); the timeout report shows queue depth.
			return null;
		}
	}

	/** Per pump call, upper bound on directly drained executor tasks (barrier time cap). */
	private static final int PUMP_DRAIN_BUDGET = 128;
	private static final int PUMP_BARRIER_SAFE_BUDGET = 128;
	/**
	 * Live levels by world key, recorded at entity-tracking attach — the
	 * quiesce/shutdown pump drains each one's chunk executor so workers
	 * parked in {@code getChunk().join()} can finish (see
	 * {@link WorkerPool#closeExecutionAndAwait(long, Runnable)}). Kept
	 * separate from the staging hubs so the pump covers worlds even when
	 * gameplay staging is off (regionized random ticks still join).
	 */
	private final java.util.concurrent.ConcurrentHashMap<String, net.minecraft.server.level.ServerLevel> pumpLevels =
			new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * Runs ONE pending chunk-system task on this (server) thread per call.
	 * Vanilla routes every off-main-thread {@code ServerChunkCache.getChunk}
	 * through {@code supplyAsync(mainThreadExecutor).join()}, so an in-flight
	 * worker's future only completes when THIS thread polls the chunk
	 * executor — exactly what {@code managedBlock} does when vanilla itself
	 * waits. Chunk executors only: no gameplay task ever runs under a
	 * partially-quiesced worker set.
	 */
	private void pumpChunkExecutors() {
		if (!com.palordersoftworks.fabricfolia.engine.ServerThreadDeferral.isServerThread()) {
			// Vanilla's pollTask is main-thread-only; a pump from anywhere
			// else would run chunk tasks off-thread. The barrier still waits
			// (bounded) — it just does not get help from us.
			return;
		}
		quiescePumpCalls.incrementAndGet();
		try {
			com.palordersoftworks.fabricfolia.engine.ServerThreadDeferral.drainBarrierSafe(PUMP_BARRIER_SAFE_BUDGET);
		} catch (Throwable deferredFailure) {
			quiescePumpErrors.incrementAndGet();
		}
		for (java.util.Map.Entry<String, net.minecraft.server.level.ServerLevel> entry : pumpLevels.entrySet()) {
			try {
				net.minecraft.server.level.ServerChunkCache source = entry.getValue().getChunkSource();
				if (source.pollTask()) {
					quiescePumpedTasks.incrementAndGet();
				}
				drainChunkExecutorQueue(source);
			} catch (Throwable t) {
				// A failing chunk task is reported by vanilla's executor; the
				// barrier must keep waiting for the remaining workers. Record
				// the first failure so a permanently-poisoned poll shows up in
				// the quiesce-timeout report instead of vanishing here.
				quiescePumpErrors.incrementAndGet();
				if (quiescePumpLastError == null) {
					quiescePumpLastError = t + " @ " + java.util.Arrays.stream(t.getStackTrace())
							.filter(el -> el.getClassName().contains("fabricfolia")
									|| el.getClassName().startsWith("net.minecraft"))
									.limit(4).map(Object::toString)
									.reduce((a, b) -> a + " <- " + b).orElse("(no frames)");
				}
			}
		}
	}

	/**
	 * Runs queued chunk-executor tasks DIRECTLY, bypassing
	 * {@code MainThreadExecutor.pollTask()}'s distance-manager short-circuit
	 * (see {@link #CHUNK_EXECUTOR_QUEUE_FIELD}). We are the server thread —
	 * exactly the context vanilla would run these in; workers only ever
	 * {@code add} to this queue, and no other drainer can run while we are
	 * inside the barrier, so single-drainer semantics hold. Bounded by
	 * {@link #PUMP_DRAIN_BUDGET} so one barrier iteration can't run away.
	 */
	@SuppressWarnings("unchecked")
	private void drainChunkExecutorQueue(net.minecraft.server.level.ServerChunkCache source) {
		if (CHUNK_EXECUTOR_QUEUE_FIELD == null) {
			return;
		}
		java.util.Queue<Runnable> queue;
		try {
			queue = (java.util.Queue<Runnable>) CHUNK_EXECUTOR_QUEUE_FIELD.get(source);
		} catch (IllegalAccessException | IllegalArgumentException e) {
			// Unreachable for a resolved field; degrade to pollTask-only pumping.
			return;
		}
		if (queue == null) {
			return;
		}
		for (int drained = 0; drained < PUMP_DRAIN_BUDGET; drained++) {
			Runnable task = queue.poll();
			if (task == null) {
				return;
			}
			try {
				task.run();
				quiescePumpedTasks.incrementAndGet();
			} catch (Throwable t) {
				// Vanilla's doRunTask logs executor failures itself; record
				// the first one so a poisoned task can't hide in the pump.
				quiescePumpErrors.incrementAndGet();
				if (quiescePumpLastError == null) {
					quiescePumpLastError = t.toString();
				}
			}
		}
	}

	public void beginTickPhase() {
		long begin = System.nanoTime();
		if (lastTickPhaseStartNanos != 0L) {
			lastCycleNanos = begin - lastTickPhaseStartNanos;
		}
		lastTickPhaseStartNanos = begin;
		thisTickQuiesceNanos = 0L;
		tickWorkRecorded = false;
		com.palordersoftworks.fabricfolia.engine.RegionPlayerRouting.beginMoveBudgetTick();
		throwPendingReplayFailure();
		com.palordersoftworks.fabricfolia.scheduler.WorkerPool pool = workerPool();
		if (pool == null) {
			global.tick();
			return;
		}
		long start = System.nanoTime();
		boolean quiesced = pool.closeExecutionAndAwait(QUIESCE_TIMEOUT_MILLIS, this::pumpChunkExecutors);
		long waited = System.nanoTime() - start;
		thisTickQuiesceNanos = waited;
		metrics.recordQuiesceWait(waited);
		if (waited >= 1_000_000L) {
			quiesceWaits.incrementAndGet();
			quiesceWaitNanos.addAndGet(waited);
		}
		if (!quiesced) {
			long attempt = quiesceTimeouts.incrementAndGet();
			StringBuilder pending = new StringBuilder();
			for (java.util.Map.Entry<String, net.minecraft.server.level.ServerLevel> entry : pumpLevels.entrySet()) {
				if (pending.length() > 0) {
					pending.append(' ');
				}
				int queued;
				try {
					queued = entry.getValue().getChunkSource().getPendingTasksCount();
				} catch (Throwable t) {
					queued = -1;
				}
				pending.append(entry.getKey()).append('=').append(queued);
			}
			reportError("Worker quiesce timed out after " + QUIESCE_TIMEOUT_MILLIS
					+ "ms (attempt " + attempt + ", " + pool.busyCount()
					+ " task(s) still in flight) — proceeding to fail-safe wait (Phase 1B: never ticking degraded)"
					+ " [pumpCalls=" + quiescePumpCalls.get()
					+ " pumpTasks=" + quiescePumpedTasks.get()
					+ " pumpErrors=" + quiescePumpErrors.get()
					+ " chunkQueue=" + pending
					+ " deferralsPending=" + com.palordersoftworks.fabricfolia.engine.ServerThreadDeferral.pendingCount()
					+ " barrierDrained=" + com.palordersoftworks.fabricfolia.engine.ServerThreadDeferral.barrierDrained()
					+ " barrierWaiters=" + com.palordersoftworks.fabricfolia.engine.ServerThreadDeferral.barrierSafeWaiters()
					+ (quiescePumpLastError != null ? " lastPumpError=" + quiescePumpLastError : "") + "]");
			// Phase 1B fail-safe: exclusive ownership is mandatory before the server thread
			// touches gameplay state. A bounded timeout alone would let vanilla mutate state
			// while workers are still in flight (corruption). Instead, keep pumping the
			// chunk executors and waiting (logging each further second) until quiesced.
			// Availability yields to correctness here by design.
			while (pool.busyCount() > 0) {
				boolean settled = pool.closeExecutionAndAwait(1_000L, this::pumpChunkExecutors);
				waited = java.lang.System.nanoTime() - start;
				thisTickQuiesceNanos = waited;
				if (settled) {
					break;
				}
				long extra = quiesceTimeouts.incrementAndGet();
				reportError("Worker quiesce still pending (" + waited / 1_000_000L + "ms total, fail-safe wait #" + extra + ", " + pool.busyCount() + " task(s) in flight) - server tick held for exclusive ownership");
			}
			waited = java.lang.System.nanoTime() - start;
			thisTickQuiesceNanos = waited;
		}
		throwPendingReplayFailure();
		global.tick();
	}

	private static void throwPendingReplayFailure() {
		Throwable replayFailure = com.palordersoftworks.fabricfolia.engine.ServerThreadDeferral.takeReplayFailure();
		if (replayFailure == null) {
			return;
		}
		if (replayFailure instanceof RuntimeException runtime) {
			throw runtime;
		}
		if (replayFailure instanceof Error error) {
			throw error;
		}
		throw new RuntimeException(replayFailure);
	}

	/** Reopens worker execution after the end-of-tick flush dispatched staged bodies. */
	public void endTickPhase() {
		com.palordersoftworks.fabricfolia.scheduler.WorkerPool pool = workerPool();
		if (pool != null) {
			pool.setExecutionOpen(true);
		}
	}

	/**
	 * Records this tick's work duration (tick-phase start → flush + drain
	 * complete), excluding vanilla's sleep-until-next-tick — the Spark-style
	 * MSPT definition. Called at the end of the END_SERVER_TICK flush.
	 */
	public void recordTickWork() {
		if (lastTickPhaseStartNanos != 0L && !tickWorkRecorded) {
			tickWorkRecorded = true;
			long work = System.nanoTime() - lastTickPhaseStartNanos;
			metrics.recordServerTick(work);
			long attributed = thisTickQuiesceNanos + lastTickFlushNanos + lastTickDrainNanos;
			metrics.recordTickBody(Math.max(0L, work - attributed));
			lastTickWorkNanos = work;
			thisTickQuiesceNanos = 0L;
			lastTickFlushNanos = 0L;
			lastTickDrainNanos = 0L;
		}
	}

	/**
	 * Inter-tick drain window budget: how long {@link #awaitStagedDrain()}
	 * may hold the server thread after reopening the gate while workers
	 * execute the staged backlog.
	 */
	static final long DRAIN_WINDOW_MILLIS = 20L;

	/** Ticks where the drain window actually waited ≥1 ms (diagnostics). */
	private final java.util.concurrent.atomic.AtomicLong drainWindowWaits =
			new java.util.concurrent.atomic.AtomicLong();
	/** Total nanoseconds spent in the drain window (diagnostics). */
	private final java.util.concurrent.atomic.AtomicLong drainWindowWaitNanos =
			new java.util.concurrent.atomic.AtomicLong();
	/**
	 * Drain windows that hit the budget with staged work still pending:
	 * sustained growth here means the budget is too small for the load (or
	 * the pending gauge is leaking — flush reconciles leaks every tick).
	 */
	private final java.util.concurrent.atomic.AtomicLong drainWindowExhausted =
			new java.util.concurrent.atomic.AtomicLong();

	/**
	 * Bounded inter-tick drain window (the starvation fix): after
	 * {@link #endTickPhase()} reopens the gate, hold the server thread for up
	 * to {@link #DRAIN_WINDOW_MILLIS} while workers execute the staged
	 * backlog. When the server runs BEHIND, vanilla's own inter-tick sleep is
	 * ~0, so without this window queued bodies never run — measured
	 * 2026-10-06: the backlog gate latched at its 8192 cap, nearly every body
	 * fell back vanilla-inline, and tick start still blocked ~6.4 s per
	 * minute quiescing in-flight batches. Waiting here — gate OPEN, chunk
	 * pump running — turns that quiesce dead-time into execution time and
	 * unlatches the backlog. When the server is ahead, the work completes in
	 * a few milliseconds and vanilla's own sleep covers the rest.
	 */
	public void awaitStagedDrain() {
		if (stagingHubsByWorld.isEmpty()) {
			return;
		}
		// Adaptive gate (measured 2026-10-10: the drain burned ~20-25ms on
		// every tick even while the server slept ~19ms per cycle — vanilla's
		// own sleep already hands workers that window). The drain exists for
		// BEHIND ticks, where inter-tick sleep is ~0; skip it when the
		// previous cycle demonstrably had sleep.
		if (drainRedundant(lastCycleNanos, lastTickWorkNanos, DRAIN_SLEEP_FLOOR_NANOS)) {
			drainSkippedBySleepWindow.incrementAndGet();
			lastTickDrainNanos = 0L;
			return;
		}
		long start = System.nanoTime();
		boolean exhausted = drainWindow(DRAIN_WINDOW_MILLIS * 1_000_000L,
				this::stagedDrainComplete, this::pumpChunkExecutors, FabricFoliaEngine::parkBriefly);
		long waited = System.nanoTime() - start;
		lastTickDrainNanos = waited;
		metrics.recordDrainWait(waited);
		if (waited >= 1_000_000L) {
			drainWindowWaits.incrementAndGet();
			drainWindowWaitNanos.addAndGet(waited);
		}
		if (exhausted) {
			drainWindowExhausted.incrementAndGet();
		}
	}

	/**
	 * @return true when every staged body dispatched this tick has finished
	 *         and no worker is still executing one. Queued-but-not-started
	 *         batches keep this false (workers wake within microseconds);
	 *         a genuine pending leak burns the budget instead and shows up
	 *         in {@link #drainWindowExhausted}.
	 */
	private boolean stagedDrainComplete() {
		com.palordersoftworks.fabricfolia.scheduler.WorkerPool pool = workerPool();
		if (pool != null && pool.busyCount() > 0) {
			return false;
		}
		return pendingStagedBodies() == 0;
	}

	/**
	 * The drain-window loop: runs {@code pump} and parks in short slices
	 * until {@code caughtUp} or the budget expires. Returns true only when
	 * the budget ran out with work still remaining. Static with injected
	 * pump/park so tests drive the loop without a server.
	 */
	static boolean drainWindow(long budgetNanos, java.util.function.BooleanSupplier caughtUp,
			Runnable pump, java.util.function.LongConsumer parkNanos) {
		long deadline = System.nanoTime() + budgetNanos;
		while (!caughtUp.getAsBoolean()) {
			long remaining = deadline - System.nanoTime();
			if (remaining <= 0L) {
				return true;
			}
			pump.run();
			parkNanos.accept(Math.min(remaining, 1_000_000L));
		}
		return false;
	}

	/** One drain-window park slice (the server thread sleeps in vanilla's own wait too). */
	private static void parkBriefly(long nanos) {
		java.util.concurrent.locks.LockSupport.parkNanos(nanos);
	}

	/**
	 * @return true when the previous cycle's sleep alone already gave workers
	 *         at least {@code floorNanos} of inter-tick window, making the
	 *         drain redundant. Zeros (first tick / vanilla mode) = run the drain.
	 */
	static boolean drainRedundant(long cycleNanos, long workNanos, long floorNanos) {
		return cycleNanos > 0L && workNanos > 0L && cycleNanos - workNanos >= floorNanos;
	}

	/** @return staged bodies dispatched but not yet completed across worlds (gauge). */
	public int pendingStagedBodies() {
		int pending = 0;
		for (RegionStageHub hub : stagingHubsByWorld.values()) {
			pending += hub.pendingBodies();
		}
		return pending;
	}

	/** @return the server-wide gameplay metrics snapshot (mandate 35). */
	public RegionMetrics metrics() {
		return metrics;
	}

	/** @return the public mod-facing API instance (delivered to entrypoints). */
	public FabricFoliaApiImpl api() {
		return api;
	}

	/** @return the legacy dispatch policy (populated from mod declarations). */
	public com.palordersoftworks.fabricfolia.scheduler.LegacyDispatchPolicy legacyDispatchPolicy() {
		return legacyDispatchPolicy;
	}

	/** Routes a subsystem error line to the engine's error sink (any thread). */
	public void reportError(String message) {
		error.accept(message);
	}

	/**
	 * Adopts the pre-populated policy from mod metadata scanning (called once
	 * at bootstrap; null keeps this engine's fresh empty instance).
	 */
	public void adoptLegacyDispatchPolicy(
			com.palordersoftworks.fabricfolia.scheduler.LegacyDispatchPolicy adopted) {
		if (adopted == null) {
			return;
		}
		adopted.declarations().forEach(legacyDispatchPolicy::declare);
		legacyDispatchPolicy.setDefaultDestination(adopted.defaultDestination());
	}

	/** @return gameplay-staging metrics lines ({@code /folia metrics}). */
	public List<String> metricsLines() {
		List<String> lines = new java.util.ArrayList<>(metrics.snapshotLines());
		lines.addAll(com.palordersoftworks.fabricfolia.engine.RegionTransitions.metricsLines());
		lines.addAll(com.palordersoftworks.fabricfolia.engine.NetworkDispatch.metricsLines());
		lines.add(com.palordersoftworks.fabricfolia.engine.RegionPlayerRouting.metricsLine());
		lines.add("staged bodies total: " + RegionStageHub.stagedTotal());
		lines.add("staged bodies executed on workers: " + RegionStageHub.executedOnWorkers());
		lines.add("staged bodies executed on server thread: " + RegionStageHub.executedOnServerThread());
		lines.add("staged bodies bounced to server thread (probe stale): " + RegionStageHub.bouncedToServer());
		lines.add("worker getChunk absent no-create served null: " + WorkerChunkProbe.absentNulls());
		lines.add("staged bodies dropped (region died): " + RegionStageHub.droppedDeadRegion());
		lines.add("player liveness releases: reclaimed=" + RegionStageHub.playerEntityReclaimed()
				+ " canceled(removed)=" + RegionStageHub.playerEntityCanceled()
				+ " missed(already dispatched)=" + RegionStageHub.playerEntityReclaimMissed());
		lines.add("staged bodies pending (backlog): " + pendingStagedBodies()
				+ ", staging suppressed by backlog: " + RegionStageHub.suppressedBacklog());
		lines.addAll(com.palordersoftworks.fabricfolia.gpu.GpuSubsystem.metricsLines());
		lines.add("bodies run inline at flush (no parallel headroom): " + RegionStageHub.inlineNoParallel()
				+ ", skipped (region behind, slow-motion): " + RegionStageHub.regionBehindSkipped()
				+ ", staging probes served from tick cache: " + RegionStageHub.tickProbeCacheHits()
				+ ", dispatch run-length hits: " + RegionStageHub.dispatchRunHits());
		lines.add("staged drain window (inter-tick): waits=" + drainWindowWaits.get()
				+ " totalWaitMs=" + (drainWindowWaitNanos.get() / 1_000_000L)
				+ " budgetExhausted=" + drainWindowExhausted.get()
				+ " skipped(sleep-window)=" + drainSkippedBySleepWindow.get()
				+ " budgetMs=" + DRAIN_WINDOW_MILLIS);
		lines.add("worker quiesce at tick start: waits=" + quiesceWaits.get()
				+ " timeouts=" + quiesceTimeouts.get()
				+ " totalWaitMs=" + (quiesceWaitNanos.get() / 1_000_000L)
				+ ", pumpCalls=" + quiescePumpCalls.get()
				+ " pumpTasks=" + quiescePumpedTasks.get()
				+ " pumpErrors=" + quiescePumpErrors.get());
		lines.add("neighborhood probes: pass=" + RegionStageHub.probePass()
				+ " world-down=" + RegionStageHub.probeFailWorldDown()
				+ " chunk-missing=" + RegionStageHub.probeFailChunkMissing());
		lines.add("chunks regionized (chunk-load): " + com.palordersoftworks.fabricfolia.engine.ChunkRegionization.chunkLoadRegistrations());
		lines.add("chunks regionized (attach backfill): " + com.palordersoftworks.fabricfolia.engine.ChunkRegionization.backfillRegistrations());
		lines.add("chunk-load events with no attached world: " + com.palordersoftworks.fabricfolia.engine.ChunkRegionization.unattachedRefusals());
		lines.add("worker getChunk creating/below-status vanilla joins: " + WorkerChunkProbe.vanillaJoins());
		lines.add("scheduled ticks deferred by workers: "
				+ com.palordersoftworks.fabricfolia.engine.ScheduledTickDeferral.deferredTotal());
		lines.add("scheduled ticks replayed server-thread: "
				+ com.palordersoftworks.fabricfolia.engine.ScheduledTickDeferral.replayedTotal());
		lines.add("scheduled ticks buffered now: "
				+ com.palordersoftworks.fabricfolia.engine.ScheduledTickDeferral.pendingCount());
		lines.add("pending-tick ledger: records="
				+ com.palordersoftworks.fabricfolia.engine.ScheduledTickDeferral.ledgerRecords()
				+ " releases=" + com.palordersoftworks.fabricfolia.engine.ScheduledTickDeferral.ledgerReleases());
		lines.add("vanilla state mutations deferred to server thread: "
				+ com.palordersoftworks.fabricfolia.engine.ServerThreadDeferral.deferred()
				+ " (replayed server-thread: "
				+ com.palordersoftworks.fabricfolia.engine.ServerThreadDeferral.replayed()
				+ ", pending now: "
				+ com.palordersoftworks.fabricfolia.engine.ServerThreadDeferral.pendingCount()
				+ ", failed: "
				+ com.palordersoftworks.fabricfolia.engine.ServerThreadDeferral.failed()
				+ ", barrier-drained: "
				+ com.palordersoftworks.fabricfolia.engine.ServerThreadDeferral.barrierDrained()
				+ ", bridge-waiters: "
				+ com.palordersoftworks.fabricfolia.engine.ServerThreadDeferral.barrierSafeWaiters()
				+ ")");
		lines.add("staged-body retries (async entity load): scheduled="
				+ com.palordersoftworks.fabricfolia.scheduler.StageRetry.scheduled()
				+ " retried=" + com.palordersoftworks.fabricfolia.scheduler.StageRetry.retried()
				+ " pending=" + com.palordersoftworks.fabricfolia.scheduler.StageRetry.pendingCount()
				+ " exhausted=" + com.palordersoftworks.fabricfolia.scheduler.StageRetry.exhausted());
		return lines;
	}

	/**
	 * @return the entity-ownership tracker for a world, or null when the
	 * world is not tracked (mixin hooks consult this and no-op on null).
	 */
	public com.palordersoftworks.fabricfolia.entity.EntityRegionTracker entityTrackerOrNull(String worldName) {
		return entityTrackersByWorld.get(worldName);
	}

	/** @return the entity scheduler for a world, or null if not attached. */
	public com.palordersoftworks.fabricfolia.scheduler.EntitySchedulerImpl entitySchedulerFor(String worldName) {
		return entitySchedulersByWorld.get(worldName);
	}

	/**
	 * Per-world entity-tracking diagnostics lines ({@code /folia entities},
	 * mandate §35 metrics). The tracked-count read is a snapshot of live
	 * state — raciness is bounded and acceptable for display.
	 */
	public java.util.List<String> entityTrackingLines() {
		java.util.List<String> lines = new java.util.ArrayList<>();
		if (entityTrackersByWorld.isEmpty()) {
			lines.add("  (no worlds tracked)");
			return lines;
		}
		for (var entry : entityTrackersByWorld.entrySet()) {
			lines.add("  " + entry.getKey() + ": " + entry.getValue().diagnosticsLine());
		}
		return lines;
	}

	/**
	 * Sets the suppression reason (startup, before worlds attach). Suppression
	 * only affects the regionized-random-ticks slice; the engine otherwise
	 * runs normally — regions, schedulers, diagnostics, commands all live.
	 */
	public void suppressRandomTickIntercept(String reason) {
		this.interceptSuppressedReason = reason;
	}

	/** @return the suppression reason, or null when the intercept armed. */
	public String interceptSuppressedReason() {
		return interceptSuppressedReason;
	}

	/** @return true when the intercept was suppressed by startup policy. */
	public boolean randomTickInterceptSuppressed() {
		return interceptSuppressedReason != null;
	}

	/**
	 * The admin-facing detail for the suppression warning: what happens, why
	 * it matters, and where the evidence lives. One line; the decision and
	 * full context are in docs/compatibility/c2me.md.
	 */
	public String suppressionDetailLine() {
		return "a measured interaction (COMPATIBILITY.md) makes worker-tick world mutations unreliable under this mod combination";
	}

	/**
	 * @return the vanilla intercept layer if the regionized-random-ticks
	 * intercept is active, else null — the Mixin consults this per tick pass;
	 * null means "forward to vanilla unchanged".
	 */
	public RegionTickInterceptor interceptorOrNull() {
		return config.regionizedRandomTicks() && !randomTickInterceptSuppressed()
				? this.interceptor : null;
	}

	/** Detaches a world (server stop): stops its scheduler, drops its queues. */
	public void detachWorld(String worldName) {
		pumpLevels.remove(worldName);
		ChunkResidency.clearWorld(worldName);
		com.palordersoftworks.fabricfolia.entity.EntityRegionTracker tracker = entityTrackersByWorld.remove(worldName);
		if (tracker != null) {
			tracker.close();
		}
		entitySchedulersByWorld.remove(worldName);
		hubsByWorld.remove(worldName);
		pendingTickLedgersByWorld.keySet().removeIf(name -> name.startsWith(worldName + ":"));
		com.palordersoftworks.fabricfolia.thread.RegionChecks.removeAuthority(worldName);
		RegionStageHub hub = stagingHubsByWorld.remove(worldName);
		if (hub != null) {
			// Deactivate this world's staging first (the mixins check per
			// level), then flush anything already staged so pending work is
			// dispatched (or server-thread-executed) before the scheduler dies.
			hub.deactivate();
			hub.flushStaged();
		}
		RegionScheduler scheduler = schedulersByWorld.remove(worldName);
		if (scheduler != null) {
			try {
				scheduler.close();
			} catch (Exception e) {
				error.accept("World scheduler shutdown problem for "
						+ worldName + ": " + e);
			}
		}
		regionizers.remove(worldName);
	}

	/** @return the regionizer for a world, or null if not attached. */
	public WorldRegionizer regionizerFor(String worldName) {
		return regionizers.get(worldName);
	}

	/** @return the scheduler for a world, or null if not attached. */
	public RegionScheduler schedulerFor(String worldName) {
		return schedulersByWorld.get(worldName);
	}

	/** @return the async scheduler (mandate §12: the fourth scheduler). */
	public AsyncSchedulerImpl asyncScheduler() {
		return async;
	}

	public GlobalSchedulerImpl globalScheduler() {
		return global;
	}

	/** @return the size of the shared worker pool (diagnostics). */
	public int primaryWorkerCount() {
		return workerThreadCount;
	}

	public ThreadContextImpl threadContext() {
		return threadContext;
	}

	public FoliaConfig config() {
		return config;
	}

	public FoliaConfig runtimeConfig() {
		return runtimeConfig;
	}

	public void applyRuntimeConfig(FoliaConfig next) {
		this.runtimeConfig = java.util.Objects.requireNonNull(next, "next");
		com.palordersoftworks.fabricfolia.console.Console.setDebugEnabled(next.debug() || next.debugLogging());
		if (watchdog != null) {
			if (next.watchdog()) {
				watchdog.start();
			} else {
				watchdog.stop();
			}
		}
	}

	public boolean watchdogRunning() {
		return watchdog != null && watchdog.isRunning();
	}

	/**
	 * The player-path staging gate ({@code gameplay.stage-player-path}), or
	 * null when the config does not carry the key (older config versions):
	 * the mod's default-on resolution treats null as enabled.
	 */
	public Boolean playerPathGate() {
		Object value = config.valueOrNull(com.palordersoftworks.fabricfolia.config.ConfigSchema.KEY_PLAYER_PATH);
		return value instanceof Boolean b ? b : null;
	}

	/**
	 * Whether the per-tick player-movement chunk budget applies. All three
	 * must hold: the global patch switch (fail-closed with the rest of the
	 * layer), the explicit opt-in (default off), and a live engine.
	 */
	public boolean moveChunkBudgetActive() {
		if (!config.patchesEnabled()) {
			return false;
		}
		Object gate = config.valueOrNull(com.palordersoftworks.fabricfolia.config.ConfigSchema.KEY_MOVE_CHUNK_BUDGET);
		return gate instanceof Boolean b && b;
	}

	/** @return admitted synchronous chunk generations per movement tick. */
	public int moveChunksPerTickOrDefault() {
		Object value = config.valueOrNull(com.palordersoftworks.fabricfolia.config.ConfigSchema.KEY_MOVE_CHUNKS_PER_TICK);
		int cap = value instanceof Integer i ? i : 16;
		return Math.max(1, Math.min(1024, cap));
	}

	/** @return the shared worker pool (worker/busy diagnostics, shutdown wiring). */
	public com.palordersoftworks.fabricfolia.scheduler.WorkerPool workerPool() {
		return workerPool;
	}

	/** @return the per-world schedulers (diagnostics read-only view). */
	public java.util.Map<String, com.palordersoftworks.fabricfolia.scheduler.RegionScheduler> schedulers() {
		return java.util.Collections.unmodifiableMap(schedulersByWorld);
	}

	/**
	 * @return whether any attached world has its spawn chunk loaded right
	 * now — the health invariant's "server has tickable world state" probe.
	 */
	public boolean hasLoadedChunks() {
		for (net.minecraft.server.level.ServerLevel level : levels()) {
			var pos = level.getRespawnData().pos();
			if (level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) != null) {
				return true;
			}
		}
		return false;
	}

	/** @return the live server levels this engine is attached to. */
	public java.util.List<net.minecraft.server.level.ServerLevel> levels() {
		java.util.List<net.minecraft.server.level.ServerLevel> levels = new java.util.ArrayList<>();
		for (RegionStageHub hub : stagingHubsByWorld.values()) {
			levels.add(hub.level());
		}
		return levels;
	}

	/** @return live region count across ALL attached worlds (diagnostics). */
	public int regionCount() {
		int total = 0;
		for (RegionScheduler scheduler : schedulersByWorld.values()) {
			total += scheduler.liveRegions().size();
		}
		return total;
	}

	/** @return per-world live region counts (diagnostics). */
	public List<String> regionCountsByWorld() {
		List<String> lines = new java.util.ArrayList<>();
		for (var entry : schedulersByWorld.entrySet()) {
			var scheduler = entry.getValue();
			long ticking = scheduler.liveRegions().stream()
					.filter(r -> r.state() == com.palordersoftworks.fabricfolia.region.RegionState.TICKING)
					.count();
			lines.add(entry.getKey() + ": " + scheduler.liveRegions().size()
					+ " region(s), " + ticking + " ticking, " + scheduler.dueRegionCount()
					+ " due, queue=" + scheduler.queuedRegionTasks());
		}
		return lines;
	}

	/**
	 * Per-region diagnostic lines (the {@code /folia regions} detail view):
	 * state, tick count, size, and last tick duration where known. Deliberately
	 * NOT printed during normal operation - admins opt in via the command
	 * (console presentation policy: quiet by default).
	 */
	public List<String> regionDetailLines() {
		List<String> lines = new java.util.ArrayList<>();
		for (var entry : schedulersByWorld.entrySet()) {
			for (Region region : entry.getValue().liveRegions()) {
				long avgNanos = region.averageTickDurationNanos();
				long peakNanos = region.peakTickDurationNanos();
				lines.add("  " + region.world() + " #" + region.regionId() + ": state="
						+ region.stateName() + ", ticks=" + region.tickCount()
						+ ", sections=" + region.sectionCount()
						+ (avgNanos > 0
								? String.format(java.util.Locale.ROOT, ", mspt=%.2f, peak=%.2fms",
										avgNanos / 1_000_000.0, peakNanos / 1_000_000.0)
								: "")
						+ " (workers are not pinned to regions)");
			}
		}
		return lines;
	}

	public void shutdown(long timeoutMillis) throws Exception {
		// Order matters (spec 16 groundwork): stop each world's scheduler and
		// its interceptor (queue drains/drops are per-scheduler), then stop the
		// global cadence, then the pool-owning primary scheduler. The intercept
		// hooks unregister themselves first (see RegionTickInterceptor.detachAll),
		// so vanilla falls back to its own pass with no window of lost ticks.
		// Staging deactivation is first: the capture mixins check activation on
		// every call, so vanilla resumes its own execution immediately.
		RegionStageHub.deactivateAll();
		com.palordersoftworks.fabricfolia.engine.ScheduledTickDeferral.deactivate();
		if (api != null) {
			api.close(); // post-shutdown API calls fail honestly (spec 16)
		}
		for (String worldName : List.copyOf(schedulersByWorld.keySet())) {
			detachWorld(worldName);
		}
		// Worker-thread dispatch off BEFORE the pool drains its last tasks:
		// from this point any still-running region task sees the original
		// (vanilla) source — same semantics as the intercept-detach window.
		com.palordersoftworks.fabricfolia.thread.WorkerRandoms.deactivate();
		global.dispatchPending();
		global.close();
		if (watchdog != null) {
			watchdog.close();
		}
		async.close();
		// Pumped shutdown: workers resumed by the gate reopen can re-enter
		// getChunk().join() immediately; without a drain they hold non-daemon
		// threads hostage for the full timeout and stall JVM exit.
		workerPool.shutdown(5000, this::pumpChunkExecutors);
		pumpLevels.clear();
	}
}
