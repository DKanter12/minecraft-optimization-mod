package com.example.pregen;

import com.example.config.ModConfig;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.ChunkPos;

/**
 * Команды мода:
 *  /mc2 status — состояние прегенерации, памяти и очередей;
 *  /mc2 pause  — вручную приостановить прегенерацию (уровень 2+);
 *  /mc2 resume — продолжить (уровень 2+).
 */
public final class MC2Commands {
	private MC2Commands() {
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("mc2")
				.then(Commands.literal("status").executes(ctx -> {
					ctx.getSource().sendSuccess(() -> Component.literal(statusText()), false);
					return 1;
				}))
				.then(Commands.literal("pause").requires(src -> src.hasPermission(2)).executes(ctx -> {
					ModConfig.get().manuallyPaused = true;
					ctx.getSource().sendSuccess(() -> Component.literal("§e[MC2] Прегенерация приостановлена вручную"), true);
					return 1;
				}))
				.then(Commands.literal("resume").requires(src -> src.hasPermission(2)).executes(ctx -> {
					ModConfig.get().manuallyPaused = false;
					ctx.getSource().sendSuccess(() -> Component.literal("§a[MC2] Прегенерация возобновлена"), true);
					return 1;
				})));
	}

	private static String statusText() {
		ChunkPregenerator p = ChunkPregenerator.get();
		MemoryMonitor m = MemoryMonitor.get();
		ModConfig cfg = ModConfig.get();
		int radius = cfg.pregen.initialSquareRadius;

		StringBuilder sb = new StringBuilder();
		sb.append("§b=== MC2 Optimizer ===§r\n");
		if (!p.isActive()) {
			sb.append("§7Прегенерация не активна (выключена в конфиге или мир не запущен)§r");
			return sb.toString();
		}
		double squareTotal = (double) (2 * radius + 1) * (2 * radius + 1);
		sb.append(String.format(" Центр: %s | статус генерации: FEATURES%n", p.getCenter()));
		if (p.isBootstrapDone()) {
			sb.append("§a Фаза: ФРОНТ§r — 1 пройденный чанк = 1 чанк впереди игрока\n");
		} else {
			long ringsDone = 1;
			for (int r = 1; r < p.getRing(); r++) {
				ringsDone += 8L * r;
			}
			sb.append(String.format("§e Фаза: НАЧАЛЬНЫЙ КВАДРАТ§r — кольцо %d/%d (~%.1f%%)%n",
					p.getRing(), radius, 100.0 * Math.min(1.0, ringsDone / squareTotal)));
		}
		sb.append(String.format(" Очередь фронта: %d | ретраи: %d | в работе: %d%n",
				p.getFrontierQueueSize(), p.getRetryQueueSize(), p.getInFlight()));
		sb.append(String.format(" Сгенерировано: %d | пропущено: %d | отказов: %d%n",
				p.getGenerated(), p.getSkippedExisting(), p.getFailed()));
		sb.append(String.format(" Память(heap): %.1f%% -> %s%s%n",
				m.usage() * 100, m.pressure(),
				cfg.manuallyPaused ? " §e(пауза вручную)§r" : ""));
		sb.append(String.format(" Тик сервера: %.1fмс (EMA)%s%n",
				p.getTickTimeEmaMs(),
				cfg.pregen.yieldOnLowTps && p.getTickTimeEmaMs() > 45.0 ? " §e— преген урезан§r" : ""));
		sb.append(String.format(" AI-троттлинг: %s | пропуск тиков сущностей: %s",
				cfg.ai.throttleEnabled ? "§aвкл§r" : "§cвыкл§r",
				cfg.entities.tickSkipEnabled ? "§aвкл§r" : "§cвыкл§r"));
		return sb.toString();
	}
}
