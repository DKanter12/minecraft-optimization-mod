package com.example.mixin;

import com.example.config.ModConfig;
import com.example.pregen.MemoryMonitor;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Пропуск тиков далёких сущностей (TPS-буст): сущности далеко от игроков
 * тикают реже (2x на 64-128 блоках, 4x дальше). Физика/удаление при этом
 * просто "догоняют" при приближении игрока.
 *
 * Игроки не пропускаются никогда. При дефиците RAM интервалы удваиваются.
 * Счётчик сдвинут на getId(), чтобы нагрузка распределялась по тикам равномерно.
 */
@Mixin(ServerLevel.class)
public abstract class EntityTickSkipMixin {

	@Inject(method = "tickNonPassenger", at = @At("HEAD"), cancellable = true)
	private void mc2$skipDistantTicks(Entity entity, CallbackInfo ci) {
		ModConfig.EntityConfig cfg = ModConfig.get().entities;
		if (!cfg.tickSkipEnabled || entity instanceof Player) {
			return;
		}
		ServerLevel self = (ServerLevel) (Object) this;

		Player nearest = self.getNearestPlayer(entity, cfg.midDistance);
		int interval;
		if (nearest == null) {
			interval = cfg.farInterval;
		} else {
			double distance = nearest.distanceTo(entity);
			if (distance <= cfg.nearDistance) {
				return; // рядом с игроком — тикаем каждый тик
			}
			interval = distance <= cfg.midDistance ? cfg.midInterval : cfg.farInterval;
		}

		if (MemoryMonitor.get().pressure() == MemoryMonitor.Pressure.PAUSED) {
			interval *= 2;
		}
		if (interval <= 1) {
			return;
		}
		if ((entity.tickCount + entity.getId()) % interval != 0) {
			ci.cancel();
		}
	}
}
