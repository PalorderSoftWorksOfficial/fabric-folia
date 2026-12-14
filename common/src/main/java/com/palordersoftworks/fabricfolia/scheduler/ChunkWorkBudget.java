package com.palordersoftworks.fabricfolia.scheduler;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-tick admission budget for synchronous chunk work (fail-closed movement pacing).
 *
 * <p>Two rules share one pool: a count cap per tick bounds the worst single
 * tick, and a slow-generation cooldown bounds the sustained trickle — one
 * admitted multi-second generation freezes further admissions for a few
 * ticks, so continuous travel into fresh land paces to chunk-loading
 * speed instead of accumulating watchdog drift. Zero-cost touches (already
 * loaded terrain) always admit, even on cooldown.</p>
 */
public final class ChunkWorkBudget {

	/** A single admitted generation slower than this freezes admissions. */
	public static final long SLOW_NANOS = 200_000_000L;
	/** Ticks admissions stay frozen after one slow generation. */
	public static final int COOLDOWN_TICKS = 10;

	private final int perTick;
	private int remaining;
	private int cooldown;
	private boolean dirtyTick;
	private final AtomicLong admitted = new AtomicLong();
	private final AtomicLong admittedChunks = new AtomicLong();
	private final AtomicLong deferred = new AtomicLong();
	private final AtomicLong ticksOverBudget = new AtomicLong();

	public ChunkWorkBudget(int perTick) {
		if (perTick < 1) {
			throw new IllegalArgumentException("perTick=" + perTick);
		}
		this.perTick = perTick;
		this.remaining = perTick;
	}

	public int perTick() {
		return perTick;
	}

	public void beginTick() {
		remaining = perTick;
		if (cooldown > 0) {
			cooldown--;
		}
		dirtyTick = false;
	}

	/**
	 * Feeds back how long an admitted touch actually took. Slow means the
	 * touch hit synchronous generation: freeze admissions for a few ticks.
	 */
	public void noteCost(long nanos) {
		if (nanos >= SLOW_NANOS) {
			cooldown = COOLDOWN_TICKS;
		}
	}

	public boolean tryAdmit(int chunks) {
		if (chunks <= 0) {
			admitted.incrementAndGet();
			return true;
		}
		if (cooldown <= 0 && chunks <= remaining) {
			remaining -= chunks;
			admitted.incrementAndGet();
			admittedChunks.addAndGet(chunks);
			return true;
		}
		deferred.incrementAndGet();
		if (!dirtyTick) {
			dirtyTick = true;
			ticksOverBudget.incrementAndGet();
		}
		return false;
	}

	public int remaining() {
		return remaining;
	}

	public int cooldown() {
		return cooldown;
	}

	public long admitted() {
		return admitted.get();
	}

	public long admittedChunks() {
		return admittedChunks.get();
	}

	public long deferred() {
		return deferred.get();
	}

	public long ticksOverBudget() {
		return ticksOverBudget.get();
	}
}
