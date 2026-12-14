package com.palordersoftworks.fabricfolia.mixin;

import com.palordersoftworks.fabricfolia.engine.RegionPlayerRouting;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Per-tick chunk budget for player movement (opt-in
 * {@code gameplay.move-chunk-budget}, default off).
 *
 * <p>Fast travel into fresh terrain kills the server inside synchronous
 * chunk generation: {@code Entity.move} collision lookups and
 * {@code Entity.isInWall} suffocation checks reach
 * {@code ServerChunkCache.getChunk}, which parks the server thread in
 * {@code managedBlock} until worldgen finishes (two live watchdog kills,
 * same frames). The budget admits only what the tick has left, counted
 * with the non-loading {@code getChunkNow} probe; a refused touch is
 * skipped for this tick and retried by the next client packet or physics
 * tick once loading catches up. Loaded terrain always admits free, and
 * anything but the vanilla server thread bypasses, so vanilla pacing is
 * unchanged when the flag is off (one volatile read per move). A second
 * rule bounds the sustained trickle the count cap cannot see: an admitted
 * touch slower than 200ms freezes admissions for ten ticks (measured at
 * method exit), so continuous travel into fresh land paces to
 * chunk-loading speed instead of accumulating watchdog drift.</p>
 */
@Mixin(Entity.class)
public abstract class EntityMoveBudgetMixin {

	@Inject(method = "move(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V",
			at = @At("HEAD"), cancellable = true)
	private void fabricfolia$budgetPlayerMove(MoverType type, Vec3 vec, CallbackInfo ci) {
		if ((Object) this instanceof ServerPlayer player) {
			RegionPlayerRouting.budgetTimingStart();
			if (!RegionPlayerRouting.admitPlayerMoveChunkTouch(player, vec.x, vec.y, vec.z)) {
				ci.cancel();
			}
		}
	}

	@Inject(method = "move(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V",
			at = @At("RETURN"))
	private void fabricfolia$timePlayerMove(MoverType type, Vec3 vec, CallbackInfo ci) {
		if (RegionPlayerRouting.moveBudgetArmed()) {
			RegionPlayerRouting.budgetTimingEnd();
		}
	}

	@Inject(method = "isInWall()Z", at = @At("HEAD"), cancellable = true)
	private void fabricfolia$budgetPlayerIsInWall(CallbackInfoReturnable<Boolean> cir) {
		if ((Object) this instanceof ServerPlayer player) {
			RegionPlayerRouting.budgetTimingStart();
			if (!RegionPlayerRouting.admitPlayerMoveChunkTouch(player, 0.0, 0.0, 0.0)) {
				cir.setReturnValue(false);
			}
		}
	}

	@Inject(method = "isInWall()Z", at = @At("RETURN"))
	private void fabricfolia$timePlayerIsInWall(CallbackInfoReturnable<Boolean> cir) {
		if (RegionPlayerRouting.moveBudgetArmed()) {
			RegionPlayerRouting.budgetTimingEnd();
		}
	}
}
