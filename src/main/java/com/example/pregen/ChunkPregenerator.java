package com.example.pregen;

import com.example.MC2Optimizer;
import com.example.config.ModConfig;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Система прегенерации чанков.
 *
 * Фаза 1 (старт мира): мир грузится чуть дольше — вокруг спавна генерируется квадрат
 * ~96x96 чанков (радиус настраивается). Порядок — спираль от центра наружу.
 *
 * Фаза 2 (фронт): пока игрок идёт по уже прогруженной территории, на каждый 1 пройденный
 * им чанк генерируется 1 чанк на границе (спираль продолжается наружу). То есть
 * "1 чанк в прогруженной зоне = 1 чанк в непрогруженной".
 *
 * Память: если оперативка заканчивается (SLOW) — генерим в 4 раза медленнее;
 * если на исходе (PAUSED) — новые чанки не генерируются вообще.
 * Ванильная ПРОГРУЗка уже сгенерированных чанков при этом не трогается.
 *
 * Многопоточность: сама генерация выполняется пулом потоков чанковой системы ваниллы
 * (мы лишь выдаём асинхронные запросы getChunkFuture и держим region-тикеты),
 * семплирование памяти — отдельный фоновый поток {@link MemoryMonitor},
 * прогресс сохраняется в файл мира и продолжается после рестарта.
 */
public final class ChunkPregenerator {
	private static final ChunkPregenerator INSTANCE = new ChunkPregenerator();
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/** Собственный тип тикета с таймаутом 600 тиков — защита от утечки тикетов. */
	private static final TicketType<ChunkPos> TICKET =
			TicketType.create("mc2optimizer", Comparator.comparingLong(ChunkPos::toLong), 600);

	public static ChunkPregenerator get() {
		return INSTANCE;
	}

	private MinecraftServer server;
	private ServerLevel level;
	private ChunkPos center = new ChunkPos(0, 0);

	// Состояние спирали (сохраняется между рестартами)
	private int ring = 0;
	private int ringStep = 0;
	private boolean bootstrapDone = false;
	private long pendingFrontier = 0;

	private final Map<UUID, ChunkPos> lastChunks = new HashMap<>();
	private final AtomicInteger inFlight = new AtomicInteger();
	private final AtomicLong generated = new AtomicLong();
	private final AtomicLong skippedExisting = new AtomicLong();
	private int tick = 0;
	private boolean active = false;

	public synchronized void start(MinecraftServer server) {
		ModConfig cfg = ModConfig.get();
		this.server = server;
		if (!cfg.pregen.enabled) {
			MC2Optimizer.LOGGER.info("[MC2] Прегенерация отключена в конфиге");
			return;
		}
		this.level = server.overworld();
		this.center = new ChunkPos(level.getSharedSpawnPos());
		loadProgress();
		this.active = true;

		int r = cfg.pregen.initialSquareRadius;
		long total = (long) (2 * r + 1) * (2 * r + 1);
		if (bootstrapDone) {
			MC2Optimizer.LOGGER.info("[MC2] Квадрат {}x{} уже сгенерирован ранее — режим фронта включён (1 пройденный чанк = 1 новый)",
					2 * r + 1, 2 * r + 1);
		} else {
			MC2Optimizer.LOGGER.info("[MC2] Начинаю прегенерацию: квадрат {}x{} ({} чанков) вокруг спавна {}, кольцо {}/{}",
					2 * r + 1, 2 * r + 1, total, center, ring, r);
		}
	}

	public synchronized void stop() {
		if (active) {
			saveProgress();
		}
		active = false;
		level = null;
		server = null;
		lastChunks.clear();
	}

	public void onServerTick(MinecraftServer server) {
		if (!active || level == null) {
			return;
		}
		tick++;
		collectPlayerTriggers();
		drain();
		if (tick % 1200 == 0) { // каждые 60 секунд
			saveProgress();
		}
	}

	/** Считаем движение игроков: каждый пройденный чанк добавляет 1 чанк на фронт генерации. */
	private void collectPlayerTriggers() {
		ModConfig cfg = ModConfig.get();
		Set<UUID> seen = new HashSet<>();
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (player.level() != level) {
				lastChunks.remove(player.getUUID());
				continue;
			}
			seen.add(player.getUUID());
			ChunkPos now = player.chunkPosition();
			ChunkPos last = lastChunks.put(player.getUUID(), now);
			if (!bootstrapDone || !cfg.pregen.frontierEnabled || last == null) {
				continue;
			}
			int moved = Math.max(Math.abs(now.x - last.x), Math.abs(now.z - last.z));
			if (moved > 0) {
				pendingFrontier += moved;
			}
		}
		lastChunks.keySet().retainAll(seen);
	}

	/** Выдаём асинхронные запросы генерации в пределах текущего бюджета. */
	private void drain() {
		ModConfig cfg = ModConfig.get();
		if (cfg.manuallyPaused) {
			return;
		}
		MemoryMonitor.Pressure pressure = MemoryMonitor.get().pressure();
		if (pressure == MemoryMonitor.Pressure.PAUSED) {
			return; // оперативка на исходе — новые чанки не генерим вообще
		}
		int cap = pressure == MemoryMonitor.Pressure.SLOW
				? Math.max(1, cfg.pregen.maxConcurrentChunks / 4)
				: cfg.pregen.maxConcurrentChunks;

		int guard = 0;
		while (inFlight.get() < cap && guard++ < 512) {
			ChunkPos next = nextChunk(cfg);
			if (next == null) {
				break;
			}
			request(next);
		}
	}

	private ChunkPos nextChunk(ModConfig cfg) {
		if (!bootstrapDone) {
			if (ring > cfg.pregen.initialSquareRadius) {
				bootstrapDone = true;
				saveProgress();
				MC2Optimizer.LOGGER.info("[MC2] Прегенерация квадрата завершена! Сгенерировано: {}, пропущено (уже было): {}. Режим фронта: 1 пройденный чанк = 1 новый.",
						generated.get(), skippedExisting.get());
				return null;
			}
			return spiralNext();
		}
		if (cfg.pregen.frontierEnabled && pendingFrontier > 0) {
			pendingFrontier--;
			return spiralNext();
		}
		return null;
	}

	// --- Спираль по квадратам (кольцам Чебышёва) вокруг центра ---

	private ChunkPos spiralNext() {
		ChunkPos pos = spiralPos(ring, ringStep);
		ringStep++;
		if (ring == 0) {
			ring = 1;
			ringStep = 0;
		} else if (ringStep >= 8 * ring) {
			ring++;
			ringStep = 0;
		}
		return pos;
	}

	private ChunkPos spiralPos(int r, int i) {
		if (r == 0) {
			return center;
		}
		int side = 2 * r;
		int seg = i / side;
		int off = i % side;
		return switch (seg) {
			case 0 -> new ChunkPos(center.x + r, center.z - r + off);
			case 1 -> new ChunkPos(center.x + r - off, center.z + r);
			case 2 -> new ChunkPos(center.x - r, center.z + r - off);
			default -> new ChunkPos(center.x - r + off, center.z - r);
		};
	}

	// --- Асинхронная генерация одного чанка ---

	private void request(ChunkPos pos) {
		LevelChunk loaded = level.getChunkSource().getChunkNow(pos.x, pos.z);
		if (loaded != null) {
			skippedExisting.incrementAndGet();
			// чанк уже сгенерирован и загружен — берём следующую позицию
			return;
		}
		inFlight.incrementAndGet();
		try {
			level.getChunkSource().addRegionTicket(TICKET, pos, 0, pos);
			var future = level.getChunkSource().getChunkFuture(pos.x, pos.z, ChunkStatus.FULL, true);
			// Страховка от ванильной гонки ChunkHolder (future может не завершиться никогда -> утечка):
			future.completeOnTimeout(null, 30L, TimeUnit.SECONDS)
					.whenComplete((either, error) -> server.execute(() -> {
						try {
							level.getChunkSource().removeRegionTicket(TICKET, pos, 0, pos);
						} catch (Throwable t) {
							MC2Optimizer.LOGGER.warn("[MC2] Не удалось снять тикет для {}", pos, t);
						}
						inFlight.decrementAndGet();
						if (error != null) {
							MC2Optimizer.LOGGER.warn("[MC2] Ошибка генерации чанка {}", pos, error);
						} else if (either != null && either.left().isPresent()) {
							generated.incrementAndGet();
						} else if (either == null) {
							MC2Optimizer.LOGGER.debug("[MC2] Таймаут ожидания чанка {} — тикет снят, повторим позже", pos);
						}
					}));
		} catch (Throwable t) {
			inFlight.decrementAndGet();
			MC2Optimizer.LOGGER.warn("[MC2] Не удалось запросить генерацию чанка {}", pos, t);
		}
	}

	// --- Сохранение прогресса ---

	private static final class Progress {
		int ring;
		int ringStep;
		int centerX;
		int centerZ;
		boolean bootstrapDone;
		long pendingFrontier;
		long generated;
	}

	private Path progressFile() {
		try {
			return server.getWorldPath(LevelResource.ROOT).resolve("mc2optimizer_pregen.json");
		} catch (Throwable t) {
			return Path.of("mc2optimizer_pregen.json");
		}
	}

	private void loadProgress() {
		try {
			Path file = progressFile();
			if (!Files.exists(file)) {
				return;
			}
			Progress p = GSON.fromJson(Files.readString(file), Progress.class);
			if (p == null) {
				return;
			}
			if (p.centerX == center.x && p.centerZ == center.z) {
				ring = p.ring;
				ringStep = p.ringStep;
				bootstrapDone = p.bootstrapDone;
				pendingFrontier = p.pendingFrontier;
				generated.set(p.generated);
				MC2Optimizer.LOGGER.info("[MC2] Прогресс прегенерации восстановлен: кольцо {}, шаг {}, bootstrapDone={}",
						ring, ringStep, bootstrapDone);
			} else {
				MC2Optimizer.LOGGER.info("[MC2] Спавн изменился ({} -> {}) — прогресс прегенерации начат заново",
						new ChunkPos(p.centerX, p.centerZ), center);
			}
		} catch (Exception e) {
			MC2Optimizer.LOGGER.warn("[MC2] Не удалось прочитать прогресс прегенерации", e);
		}
	}

	private synchronized void saveProgress() {
		if (server == null) {
			return;
		}
		try {
			Progress p = new Progress();
			p.ring = ring;
			p.ringStep = ringStep;
			p.centerX = center.x;
			p.centerZ = center.z;
			p.bootstrapDone = bootstrapDone;
			p.pendingFrontier = pendingFrontier;
			p.generated = generated.get();
			Files.writeString(progressFile(), GSON.toJson(p));
		} catch (Exception e) {
			MC2Optimizer.LOGGER.warn("[MC2] Не удалось сохранить прогресс прегенерации", e);
		}
	}

	// --- Статистика для /mc2 status ---

	public boolean isActive() {
		return active;
	}

	public boolean isBootstrapDone() {
		return bootstrapDone;
	}

	public int getRing() {
		return ring;
	}

	public ChunkPos getCenter() {
		return center;
	}

	public long getPendingFrontier() {
		return pendingFrontier;
	}

	public int getInFlight() {
		return inFlight.get();
	}

	public long getGenerated() {
		return generated.get();
	}

	public long getSkippedExisting() {
		return skippedExisting.get();
	}
}
