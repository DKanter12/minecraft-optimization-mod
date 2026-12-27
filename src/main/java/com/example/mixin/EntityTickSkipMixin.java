package com.example.mixin;

import com.example.config.ModConfig;
import com.example.pregen.MemoryMonitor;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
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
 *
 * Whitelist (никакого троттлинга — иначе ломается ванильное поведение):
 * игроки, TNT, падающие блоки, боссы (дракон/визер), летящие снаряды,
 * сущности с пассажирами, недавно получившие урон, мобы на поводке.
 *
 * Приоритет 1100 — инжектимся ПОСLE дефолтных mixin'ов (Lithium/C2ME),
 * чтобы не конфликтовать с их оптимизациями.
 */
@Mixin(value = ServerLevel.class, priority = 1100)
public abstract class EntityTickSkipMixin {

	@Inject(method = "tickNonPassenger", at = @At("HEAD"), cancellable = true)
	private void mc2$skipDistantTicks(Entity entity, CallbackInfo ci) {
		if (!ModConfig.get().vanillaOptimizations) {
			return;
		}
		ModConfig.EntityConfig cfg = ModConfig.get().entities;
		if (!cfg.tickSkipEnabled || entity instanceof Player) {
			return;
		}
		// критичные сущности тикают всегда
		if (entity instanceof PrimedTnt || entity instanceof FallingBlockEntity
				|| entity instanceof EnderDragon || entity instanceof WitherBoss) {
			return;
		}
		if (!entity.getPassengers().isEmpty()) {
			return; // транспорт с седоками
		}
		if (entity instanceof Projectile && entity.getDeltaMovement().lengthSqr() > 1.0E-7) {
			return; // летящий снаряд — фитиль/траектория не должны замерзать
		}
		if (entity instanceof LivingEntity living) {
			if (living.hurtTime > 0) {
				return; // только что получил урон
			}
			if (living instanceof Mob mob && mob.isLeashed()) {
				return; // на поводке
			}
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
