package com.example.client.mixin;

import com.example.config.ModConfig;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Отсечение рендера далёких сущностей — прямой FPS-буст:
 * дальше entityCullDistance (по умолчанию 96 блоков) сущность не рисуется вообще.
 * Мелкие сущности (дроп, мелкие мобы) отсекаются ещё раньше — их всё равно не видно.
 *
 * Никогда не отсекаются: игроки (если cullPlayers=false), Эндер-дракон, молнии,
 * светящиеся сущности (glowing effect) и сущности с огромным хитбоксом (боссы, транспорт).
 */
@Mixin(value = EntityRenderDispatcher.class, priority = 1100)
public class EntityCullingMixin {

	@Inject(method = "shouldRender", at = @At("HEAD"), cancellable = true)
	private void mc2$cullDistant(Entity entity, Frustum frustum, double camX, double camY, double camZ,
			CallbackInfoReturnable<Boolean> cir) {
		if (!ModConfig.get().vanillaOptimizations) {
			return;
		}
		ModConfig.ClientConfig cfg = ModConfig.get().client;
		if (!cfg.entityCullingEnabled) {
			return;
		}
		if (entity instanceof Player && !cfg.cullPlayers) {
			return;
		}
		if (entity instanceof EnderDragon || entity instanceof LightningBolt || entity.isCurrentlyGlowing()) {
			return;
		}

		double maxDistance = cfg.entityCullDistance;
		double size = (double) entity.getBbWidth() * entity.getBbHeight();
		if (size > 16.0) {
			return; // огромные сущности (боссы и т.п.) видны издалека — не куллим
		}
		if (size < 0.6) {
			maxDistance *= 0.55; // дроп, снежки, мелкие мобы
		} else if (size < 2.0) {
			maxDistance *= 0.8;
		}

		if (entity.distanceToSqr(camX, camY, camZ) > maxDistance * maxDistance) {
			cir.setReturnValue(false);
		}
	}
}
