package com.palordersoftworks.fabricfolia.engine;

import com.palordersoftworks.fabricfolia.console.Console;
import com.palordersoftworks.fabricfolia.patches.PatchRegistry;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Watches tick progress from a daemon thread (one int read per park window).
 * Two failure modes, both seen live on the clump world:
 * (1) a GENUINE hang (tickCount frozen) — dumps every thread's stack plus a
 * per-dimension entity-section census (reference counts, identity-duplicates,
 * tick-list sizes) so storage corruption can be told from runaway volume;
 * (2) the watchdog-kill trajectory — tickCount keeps advancing but below
 * ~1.67 TPS, so 26.2's drift-based watchdog (kill iff now−nextTickTime>60s,
 * re-based only every 100 ticks) kills the server with the misleading
 * "A single server tick took…" wording and NO warnings in between; the probe
 * warns up front WITH a stack dump of the burn site (the frozen-tick dump
 * never fires for a crawl, since tickCount advances) and a message that
 * reports the measured frames — never a presumed cause.
 * (3) the same kill reached WITHOUT a 30s sub-2-TPS window: periodic
 * multi-second stalls (fast travel into fresh terrain) accumulate drift
 * while the windowed TPS stays above the crawl line, so (2) never fires
 * before the 60s kill — seen live 2026-12-14 (RCON tp storm, watchdog
 * crash naming getChunk/managedBlock under Entity.move). The probe also
 * watches the watchdog's own clock (now−getNextTickTime, same getter and
 * same Util.getNanos clock the watchdog uses) and dumps at 30s drift —
 * about 30s before the kill. Diagnostics only: never touches game state,
 * never suppresses the failure itself.
 */
public final class StallProbe {

	private static final long POLL_MILLIS = 500;
	private static final long STALL_MILLIS = 5000;
	private static final long DUMP_GAP_MILLIS = 8000;
	private static final int MAX_DUMP_FILES = 10;
	private static final long MAX_DUMP_BYTES = 10L * 1024 * 1024;
	private static final long MAX_DUMP_AGE_MILLIS = 7L * 24 * 60 * 60 * 1000;
	private static final int MAX_DUMP_CHARS = 250_000;
	/**
	 * Watchdog-kill trajectory (26.2 bytecode: kill iff now−nextTickTime > 60s;
	 * nextTickTime re-bases only every 100 ticks): at TPS below ~1.67 the
	 * re-base interval alone exceeds 60s and the watchdog kills WITHOUT a
	 * single hung tick. 2.0 TPS warns before the trajectory is unrecoverable.
	 */
	private static final double CRAWL_KILL_TPS = 2.0;
	private static final long CRAWL_WINDOW_NANOS = 30_000_000_000L;
	/**
	 * Drift trajectory (same clock the 26.2 watchdog kills on:
	 * Util.getNanos() − getNextTickTime() > 60s). Warn + dump at 30s so a
	 * kill by accumulated stalls is captured even when no 30s window ever
	 * reads sub-2 TPS. Clears below 10s (hysteresis against catch-up noise).
	 */
	private static final long DRIFT_WARN_NANOS = 30_000_000_000L;
	private static final long DRIFT_CLEAR_NANOS = 10_000_000_000L;
	private static final int MAX_SECTIONS_REPORTED = 25;

	private static volatile Thread thread;
	private static volatile boolean stop;

	private StallProbe() {
	}

	public static synchronized void start(MinecraftServer server) {
		if (thread != null) {
			return;
		}
		stop = false;
		Thread t = new Thread(() -> run(server), "FabricFolia-StallProbe");
		t.setDaemon(true);
		thread = t;
		t.start();
	}

	public static synchronized void stop() {
		stop = true;
		Thread t = thread;
		thread = null;
		if (t != null) {
			t.interrupt();
			try {
				t.join(1500);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	private static void run(MinecraftServer server) {
		try {
			pruneDumps(Path.of("stall-probes"), System.currentTimeMillis());
		} catch (IOException e) {
			Console.error("StallProbe: unable to prune old dump files: " + e);
		}
		Access access;
		try {
			access = new Access();
		} catch (Throwable t) {
			// Version drift in vanilla field names: diagnostics degrade to
			// thread stacks only, never a crash.
			Console.error("StallProbe: entity census unavailable (" + t + "); thread stacks only");
			access = null;
		}
		int lastTick = -1;
		long lastProgress = System.nanoTime();
		long lastDump = 0;
		boolean reported = false;
		int crawlTickBase = -1;
		long crawlWindowStart = 0;
		boolean crawlReported = false;
		boolean driftReported = false;
		while (!stop) {
			try {
				Thread.sleep(POLL_MILLIS);
			} catch (InterruptedException e) {
				return;
			}
			try {
				int tick = server.getTickCount();
				long now = System.nanoTime();
				if (shouldSuppressPreFirstTick(tick)) {
					lastTick = tick;
					lastProgress = now;
					lastDump = now;
					reported = false;
					crawlTickBase = tick;
					crawlWindowStart = now;
					crawlReported = false;
					driftReported = false;
					continue;
				}
				if (access != null && isIntentionallyPaused(server, access)) {
					lastTick = tick;
					lastProgress = now;
					lastDump = now;
					reported = false;
					crawlTickBase = tick;
					crawlWindowStart = now;
					crawlReported = false;
					driftReported = false;
					continue;
				}
				if (crawlTickBase < 0) {
					crawlTickBase = tick;
					crawlWindowStart = now;
				} else if (now - crawlWindowStart >= CRAWL_WINDOW_NANOS) {
					double tps = (tick - crawlTickBase) * 1_000_000_000.0 / (now - crawlWindowStart);
					if (isCrawl(tps) && !crawlReported) {
						crawlReported = true;
						// A crawl is NOT a hang: tickCount advances, so the
						// frozen-tick dump below never fires and previously
						// this path captured zero evidence while blaming
						// entity clumps. Capture the burn site now: the
						// server thread's stack shows exactly where ticks
						// burn (chunk generation, move(), quiesce, ...).
						Map<Thread, StackTraceElement[]> stacks = Thread.getAllStackTraces();
						Path crawlFile = dump("crawl", server, access, tick,
								(now - crawlWindowStart) / 1_000_000, stacks);
						Console.error(crawlMessage(tps, topServerFrames(stacks, 4),
								crawlFile == null ? "<write failed>" : crawlFile.toString(),
								PatchRegistry.isEnabled("regionize-chunk-load")));
					} else if (!isCrawl(tps) && crawlReported) {
						crawlReported = false;
						Console.error("StallProbe: tick rate recovered (" + String.format(java.util.Locale.ROOT, "%.2f", tps) + " TPS)");
					}
					crawlTickBase = tick;
					crawlWindowStart = now;
				}
				// Drift trajectory: the watchdog's own clock. Fires on kills by
				// accumulated stalls that never trip the 30s TPS window above.
				long driftNanos = Util.getNanos() - server.getNextTickTime();
				if (isDrift(driftNanos) && !driftReported) {
					driftReported = true;
					Map<Thread, StackTraceElement[]> stacks = Thread.getAllStackTraces();
					Path driftFile = dump("drift", server, access, tick,
							driftNanos / 1_000_000, stacks);
					Console.error(driftMessage(driftNanos / 1_000_000_000.0,
							topServerFrames(stacks, 4),
							driftFile == null ? "<write failed>" : driftFile.toString()));
				} else if (driftNanos < DRIFT_CLEAR_NANOS && driftReported) {
					driftReported = false;
					Console.error("StallProbe: tick drift recovered (" + String.format(java.util.Locale.ROOT, "%.1f", driftNanos / 1_000_000_000.0) + "s)");
				}
				if (tick != lastTick) {
					if (reported) {
						Console.error("StallProbe: tick progress resumed after "
								+ (now - lastProgress) / 1_000_000 + "ms");
						reported = false;
					}
					lastTick = tick;
					lastProgress = now;
					continue;
				}
								long stalled = (now - lastProgress) / 1_000_000;
				if (stalled >= STALL_MILLIS && now - lastDump >= DUMP_GAP_MILLIS) {
					lastDump = now;
					reported = true;
				Path file = dump("stall", server, access, tick, stalled, Thread.getAllStackTraces());
					if (file == null) {
						Console.error("StallProbe: tick stalled " + stalled + "ms without progress; evidence could not be written");
					} else {
						Console.error("StallProbe: tick stalled " + stalled + "ms without progress; evidence -> " + file);
					}
				}
			} catch (Throwable t) {
				Console.error("StallProbe: probe iteration failed: " + t);
			}
		}
	}

	static boolean shouldSuppressPreFirstTick(int tickCount) {
		return tickCount <= 0;
	}

	static boolean shouldSuppressEmptyPause(boolean dedicatedServer, int pauseSeconds, int onlinePlayers, int emptyTicks) {
		if (!dedicatedServer || pauseSeconds <= 0 || onlinePlayers != 0 || emptyTicks < 0) {
			return false;
		}
		return emptyTicks >= pauseSeconds * 20L;
	}

	private static boolean isIntentionallyPaused(MinecraftServer server, Access access) {
		if (!(server instanceof DedicatedServer dedicatedServer)) {
			return false;
		}
		try {
			return shouldSuppressEmptyPause(true, dedicatedServer.pauseWhenEmptySeconds(),
					dedicatedServer.getPlayerList().getPlayerCount(), access.emptyTicks.getInt(server));
		} catch (IllegalAccessException e) {
			Console.error("StallProbe: unable to read empty-server pause state: " + e);
			return false;
		}
	}

	private static long lastModified(Path file) {
		try {
			return Files.getLastModifiedTime(file).toMillis();
		} catch (IOException e) {
			return Long.MIN_VALUE;
		}
	}

	static void pruneDumps(Path dir, long nowMillis) throws IOException {
		if (!Files.isDirectory(dir)) {
			return;
		}
		List<Path> files;
		try (var stream = Files.list(dir)) {
			files = stream.filter(Files::isRegularFile)
					.filter(path -> path.getFileName().toString().startsWith("stall-"))
					.filter(path -> path.getFileName().toString().endsWith(".log"))
					.toList();
		}
		files = new ArrayList<>(files);
		files.sort((left, right) -> Long.compare(lastModified(right), lastModified(left)));
		long retainedBytes = 0;
		int retainedFiles = 0;
		for (Path file : files) {
			long modified = Files.getLastModifiedTime(file).toMillis();
			long size = Files.size(file);
			boolean expired = nowMillis - modified > MAX_DUMP_AGE_MILLIS;
			boolean countExceeded = retainedFiles >= MAX_DUMP_FILES;
			boolean bytesExceeded = size > MAX_DUMP_BYTES - retainedBytes;
			if (expired || countExceeded || bytesExceeded) {
				Files.deleteIfExists(file);
			} else {
				retainedFiles++;
				retainedBytes += size;
			}
		}
	}

	/**
	 * @return true when {@code tps} is on the watchdog-kill trajectory
	 * (below the 2.0 warning line; the kill itself needs &lt; ~1.67).
	 */
	static boolean isCrawl(double tps) {
		return tps < CRAWL_KILL_TPS;
	}

	/**
	 * @return true when the watchdog's own clock is on the kill trajectory
	 * (26.2 kills past 60s drift; warn at 30s so accumulated stalls are
	 * captured even when no TPS window ever reads sub-2).
	 */
	static boolean isDrift(long driftNanos) {
		return driftNanos >= DRIFT_WARN_NANOS;
	}

	/**
	 * The drift report: measured seconds of watchdog drift, the sampled burn
	 * site, and the dump file — never a presumed cause. Points at the same
	 * mitigations as the crawl report: the kill it precedes is the 60s
	 * drift kill, and fast travel into fresh terrain burns per-tick chunk
	 * generation on the server thread either way.
	 */
	static String driftMessage(double driftSeconds, List<String> topFrames, String dumpPath) {
		StringBuilder sb = new StringBuilder(512);
		sb.append("StallProbe: watchdog drift at ")
			.append(String.format(java.util.Locale.ROOT, "%.1f", driftSeconds))
			.append("s (kill at 60s) — accumulated stalls, not one hung tick. Burn site "
					+ "(server thread top frames): ")
			.append(topFrames.isEmpty() ? "<unsampled>" : String.join(" < ", topFrames))
			.append(". Evidence -> ").append(dumpPath).append(". ");
		sb.append("Pre-generate the world or lower view/simulation distance; "
				+ "see the dump's server-thread stack for the exact burn site. "
				+ "Do not enable staged gameplay unless the installed mods and "
				+ "contraptions are compatible with region-worker execution.");
		return sb.toString();
	}

	/**
	 * Top-of-stack summary of the server thread for the crawl message: the
	 * frames that name where ticks burn, most-recent call first, outer
	 * frames omitted. Empty when the server thread was not sampled.
	 */
	static List<String> topServerFrames(Map<Thread, StackTraceElement[]> stacks, int limit) {
		if (stacks == null) {
			return List.of();
		}
		for (Map.Entry<Thread, StackTraceElement[]> e : stacks.entrySet()) {
			if (!e.getKey().getName().equals("Server thread")) {
				continue;
			}
			List<String> frames = new ArrayList<>();
			for (StackTraceElement el : e.getValue()) {
				if (frames.size() >= limit) {
					break;
				}
				String cls = el.getClassName();
				frames.add(cls.substring(cls.lastIndexOf('.') + 1) + "." + el.getMethodName());
			}
			return frames;
		}
		return List.of();
	}

	/**
	 * The crawl report: measured TPS, the sampled burn site, and the dump
	 * file — never a presumed cause. The mitigation hint depends on whether
	 * regionized execution is actually active: suggesting it when it is
	 * already on (the fast-travel chunk-generation storm runs on the
	 * server thread either way) burned a real debugging session.
	 */
	static String crawlMessage(double tps, List<String> topFrames, String dumpPath, boolean regionized) {
		StringBuilder sb = new StringBuilder(512);
		sb.append("StallProbe: sustained crawl at ")
				.append(String.format(java.util.Locale.ROOT, "%.2f", tps))
				.append(" TPS — the tick loop is PROGRESSING (not hung), but below ~1.67 TPS the "
						+ "watchdog's 100-tick re-base cannot cap its 60s drift limit: a kill is on "
						+ "this trajectory. Burn site (server thread top frames): ")
				.append(topFrames.isEmpty() ? "<unsampled>" : String.join(" < ", topFrames))
				.append(". Evidence -> ").append(dumpPath).append(". ");
		if (regionized) {
			sb.append("Regionized execution is ON: per-tick chunk generation/loading for "
					+ "fast travel still runs on the server thread. Pre-generate the world, "
					+ "lower view/simulation distance, or raise max-tick-time; see the dump's "
					+ "server-thread stack for the exact burn site.");
		} else {
			sb.append("Regionized execution is OFF: pre-generate the world or lower "
					+ "view/simulation distance; see the dump's server-thread stack for the "
					+ "exact burn site. Do not enable staged gameplay unless the installed mods and "
					+ "contraptions are compatible with region-worker execution.");
		}
		return sb.toString();
	}

	private static Path dump(String kind, MinecraftServer server, Access access, int tick, long stalledMillis,
			Map<Thread, StackTraceElement[]> stacks) {
		StringBuilder sb = new StringBuilder(64 * 1024);
		sb.append(kind).append('=').append(stalledMillis).append("ms tickCount=").append(tick)
				.append(" at ").append(LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)).append('\n');
		try {
			if (stacks == null) {
				stacks = Thread.getAllStackTraces();
			}
			StackTraceElement[] serverStack = null;
			for (Map.Entry<Thread, StackTraceElement[]> e : stacks.entrySet()) {
				Thread th = e.getKey();
				if (th.getName().equals("Server thread")) {
					serverStack = e.getValue();
					continue;
				}
				if (th.getState() != Thread.State.RUNNABLE || !th.getName().startsWith("FabricFolia")) {
					continue;
				}
				sb.append("\n--- ").append(th.getName()).append(" (RUNNABLE) ---\n");
				for (StackTraceElement el : e.getValue()) {
					sb.append("    at ").append(el).append('\n');
				}
			}
			if (serverStack != null) {
				sb.append("\n=== SERVER THREAD (the stuck tick) ===\n");
				for (StackTraceElement el : serverStack) {
					sb.append("    at ").append(el).append('\n');
				}
			}
			if (access != null) {
				appendCensus(server, access, sb);
			}
		} catch (Throwable t) {
			sb.append("\ncensus failed: ").append(t).append('\n');
		}
		try {
			Path dir = Path.of("stall-probes");
			Files.createDirectories(dir);
			Path file = dir.resolve("stall-" + ("stall".equals(kind) ? "" : kind + "-")
					+ LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) + ".log");
			String output = sb.length() > MAX_DUMP_CHARS
					? sb.substring(0, MAX_DUMP_CHARS) + "\n[diagnostic output truncated]\n"
					: sb.toString();
			Files.writeString(file, output, StandardCharsets.UTF_8);
			pruneDumps(dir, System.currentTimeMillis());
			return file;
		} catch (IOException e) {
			Console.error("StallProbe: unable to write or prune diagnostic dump: " + e);
			return null;
		}
	}

	private static void appendCensus(MinecraftServer server, Access access, StringBuilder sb) {
		for (ServerLevel level : server.getAllLevels()) {
			sb.append("\n=== dimension ").append(level.dimension().identifier()).append(" ===\n");
			try {
				Object entityManager = access.entityManager.get(level);
				@SuppressWarnings("unchecked")
				PersistentEntitySectionManager<Entity> manager =
						(PersistentEntitySectionManager<Entity>) entityManager;
				Object sectionStorage = access.sectionStorage.get(manager);
				@SuppressWarnings("unchecked")
				EntitySectionStorage<Entity> storage = (EntitySectionStorage<Entity>) sectionStorage;
				Object sectionsRaw = access.sections.get(storage);
				@SuppressWarnings("unchecked")
				Map<Long, EntitySection<Entity>> sections = (Map<Long, EntitySection<Entity>>) sectionsRaw;
				EntityTickList tickList = (EntityTickList) access.entityTickList.get(level);

				long totalRefs = 0;
				long duplicateRefs = 0;
				int distinct = 0;
				IdentityHashMap<Object, Boolean> seen = new IdentityHashMap<>();
				List<long[]> biggest = new ArrayList<>();
				try {
					Object active = access.tickActive.get(tickList);
					Object passive = access.tickPassive.get(tickList);
					Object iterated = access.tickIterated.get(tickList);
					sb.append("tickList active=").append(access.sizeOf(active))
							.append(" passive=").append(access.sizeOf(passive))
							.append(" iterated=").append(access.sizeOf(iterated)).append('\n');
				} catch (Throwable t) {
					sb.append("tickList census unavailable: ").append(t).append('\n');
				}
				for (Map.Entry<Long, EntitySection<Entity>> e : sections.entrySet()) {
					EntitySection<Entity> section = e.getValue();
					List<Entity> instances = access.instancesOf(section);
					int size = instances.size();
					if (size == 0) {
						continue;
					}
					totalRefs += size;
					int localDup = 0;
					IdentityHashMap<Object, Boolean> local = size > 1 ? new IdentityHashMap<>() : null;
					String sample = null;
					for (int i = 0; i < size; i++) {
						Entity ent = instances.get(i);
						if (local != null && local.put(ent, Boolean.TRUE) != null) {
							localDup++;
						}
						if (seen.put(ent, Boolean.TRUE) == null) {
							distinct++;
						}
						if (sample == null && ent != null) {
							sample = describe(ent);
						}
					}
					duplicateRefs += localDup;
					if (size > 100) {
						biggest.add(new long[] {e.getKey(), size, localDup});
						if (biggest.size() == 1) {
							sb.append("largest section key=").append(e.getKey())
									.append(" size=").append(size)
									.append(" intra-dups=").append(localDup)
									.append(" sample: ").append(sample).append('\n');
						}
					}
				}
				int known = access.knownUuids(manager).size();
				sb.append("sections=").append(sections.size())
						.append(" totalRefs=").append(totalRefs)
						.append(" distinctEntities=").append(distinct)
						.append(" intraSectionDuplicateRefs=").append(duplicateRefs)
						.append(" knownUuids=").append(known).append('\n');
				biggest.sort((a, b) -> Long.compare(b[1], a[1]));
				for (int i = 0; i < Math.min(biggest.size(), MAX_SECTIONS_REPORTED); i++) {
					long[] row = biggest.get(i);
					sb.append("  section key=").append(row[0])
							.append(" size=").append(row[1])
							.append(" intra-dups=").append(row[2]).append('\n');
				}
			} catch (Throwable t) {
				sb.append("dimension census failed: ").append(t).append('\n');
			}
		}
	}

	private static String describe(Entity ent) {
		try {
			return ent.getType().getDescription().getString() + " id=" + ent.getId()
					+ " pos=(" + ent.getX() + "," + ent.getY() + "," + ent.getZ() + ")"
					+ " removed=" + ent.isRemoved();
		} catch (Throwable t) {
			return "entity describe failed: " + t;
		}
	}

	private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
		Field f = owner.getDeclaredField(name);
		f.setAccessible(true);
		return f;
	}

	private static final class Access {
		final Field entityManager;
		final Field sectionStorage;
		final Field sections;
		final Field entityTickList;
		final Field emptyTicks;
		final Field sectionStorageField;
		final Field sectionInstances;
		final Field tickActive;
		final Field tickPassive;
		final Field tickIterated;
		final Field knownUuids;

		Access() throws ReflectiveOperationException {
			entityManager = field(ServerLevel.class, "entityManager");
			sectionStorage = field(PersistentEntitySectionManager.class, "sectionStorage");
			sections = field(EntitySectionStorage.class, "sections");
			entityTickList = field(ServerLevel.class, "entityTickList");
			emptyTicks = field(MinecraftServer.class, "emptyTicks");
			sectionStorageField = field(EntitySection.class, "storage");
			Class<?> multiMap = Class.forName("net.minecraft.util.ClassInstanceMultiMap");
			sectionInstances = field(multiMap, "allInstances");
			tickActive = field(EntityTickList.class, "active");
			tickPassive = field(EntityTickList.class, "passive");
			tickIterated = field(EntityTickList.class, "iterated");
			knownUuids = field(PersistentEntitySectionManager.class, "knownUuids");
		}

		@SuppressWarnings("unchecked")
		List<Entity> instancesOf(EntitySection<Entity> section) throws IllegalAccessException {
			Object storage = sectionStorageField.get(section);
			return (List<Entity>) sectionInstances.get(storage);
		}

		@SuppressWarnings("unchecked")
		java.util.Set<java.util.UUID> knownUuids(Object manager) throws IllegalAccessException {
			return (java.util.Set<java.util.UUID>) knownUuids.get(manager);
		}

		int sizeOf(Object map) {
			if (map instanceof java.util.Map<?, ?> m) {
				return m.size();
			}
			if (map instanceof it.unimi.dsi.fastutil.objects.Object2IntMap<?> m) {
				return m.size();
			}
			if (map instanceof it.unimi.dsi.fastutil.ints.Int2ObjectMap<?> m) {
				return m.size();
			}
			return -1;
		}
	}
}
