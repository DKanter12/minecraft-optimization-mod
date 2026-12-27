package com.example.mixin;

import com.example.config.ModConfig;
import com.example.pregen.MemoryMonitor;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Троттлинг AI мобов: чем дальше моб от ближайшего игрока, тем реже тикают
 * goal selector / navigation / sensing (serverAiStep). Это главный источник
 * лагов сервера от "мобьей логики".
 *
 * Гарантии адекватности:
 *  - рядом (<= nearDistance, по умолчанию 32 блока) — AI тикает КАЖДЫЙ тик;
 *  - моб с активной целью (бой), на поводке или недавно получивший урон — не троттлится;
 *  - моб с пассажирами / без AI — не троттлится;
 *  - при дефиците RAM интервалы удваиваются;
 *  - счётчики сдвинуты на getId(), чтобы мобы не тикали синхронно "пачкой".
 *
 * Приоритет 1100 — инжектимся ПОСLE дефолтных mixin'ов (Lithium/C2ME).
 */
@Mixin(value = Mob.class, priority = 1100)
public abstract class MobAiThrottleMixin {

	@Inject(method = "serverAiStep", at = @At("HEAD"), cancellable = true)
	private void mc2$throttleAi(CallbackInfo ci) {
		if (!ModConfig.get().vanillaOptimizations) {
			return;
		}
		ModConfig.AiConfig cfg = ModConfig.get().ai;
		if (!cfg.throttleEnabled) {
			return;
		}
		Mob self = (Mob) (Object) this;
		if (self.isNoAi() || self.getTarget() != null || !self.getPassengers().isEmpty()) {
			return;
		}
		if (self.hurtTime > 0 || self.isLeashed()) {
			return; // бой / поводок — полный AI
		}
		if (self.level().isClientSide) {
			return;
		}

		Player nearest = self.level().getNearestPlayer(self, cfg.farDistance);
		int interval;
		if (nearest == null) {
			interval = cfg.farInterval;
		} else if (nearest.distanceToSqr(self) <= cfg.nearDistance * cfg.nearDistance) {
			return; // близко к игроку — полный AI
		} else {
			interval = cfg.midInterval;
		}

		if (MemoryMonitor.get().pressure() == MemoryMonitor.Pressure.PAUSED) {
			interval *= 2;
		}
		if (interval <= 1) {
			return;
		}
		if ((self.tickCount + self.getId()) % interval != 0) {
			ci.cancel();
		}
	}
}
