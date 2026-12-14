package com.palordersoftworks.fabricfolia.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

class StallProbeTest {

	@TempDir
	Path tempDir;

	@Test
	void startupInitializationIsSuppressedUntilTheFirstServerTick() {
		assertTrue(StallProbe.shouldSuppressPreFirstTick(0));
		assertTrue(StallProbe.shouldSuppressPreFirstTick(-1));
		assertFalse(StallProbe.shouldSuppressPreFirstTick(1));
	}

	@Test
	void emptyServerPauseIsSuppressedOnlyAfterConfiguredThreshold() {
		assertFalse(StallProbe.shouldSuppressEmptyPause(true, 60, 0, 1199));
		assertTrue(StallProbe.shouldSuppressEmptyPause(true, 60, 0, 1200));
		assertFalse(StallProbe.shouldSuppressEmptyPause(true, 60, 1, 1200));
		assertFalse(StallProbe.shouldSuppressEmptyPause(true, 0, 0, 1200));
		assertFalse(StallProbe.shouldSuppressEmptyPause(false, 60, 0, 1200));
	}

	@Test
	void dumpRetentionKeepsOnlyTenNewestStallFiles() throws IOException {
		long now = 2_000_000_000L;
		for (int i = 0; i < 12; i++) {
			Path file = tempDir.resolve(String.format("stall-%04d.log", i));
			Files.writeString(file, "dump-" + i);
			Files.setLastModifiedTime(file, FileTime.fromMillis(now + i));
		}
		Path unrelated = Files.writeString(tempDir.resolve("other.log"), "keep");
		StallProbe.pruneDumps(tempDir, now);
		List<String> remaining = listNames();
		assertEquals(11, remaining.size());
		assertFalse(remaining.contains("stall-0000.log"));
		assertFalse(remaining.contains("stall-0001.log"));
		assertTrue(remaining.contains("stall-0011.log"));
		assertTrue(Files.exists(unrelated));
	}

	@Test
	void dumpRetentionRemovesExpiredFiles() throws IOException {
		long now = 2_000_000_000L;
		Path expired = Files.writeString(tempDir.resolve("stall-expired.log"), "old");
		Files.setLastModifiedTime(expired, FileTime.fromMillis(now - 7L * 24 * 60 * 60 * 1000 - 1));
		Path recent = Files.writeString(tempDir.resolve("stall-recent.log"), "new");
		Files.setLastModifiedTime(recent, FileTime.fromMillis(now));
		StallProbe.pruneDumps(tempDir, now);
		assertFalse(Files.exists(expired));
		assertTrue(Files.exists(recent));
	}

	@Test
	void dumpRetentionEnforcesTotalByteLimit() throws IOException {
		long now = 2_000_000_000L;
		Path older = tempDir.resolve("stall-older.log");
		Path newer = tempDir.resolve("stall-newer.log");
		byte[] payload = new byte[6 * 1024 * 1024];
		Files.write(older, payload);
		Files.write(newer, payload);
		Files.setLastModifiedTime(older, FileTime.fromMillis(now - 1));
		Files.setLastModifiedTime(newer, FileTime.fromMillis(now));
		StallProbe.pruneDumps(tempDir, now);
		assertFalse(Files.exists(older));
		assertTrue(Files.exists(newer));
	}
	
	@Test
	void crawlVerdictWarnsBelowTwoTps() {
		assertTrue(StallProbe.isCrawl(0.0));
		assertTrue(StallProbe.isCrawl(1.99));
		assertFalse(StallProbe.isCrawl(2.0));
		assertFalse(StallProbe.isCrawl(20.0));
	}

	@Test
	void topServerFramesNamesInnermostCallsFirst() {
		Map<Thread, StackTraceElement[]> stacks = new HashMap<>();
		stacks.put(new Thread("Server thread"), new StackTraceElement[] {
					new StackTraceElement("net.minecraft.server.level.ChunkMap", "tick", "ChunkMap.java", 1),
					new StackTraceElement("net.minecraft.server.level.DistanceManager", "runAllUpdates",
							"DistanceManager.java", 2),
					new StackTraceElement("java.lang.Thread", "park", "Thread.java", 3),
		});
		stacks.put(new Thread("FabricFolia-worker-1"), new StackTraceElement[0]);
		assertEquals(List.of("ChunkMap.tick", "DistanceManager.runAllUpdates"),
				StallProbe.topServerFrames(stacks, 2));
	}

	@Test
	void topServerFramesEmptyWithoutServerThread() {
		assertTrue(StallProbe.topServerFrames(Map.of(), 4).isEmpty());
		assertTrue(StallProbe.topServerFrames(null, 4).isEmpty());
	}

	@Test
	void crawlMessageReportsEvidenceNeverPresumedCause() {
		String on = StallProbe.crawlMessage(0.0,
				List.of("ChunkMap.tick", "DistanceManager.runAllUpdates"), "stall-crawl-x.log", true);
		assertTrue(on.contains("0.00 TPS"));
		assertTrue(on.contains("ChunkMap.tick"));
		assertTrue(on.contains("stall-crawl-x.log"));
		assertTrue(on.contains("Regionized execution is ON"));
		assertFalse(on.contains("entity-clump"));
		assertTrue(!on.contains("enable regionized execution") && !on.contains("enable it"), on);
		String off = StallProbe.crawlMessage(1.5, List.of(), "<write failed>", false);
		assertTrue(off.contains("<unsampled>"));
		assertTrue(off.contains("Regionized execution is OFF"));
		assertTrue(off.contains("Do not enable staged gameplay"));
	}

	@Test
	void driftVerdictWarnsAtThirtySeconds() {
		assertFalse(StallProbe.isDrift(29_999_999_999L));
		assertTrue(StallProbe.isDrift(30_000_000_000L));
		assertTrue(StallProbe.isDrift(59_000_000_000L));
		assertFalse(StallProbe.isDrift(0L));
	}

	@Test
	void driftMessageReportsEvidenceNeverPresumedCause() {
		String msg = StallProbe.driftMessage(31.5,
				List.of("ServerChunkCache.getChunk", "Entity.move"), "stall-drift-x.log");
		assertTrue(msg.contains("31.5s"));
		assertTrue(msg.contains("kill at 60s"));
		assertTrue(msg.contains("ServerChunkCache.getChunk"));
		assertTrue(msg.contains("stall-drift-x.log"));
		assertFalse(msg.contains("entity-clump"));
		assertTrue(msg.contains("Do not enable staged gameplay"));
		String unsampled = StallProbe.driftMessage(45.0, List.of(), "<write failed>");
		assertTrue(unsampled.contains("<unsampled>"));
	}

	private List<String> listNames() throws IOException {
		try (var files = Files.list(tempDir)) {
			return files.map(path -> path.getFileName().toString()).sorted().toList();
		}
	}
}
