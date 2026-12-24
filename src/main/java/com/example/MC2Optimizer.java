package com.example;

import com.example.config.ModConfig;
import com.example.pregen.ChunkPregenerator;
import com.example.pregen.MC2Commands;
import com.example.pregen.MemoryMonitor;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MC2 Optimizer — мод на "лютую" оптимизацию, основа модпака Minecraft 2.0.
 *
 * Серверная часть:
 *  - прегенерация чанков (квадрат ~96x96 на старте + фронт "1 пройденный чанк = 1 сгенерированный");
 *  - контроль давления на RAM (фоновый поток): замедление/остановка генерации и более редкие тики сущностей;
 *  - троттлинг AI мобов по дистанции до игрока;
 *  - пропуск тиков далёких сущностей.
 * Клиентская часть (см. src/client):
 *  - отсечение рендера далёких сущностей (FPS-буст);
 *  - кап частиц при низком FPS.
 */
public class MC2Optimizer implements ModInitializer {
	public static final String MOD_ID = "mc2optimizer";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	@Override
	public void onInitialize() {
		ModConfig.load();
		MemoryMonitor.get().start();

		ServerLifecycleEvents.SERVER_STARTED.register(server -> ChunkPregenerator.get().start(server));
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> ChunkPregenerator.get().stop());
		ServerTickEvents.END_SERVER_TICK.register(server -> ChunkPregenerator.get().onServerTick(server));
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> MC2Commands.register(dispatcher));

		ModConfig cfg = ModConfig.get();
		LOGGER.info("[MC2 Optimizer] Загружен. Прегенерация: {} (квадрат {}x{} чанков), троттлинг AI: {}, пропуск тиков сущностей: {}",
				cfg.pregen.enabled ? "вкл" : "выкл",
				2 * cfg.pregen.initialSquareRadius + 1, 2 * cfg.pregen.initialSquareRadius + 1,
				cfg.ai.throttleEnabled ? "вкл" : "выкл",
				cfg.entities.tickSkipEnabled ? "вкл" : "выкл");
	}

	public static ResourceLocation id(String path) {
		return new ResourceLocation(MOD_ID, path);
	}
}
