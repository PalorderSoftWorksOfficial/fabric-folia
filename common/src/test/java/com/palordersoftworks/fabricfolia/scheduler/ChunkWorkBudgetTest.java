package com.palordersoftworks.fabricfolia.scheduler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ChunkWorkBudgetTest {

	@Test
	void admitsWithinBudgetAndCountsChunks() {
		ChunkWorkBudget budget = new ChunkWorkBudget(16);
		assertTrue(budget.tryAdmit(9));
		assertTrue(budget.tryAdmit(7));
		assertEquals(0, budget.remaining());
		assertEquals(2, budget.admitted());
		assertEquals(16, budget.admittedChunks());
		assertEquals(0, budget.deferred());
	}

	@Test
	void defersBeyondBudgetAndResumesNextTick() {
		ChunkWorkBudget budget = new ChunkWorkBudget(16);
		assertTrue(budget.tryAdmit(16));
		assertFalse(budget.tryAdmit(1));
		assertEquals(1, budget.deferred());
		assertEquals(1, budget.ticksOverBudget());
		budget.beginTick();
		assertEquals(16, budget.remaining());
		assertTrue(budget.tryAdmit(1));
		assertEquals(2, budget.admitted());
	}

	@Test
	void zeroCostWorkAlwaysAdmittedEvenWhenExhausted() {
		ChunkWorkBudget budget = new ChunkWorkBudget(4);
		assertTrue(budget.tryAdmit(4));
		assertFalse(budget.tryAdmit(1));
		assertTrue(budget.tryAdmit(0));
		assertTrue(budget.tryAdmit(-3));
		assertEquals(3, budget.admitted());
		assertEquals(4, budget.admittedChunks());
	}

	@Test
	void ticksOverBudgetCountedOncePerTick() {
		ChunkWorkBudget budget = new ChunkWorkBudget(2);
		assertFalse(budget.tryAdmit(3));
		assertFalse(budget.tryAdmit(3));
		assertFalse(budget.tryAdmit(3));
		assertEquals(3, budget.deferred());
		assertEquals(1, budget.ticksOverBudget());
		budget.beginTick();
		assertFalse(budget.tryAdmit(3));
		assertEquals(2, budget.ticksOverBudget());
	}

	@Test
	void oversizedRequestDefersWithoutConsuming() {
		ChunkWorkBudget budget = new ChunkWorkBudget(16);
		assertFalse(budget.tryAdmit(100));
		assertEquals(16, budget.remaining());
		assertEquals(0, budget.admittedChunks());
		budget.beginTick();
		assertFalse(budget.tryAdmit(100));
		assertEquals(16, budget.remaining());
	}

	@Test
	void invalidPerTickRejected() {
		assertThrows(IllegalArgumentException.class, () -> new ChunkWorkBudget(0));
		assertThrows(IllegalArgumentException.class, () -> new ChunkWorkBudget(-5));
	}

	@Test
	void slowGenerationFreezesAdmissionsForCooldownTicks() {
		ChunkWorkBudget budget = new ChunkWorkBudget(16);
		assertTrue(budget.tryAdmit(4));
		budget.noteCost(500_000_000L);
		assertFalse(budget.tryAdmit(1));
		assertTrue(budget.tryAdmit(0));
		for (int i = 0; i < ChunkWorkBudget.COOLDOWN_TICKS; i++) {
			budget.beginTick();
		}
		assertTrue(budget.tryAdmit(1));
	}

	@Test
	void fastGenerationNeverFreezes() {
		ChunkWorkBudget budget = new ChunkWorkBudget(16);
		budget.noteCost(1_000_000L);
		assertTrue(budget.tryAdmit(16));
		assertEquals(0, budget.cooldown());
	}

	@Test
	void cooldownDefersCountTowardTicksOverBudget() {
		ChunkWorkBudget budget = new ChunkWorkBudget(16);
		budget.noteCost(ChunkWorkBudget.SLOW_NANOS);
		assertFalse(budget.tryAdmit(1));
		assertEquals(1, budget.ticksOverBudget());
	}
}
