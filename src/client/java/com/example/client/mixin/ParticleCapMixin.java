package com.example.client.mixin;

import com.example.config.ModConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.ParticleRenderType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;

/**
 * Адаптивный кап частиц: если FPS просел ниже particleFpsThreshold (45),
 * лишние частицы удаляются, пока их число не вернётся к particleCap (1500).
 * Проверка раз в кадр, удаление — из самых больших очередей.
 */
@Mixin(ParticleEngine.class)
public class ParticleCapMixin {

	@Shadow
	@Final
	private Map<ParticleRenderType, Queue<Particle>> particles;

	@Inject(method = "tick", at = @At("HEAD"))
	private void mc2$capParticles(CallbackInfo ci) {
		if (!ModConfig.get().vanillaOptimizations) {
			return;
		}
		ModConfig.ClientConfig cfg = ModConfig.get().client;
		if (!cfg.particleCapEnabled) {
			return;
		}
		if (Minecraft.getInstance().getFps() >= cfg.particleFpsThreshold) {
			return;
		}

		int total = 0;
		for (Queue<Particle> queue : particles.values()) {
			total += queue.size();
		}
		int excess = total - cfg.particleCap;
		if (excess <= 0) {
			return;
		}

		List<Queue<Particle>> queues = new ArrayList<>(particles.values());
		queues.sort((a, b) -> b.size() - a.size());
		for (Queue<Particle> queue : queues) {
			while (excess > 0 && !queue.isEmpty()) {
				queue.poll();
				excess--;
			}
			if (excess <= 0) {
				break;
			}
		}
	}
}
