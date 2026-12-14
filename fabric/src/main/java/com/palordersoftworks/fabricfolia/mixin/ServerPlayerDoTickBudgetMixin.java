package com.palordersoftworks.fabricfolia.mixin;

import com.palordersoftworks.fabricfolia.engine.RegionPlayerRouting;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Whole-tick half of the movement budget (opt-in
 * {@code gameplay.move-chunk-budget}, default off).
 *
 * <p>All per-tick player physics — travel, block effects, suffocation —
 * runs inside {@code ServerPlayer.doTick} on the server thread; the
 * entity-pass {@code ServerPlayer.tick} is bookkeeping and chunk-ticket
 * tracking only, so cancelling a starved {@code doTick} never stops
 * loading demand. When the admission helper refuses (fresh land, no
 * budget left), the tick's physics is skipped and retried next tick, and
 * the elapsed time feeds the slow-generation cooldown.</p>
 */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerDoTickBudgetMixin {

	@Inject(method = "doTick()V", at = @At("HEAD"), cancellable = true)
	private void fabricfolia$budgetPlayerDoTick(CallbackInfo ci) {
		ServerPlayer player = (ServerPlayer) (Object) this;
		RegionPlayerRouting.budgetTimingStart();
		if (!RegionPlayerRouting.admitPlayerMoveChunkTouch(player, 0.0, 0.0, 0.0)) {
			ci.cancel();
		}
	}

	@Inject(method = "doTick()V", at = @At("RETURN"))
	private void fabricfolia$timePlayerDoTick(CallbackInfo ci) {
		if (RegionPlayerRouting.moveBudgetArmed()) {
			RegionPlayerRouting.budgetTimingEnd();
		}
	}
}
