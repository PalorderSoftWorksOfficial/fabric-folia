/*
 * Fabric-Folia — regionized multithreaded execution for vanilla Minecraft.
 * Copyright 2026 Palorder Softworks. Apache-2.0 — see LICENSE.
 */

package com.palordersoftworks.fabricfolia.engine;

import com.palordersoftworks.fabricfolia.FabricFoliaMod;
import com.palordersoftworks.fabricfolia.api.ThreadContext;
import com.palordersoftworks.fabricfolia.region.Region;
import com.palordersoftworks.fabricfolia.region.WorldRegionizer;
import com.palordersoftworks.fabricfolia.scheduler.RegionScheduler;
import com.palordersoftworks.fabricfolia.thread.ThreadOwnership;

import net.minecraft.ReportedException;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketUtils;
import net.minecraft.network.protocol.game.ServerboundClientCommandPacket;
import net.minecraft.network.protocol.game.ServerboundContainerButtonClickPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.network.protocol.game.ServerboundContainerSlotStateChangedPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.network.protocol.game.ServerboundSetCreativeModeSlotPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;

/**
 * Region routing for the player path (mandate §11): the machinery the
 * connection-capture mixin uses to move a player's per-tick work — packet
 * drain, connection tick, and the physics chain that hangs off it — onto
 * the region owning the player's chunk.
 *
 * <p><strong>The capture seam:</strong>
 * {@code ServerConnectionListener.tick()} iterates its connection list
 * (synchronized block + iterator, server thread) and calls
 * {@code Connection.tick()} per live connection, which drains the pending
 * packet queue ({@code flushQueue}), runs the listener tick (the
 * {@code SGPLI.tick} → {@code doTick} → physics chain), flushes the
 * outbound queue, and processes disconnections. Staging that whole call
 * moves the complete per-tick connection lifecycle onto the owning region,
 * so one region owns a player's state machine per tick — packets and
 * physics serialized on one owner, parallel across players. Vanilla's
 * list-iteration decisions stay on the server thread exactly as for the
 * entity pass: the server thread still decides WHICH connections tick; the
 * region executes the body.</p>
 *
 * <p><strong>Not staged:</strong> connecting connections
 * ({@code isConnecting}) — vanilla skips them and so does the capture; the
 * login chain (configuration/play handshake) stays server-thread until
 * fully joined. Memory connections (singleplayer/in-process clients) are
 * also skipped: their listeners' tick is fast, in-process, and coupled to
 * the integrated server's own loop discipline.</p>
 *
 * <p><strong>The physics split, and why the connection body is the staged
 * unit:</strong> the physics chain ({@code Player.tick}, movement,
 * collisions) is driven by {@code SGPLI.tickPlayer} →
 * {@code ServerPlayer.doTick()} inside the connection tick —
 * {@code ServerPlayer.tick()} (the entity pass) does NOT call the physics
 * super-chain (bytecode-verified on 26.2). Staging only the entity-pass
 * body would put one player's state machine on two unsynchronized threads;
 * staging the connection body keeps packet handling, connection tick, and
 * physics on the ONE region owning the player.</p>
 *
 * <p><strong>The two couplings inside the staged body:</strong>
 * {@code ServerChunkCache.move(player)} (chunk-view bookkeeping on the
 * chunk system's owning thread) and {@code ServerPlayerGameMode.tick()}
 * (break progress against the mining ticket machinery) are redirected to
 * the server thread by {@link ServerPlayerTickMixin} when the body runs on
 * a region worker. Everything else in the body is player-local state or
 * thread-safe packet sends ({@code Connection.send} is the vanilla
 * thread-safe channel write).</p>
 *
 * <p><strong>Packets arriving while the region owns the tick:</strong>
 * vanilla's re-home protocol ({@code PacketUtils.ensureRunningOnSameThread}
 * → {@code PacketProcessor}) handles arrival races: a handler executing on
 * a Netty event loop queues itself and throws
 * {@code RunningOnDifferentThreadException} (swallowed by
 * {@code Connection.channelRead0}). Two captures cooperate:</p>
 * <ul>
 *   <li>{@code PacketProcessor.scheduleIfPossible} capture: a re-home from
 *   an event loop is routed to the region owning the player (skipping the
 *   shared server-thread queue), preserving the handler-for-its-owner
 *   ordering (a packet queued behind the connection tick on the same
 *   region queue runs after it).</li>
 *   <li>{@code PacketProcessor.isSameThread} redirect: the re-home check
 *   answers true when already executing on the owning region's worker, so
 *   drained handlers run there instead of re-queueing forever.</li>
 * </ul>
 *
 * <p><strong>Respawn carve-out:</strong> {@code PERFORM_RESPAWN} is the
 * one game command deliberately excluded from the owner-region pass. It
 * enters {@code PlayerList.respawn}, which constructs a replacement
 * {@code ServerPlayer} and mutates the global player list, level entity
 * manager, and respawn-anchor state in one synchronous vanilla body. The
 * owner check therefore rejects the packet on a region worker; the
 * {@code PacketProcessorMixin} then leaves it in vanilla's packet queue,
 * which {@code MinecraftServer.processPacketsAndTick} drains on the server
 * thread. This preserves the vanilla respawn contract without a blocking
 * cross-context wait, while ordinary game packets remain region-owned. Direct
 * calls to {@code PlayerList.respawn} from mods are not covered by this
 * packet-level seam.</p>
 *
 * <p><strong>Threading (mandate §8):</strong> stage decisions run on the
 * server thread (the SCL tick iterator); execution runs on region workers;
 * the packet re-home path runs on Netty event loops (classification only —
 * fire-and-forget enqueue, never a blocking wait, mandate §32).</p>
 *
 * <p><strong>State classification (spec 4):</strong> this class is a GLOBAL
 * routing table over per-world regionizers; routed work is REGION-LOCAL
 * once enqueued; the counters are GLOBAL diagnostics.</p>
 */
public final class RegionPlayerRouting {

	private static final java.util.concurrent.atomic.AtomicLong STAGED_CONNECTIONS =
			new java.util.concurrent.atomic.AtomicLong();
	private static final java.util.concurrent.atomic.AtomicLong REHOME_REGION =
			new java.util.concurrent.atomic.AtomicLong();
	private static final java.util.concurrent.atomic.AtomicLong REHOME_SERVER =
			new java.util.concurrent.atomic.AtomicLong();
	/** Respawn commands deliberately left on the server-thread packet queue. */
	private static final java.util.concurrent.atomic.AtomicLong RESPAWN_COMMANDS =
			new java.util.concurrent.atomic.AtomicLong();
	private static final java.util.concurrent.atomic.AtomicLong DEFERRED_CLOSED_TRANSPORT_TICKS =
			new java.util.concurrent.atomic.AtomicLong();
	private static final java.util.concurrent.atomic.AtomicLong DEFERRED_INVALID_PLAYER_TICKS =
			new java.util.concurrent.atomic.AtomicLong();

	private RegionPlayerRouting() {
	}

	public static boolean stageConnectionTick(Connection connection,
	                                          Runnable body) {
		FabricFoliaEngine engine = FabricFoliaMod.engine();
		if (engine == null || !stagingPlayerPath()) {
			return false;
		}
		PacketListener listener = connection.getPacketListener();
		if (!(listener instanceof ServerGamePacketListenerImpl gameListener)) {
			return false; // handshake/config/login or disconnecting: server thread
		}
		if (connection.isMemoryConnection()) {
			return false; // in-process client: its loop discipline is the server's own
		}
		ServerPlayer player = gameListener.player;
		if (!connection.isConnected()) {
			releaseStagedEntityBody(player, player == null || player.isRemoved());
			return false;
		}
		if (player == null || player.isRemoved() || player.level().isClientSide()) {
			releaseStagedEntityBody(player, true);
			return false;
		}
		if (!(player.level() instanceof ServerLevel level)) {
			return false;
		}
		RegionStageHub hub = RegionStageHub.hubFor(level);
		if (hub == null || !hub.stagingEnabled(RegionStageHub.Slice.PLAYER)) {
			return false;
		}
		if (!hub.stagePlayerConnection(player,
				position -> new StagedConnectionBody(position,
						connection::isConnected, () -> playerIsValid(connection), body))) {
			return false;
		}
		STAGED_CONNECTIONS.incrementAndGet();
		return true;
	}

	static final class StagedConnectionBody implements RegionStageHub.Positioned, Runnable {

		private final ChunkPos position;
		private final java.util.function.BooleanSupplier transportOpen;
		private final java.util.function.BooleanSupplier playerValid;
		private final Runnable body;

		StagedConnectionBody(ChunkPos position, java.util.function.BooleanSupplier transportOpen,
		                     java.util.function.BooleanSupplier playerValid, Runnable body) {
			this.position = position;
			this.transportOpen = transportOpen;
			this.playerValid = playerValid;
			this.body = body;
		}

		@Override
		public ChunkPos fabricfolia$position() {
			return position;
		}

		@Override
		public void run() {
			if (!transportOpen.getAsBoolean()) {
				DEFERRED_CLOSED_TRANSPORT_TICKS.incrementAndGet();
				deferToServerThread();
				return;
			}
			if (!playerValid.getAsBoolean()) {
				DEFERRED_INVALID_PLAYER_TICKS.incrementAndGet();
				deferToServerThread();
				return;
			}
			body.run();
		}

		private void deferToServerThread() {
			if (ThreadOwnership.current().kind() == ThreadContext.Kind.REGION) {
				ServerThreadDeferral.defer(body);
			} else {
				body.run();
			}
		}
	}

	static boolean playerIsValid(Connection connection) {
		if (!(connection.getPacketListener() instanceof ServerGamePacketListenerImpl gameListener)) {
			return false;
		}
		ServerPlayer player = gameListener.player;
		return player != null && !player.isRemoved() && !player.level().isClientSide();
	}

	private static void releaseStagedEntityBody(ServerPlayer player, boolean playerRemoved) {
		if (player == null || !(player.level() instanceof ServerLevel level)) {
			return;
		}
		RegionStageHub hub = RegionStageHub.hubFor(level);
		if (hub == null) {
			return;
		}
		if (playerRemoved) {
			hub.cancelPlayerEntityBody(player.getUUID());
		} else {
			hub.reclaimPlayerEntityBody(player.getUUID());
		}
	}

	/**
	 * The routing decision for work associated with a live game connection
	 * (a drained pending-action or an event-loop packet task): the region
	 * that owns the connection's player's chunk is where that work belongs.
	 *
	 * @return the owning world/chunk route, or null when connection-owner
	 *         routing does not apply (engine down, gate off, non-play
	 *         listener, removed player) — the caller falls back to the
	 *         vanilla destination (server thread).
	 */
	public static Route routeFor(Connection connection) {
		FabricFoliaEngine engine = FabricFoliaMod.engine();
		if (engine == null || !stagingPlayerPath()) {
			return null;
		}
		if (!(connection.getPacketListener() instanceof ServerGamePacketListenerImpl gameListener)) {
			return null;
		}
		ServerPlayer player = gameListener.player;
		if (player == null || player.isRemoved() || player.level().isClientSide()) {
			return null;
		}
		String worldKey = player.level().dimension().identifier().toString();
		ChunkPos pos = player.chunkPosition();
		return new Route(worldKey, pos.x(), pos.z());
	}

	/** A world/chunk ownership route for connection-associated work. */
	public record Route(String worldKey, int chunkX, int chunkZ) {
	}

	/**
	 * Identifies the vanilla client command that performs a player respawn.
	 * Kept as a small pure classifier so the packet-routing contract is
	 * testable without constructing a live player or listener.
	 */
	public static boolean isRespawnCommand(Packet<?> packet) {
		return packet instanceof ServerboundClientCommandPacket command
				&& command.getAction() == ServerboundClientCommandPacket.Action.PERFORM_RESPAWN;
	}

	public static boolean requiresServerThreadForPacket(Packet<?> packet) {
		return packet instanceof ServerboundContainerClickPacket
				|| packet instanceof ServerboundContainerButtonClickPacket
				|| packet instanceof ServerboundContainerClosePacket
				|| packet instanceof ServerboundContainerSlotStateChangedPacket
				|| packet instanceof ServerboundSetCreativeModeSlotPacket
				|| packet instanceof ServerboundPlayerActionPacket
				|| packet instanceof ServerboundUseItemOnPacket
				|| packet instanceof ServerboundUseItemPacket;
	}

	public static boolean canHandlePacketOnCurrentThread(Packet<?> packet,
			boolean processorThread, boolean ownerRegion) {
		return processorThread || (ownerRegion
				&& !isRespawnCommand(packet)
				&& !requiresServerThreadForPacket(packet));
	}

	/** Counts a respawn command deliberately left on the server-thread queue. */
	public static void noteRespawnToServerThread() {
		RESPAWN_COMMANDS.incrementAndGet();
	}

	/**
	 * The packet re-home protocol's region leg: called from the
	 * {@code PacketProcessor.scheduleIfPossible} capture when a handler
	 * re-home lands on a non-owner thread. Routes the handler execution to
	 * the region owning the listener's player when one exists.
	 *
	 * @return true when the packet was routed to a region (the original
	 *         schedule is skipped); false to fall through to vanilla's
	 *         server-thread processor queue. Respawn commands always take
	 *         the latter path while player-path staging is active.
	 */
	public static boolean schedulePacketToRegion(PacketListener listener,
	                                             Packet<?> packet) {
		FabricFoliaEngine engine = FabricFoliaMod.engine();
		if (engine == null || !stagingPlayerPath()) {
			return false;
		}
		if (requiresServerThreadForPacket(packet)) {
			noteRehomedToServer();
			return false;
		}
		if (isRespawnCommand(packet)) {
			// Do not cancel vanilla's scheduleIfPossible here. Its processor
			// queue is drained by MinecraftServer on the server thread, which
			// is the correct owner for PlayerList.respawn's replacement-player
			// construction and global state mutations.
			noteRespawnToServerThread();
			return false;
		}
		if (!(listener instanceof ServerGamePacketListenerImpl gameListener)) {
			return false;
		}
		ServerPlayer player = gameListener.player;
		if (player == null || player.isRemoved() || player.level().isClientSide()) {
			return false;
		}
		String worldKey = player.level().dimension().identifier().toString();
		WorldRegionizer regionizer = engine.regionizerFor(worldKey);
		RegionScheduler scheduler = engine.schedulerFor(worldKey);
		if (regionizer == null || scheduler == null) {
			return false;
		}
		ChunkPos pos = player.chunkPosition();
		Region region = regionizer.ownerOfChunk(pos.x(), pos.z());
		if (region == null) {
			return false;
		}
		boolean routed = scheduler.enqueue(region, () -> {
			ThreadOwnership.Context token = ThreadOwnership.enterRegion(region);
			try {
				safelyHandle(listener, packet);
			} finally {
				ThreadOwnership.exit(token);
			}
		});
		if (routed) {
			REHOME_REGION.incrementAndGet();
			return true;
		}
		// Region dead/closed between lookup and enqueue: vanilla's queue is
		// the fallback (the server thread still exists and pumps it).
		REHOME_SERVER.incrementAndGet();
		return false;
	}

	/**
	 * Whether the packet re-home check should treat the current context as
	 * "the same thread" as the listener: true when executing in the REGION
	 * context of the region that currently owns the listener's player's
	 * chunk. Called from the {@code PacketProcessor.isSameThread} redirect
	 * (any thread); the lookup is the same lock-free ownerOfChunk read the
	 * schedulers use — the regionizer's structure lock is not taken.
	 */
	public static boolean isOwnerRegion(ServerGamePacketListenerImpl listener) {
		if (ThreadOwnership.current().kind()
				!= com.palordersoftworks.fabricfolia.api.ThreadContext.Kind.REGION) {
			return false;
		}
		FabricFoliaEngine engine = FabricFoliaMod.engine();
		if (engine == null || !stagingPlayerPath()) {
			return false;
		}
		ServerPlayer player = listener.player;
		if (player == null || player.isRemoved() || player.level().isClientSide()) {
			return false;
		}
		String worldKey = player.level().dimension().identifier().toString();
		WorldRegionizer regionizer = engine.regionizerFor(worldKey);
		if (regionizer == null) {
			return false;
		}
		com.palordersoftworks.fabricfolia.api.RegionInfo current =
				ThreadOwnership.current().region();
		if (current == null) {
			return false;
		}
		ChunkPos pos = player.chunkPosition();
		Region owner = regionizer.ownerOfChunk(pos.x(), pos.z());
		return isWorldQualifiedOwner(worldKey, owner, current);
	}


	static boolean isWorldQualifiedOwner(String worldKey, Region owner,
			com.palordersoftworks.fabricfolia.api.RegionInfo current) {
		return worldKey != null && owner != null && current != null
				&& worldKey.equals(current.world())
				&& owner.regionId() == current.regionId();
	}

	/** Counts a packet that vanilla re-homed to the shared server queue. */
	public static void noteRehomedToServer() {
		REHOME_SERVER.incrementAndGet();
	}

	/** One-line summary for {@code /folia metrics}. */
		private static volatile boolean moveBudgetEnabled;
	private static volatile com.palordersoftworks.fabricfolia.scheduler.ChunkWorkBudget moveBudget;

	/**
	 * Tick-start reset for the movement chunk budget (server thread, once per
	 * tick from {@code FabricFoliaEngine.beginTickPhase}). Refreshes the
	 * enabled flag and per-tick cap from the engine gates, so no per-move
	 * config lookup happens on the hot path.
	 */
	public static void beginMoveBudgetTick() {
		FabricFoliaEngine engine = FabricFoliaMod.engine();
		boolean on = engine != null && engine.moveChunkBudgetActive();
		moveBudgetEnabled = on;
		if (!on) {
			moveBudget = null;
			return;
		}
		int cap = engine.moveChunksPerTickOrDefault();
		com.palordersoftworks.fabricfolia.scheduler.ChunkWorkBudget budget = moveBudget;
		if (budget == null || budget.perTick() != cap) {
			budget = new com.palordersoftworks.fabricfolia.scheduler.ChunkWorkBudget(cap);
			moveBudget = budget;
		}
		budget.beginTick();
	}

	/**
	 * Admission check for a player chunk touch (move collision or wall check).
	 * Counts the overlapped-but-unloaded columns with the non-loading
	 * {@code getChunkNow} probe and admits only what the tick's remaining
	 * budget covers. A refused touch is skipped for this tick and retried by
	 * the next client packet or physics tick once loading catches up, so no
	 * queue exists to bound and no replay can run for a logged-out player.
	 * Loaded terrain always admits free. Anything but the vanilla server
	 * thread bypasses (fail-open: region workers, client side, engine down).
	 */
	public static boolean admitPlayerMoveChunkTouch(ServerPlayer player, double dx, double dy, double dz) {
		com.palordersoftworks.fabricfolia.scheduler.ChunkWorkBudget budget = moveBudget;
		if (!moveBudgetEnabled || budget == null || player == null) {
			return true;
		}
		if (!(player.level() instanceof ServerLevel level) || !ServerThreadDeferral.isServerThread()) {
			return true;
		}
		if (!(level.getChunkSource() instanceof ServerChunkCache cache)) {
			return true;
		}
		AABB box = player.getBoundingBox();
		int minCX = chunkOf(Math.min(box.minX, box.minX + dx) - 1.0);
		int maxCX = chunkOf(Math.max(box.maxX, box.maxX + dx) + 1.0);
		int minCZ = chunkOf(Math.min(box.minZ, box.minZ + dz) - 1.0);
		int maxCZ = chunkOf(Math.max(box.maxZ, box.maxZ + dz) + 1.0);
		long spanX = (long) maxCX - minCX + 1;
		long spanZ = (long) maxCZ - minCZ + 1;
		if (spanX > 64 || spanZ > 64 || spanX * spanZ > 2048) {
			return budget.tryAdmit(Integer.MAX_VALUE);
		}
		int remaining = budget.remaining();
		int missing = 0;
		for (int cx = minCX; cx <= maxCX; cx++) {
			for (int cz = minCZ; cz <= maxCZ; cz++) {
				if (cache.getChunkNow(cx, cz) == null) {
					missing++;
				if (missing > remaining) {
						return budget.tryAdmit(missing);
					}
				}
			}
		}
		return budget.tryAdmit(missing);
	}

	private static int chunkOf(double block) {
		return (int) Math.floor(block / 16.0);
	}

	public static boolean moveBudgetArmed() {
		return moveBudgetEnabled && moveBudget != null;
	}

	private static final ThreadLocal<Long> MOVE_START = new ThreadLocal<>();

	public static void budgetTimingStart() {
		if (moveBudgetEnabled && ServerThreadDeferral.isServerThread()) {
			MOVE_START.set(Long.valueOf(System.nanoTime()));
		}
	}

	public static void budgetTimingEnd() {
		Long start = MOVE_START.get();
		if (start != null) {
			MOVE_START.remove();
			noteAdmittedMoveCost(System.nanoTime() - start.longValue());
		}
	}

	public static void noteAdmittedMoveCost(long nanos) {
		com.palordersoftworks.fabricfolia.scheduler.ChunkWorkBudget budget = moveBudget;
		if (moveBudgetEnabled && budget != null) {
			budget.noteCost(nanos);
		}
	}

	public static String moveBudgetLine() {
		com.palordersoftworks.fabricfolia.scheduler.ChunkWorkBudget budget = moveBudget;
		if (!moveBudgetEnabled || budget == null) {
			return "move chunk budget: off";
		}
		return "move chunk budget: admitted=" + budget.admitted()
				+ " admittedChunks=" + budget.admittedChunks()
				+ " deferred=" + budget.deferred()
				+ " ticksOver=" + budget.ticksOverBudget()
				+ " cap=" + budget.perTick()
				+ " remaining=" + budget.remaining()
				+ " cooldown=" + budget.cooldown();
	}

	public static String metricsLine() {
		return "player path: connection ticks staged=" + STAGED_CONNECTIONS.get()
				+ ", deferred(transport closed)=" + DEFERRED_CLOSED_TRANSPORT_TICKS.get()
				+ ", deferred(player invalid)=" + DEFERRED_INVALID_PLAYER_TICKS.get()
				+ ", packet rehomes region=" + REHOME_REGION.get()
				+ " server=" + REHOME_SERVER.get()
				+ ", respawns server-thread=" + RESPAWN_COMMANDS.get()
				+ ", " + moveBudgetLine();
	}

	public static long closedTransportDeferredTicks() {
		return DEFERRED_CLOSED_TRANSPORT_TICKS.get();
	}

	public static long invalidPlayerDeferredTicks() {
		return DEFERRED_INVALID_PLAYER_TICKS.get();
	}

	public static long deferredConnectionTicks() {
		return DEFERRED_CLOSED_TRANSPORT_TICKS.get() + DEFERRED_INVALID_PLAYER_TICKS.get();
	}

	private static boolean fabricfolia$physicsNeighborhoodLoaded(ServerPlayer player) {
		if (!(player.level() instanceof net.minecraft.server.level.ServerLevel level)) {
			return true;
		}
		RegionStageHub hub = RegionStageHub.hubFor(level);
		return hub != null && hub.vanillaNeighborhoodLoaded(player.chunkPosition());
	}

	private static boolean stagingPlayerPath() {
		return com.palordersoftworks.fabricfolia.FabricFoliaMod.playerPathStaging();
	}

	private static void safelyHandle(PacketListener listener, Packet<?> packet) {
		@SuppressWarnings({"unchecked", "rawtypes"})
		Packet<PacketListener> typed = (Packet<PacketListener>) (Packet) packet;
		handleTyped(listener, typed);
	}

	@SuppressWarnings("rawtypes")
	private static void handleTyped(PacketListener listener, Packet<PacketListener> packet) {
		if (!listener.shouldHandleMessage(packet)) {
			return;
		}
		try {
			packet.handle(listener);
		} catch (net.minecraft.server.RunningOnDifferentThreadException rehome) {
			// The handler decided it must run elsewhere (the owning region
			// changed between schedule and execute). Vanilla's protocol: the
			// throw is swallowed by Connection; the re-schedule decides where
			// the handler lands. Nothing to count — the new attempt recounts.
		} catch (ReportedException reported) {
			if (reported.getCause() instanceof OutOfMemoryError) {
				throw reported; // vanilla lets OOM rethrow out of the guard
			}
			reportPacketFailure(listener, packet, reported);
		} catch (Exception e) {
			reportPacketFailure(listener, packet, e);
		}
	}

	/**
	 * Mirrors vanilla's {@code ListenerAndPacket.handle} error triage: wrap
	 * non-reported exceptions through PacketUtils.makeReportedException
	 * (crash-report context), call onPacketError (which disconnects or
	 * rethrows), and log debug-side.
	 */
	@SuppressWarnings({"unchecked", "rawtypes"})
	private static void reportPacketFailure(PacketListener listener, Packet<?> packet, Exception e) {
		ReportedException toRethrow = (e instanceof ReportedException re)
				? re
				: PacketUtils.makeReportedException(e, (Packet) packet, listener);
		try {
			listener.onPacketError(packet, e);
		} catch (ReportedException rethrow) {
			throw rethrow;
		} catch (Exception handlerFailed) {
			com.palordersoftworks.fabricfolia.console.Console.error(
					"Packet handling failed in a region and onPacketError also failed", handlerFailed);
		}
		throw toRethrow;
	}
}
