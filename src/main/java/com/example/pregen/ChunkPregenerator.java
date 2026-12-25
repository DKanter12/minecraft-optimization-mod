package com.example.pregen;

import com.example.MC2Optimizer;
import com.example.config.ModConfig;
import com.example.mixin.ServerChunkCacheAccessor;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkStatus;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Система прегенерации чанков MC2 Optimizer — «КРАСНАЯ ЗОНА» схемы прогрузки.
 *
 * СХЕМА ТРЁХ ЗОН (концентрические квадраты вокруг игрока):
 *  - ЗЕЛЁНАЯ (центр): симуляция + прорисовка. Полностью живая зона — её даёт ВАНИЛА
 *    (simulation distance + view distance). Мы не вмешиваемся.
 *  - ЖЁЛТАЯ (среднее кольцо): как ванильная прорисовка — чанки загружены и видны,
 *    но без симуляции. Это тоже ВАНИЛА (view distance). Мы не вмешиваемся.
 *  - КРАСНАЯ (внешнее): ТОЛЬКО прогруженная на диск территория. Террейн сгенерирован и
 *    лежит на диске, БЕЗ симуляции и БЕЗ удержания в памяти (не загружен в RAM).
 *    Это зона НАШЕГО мода. Как только игрок подходит, ванила сама поднимает красный
 *    чанк с диска до жёлтого/зелёного — быстро, без регенерации.
 *
 * Фаза 1 (старт мира): вокруг спавна генерируется квадрат ~96x96 чанков
 * (спираль от центра наружу) — это стартовая красная зона. Мир грузится чуть дольше,
 * зато игрок сразу ходит по готовой (на диске) территории.
 *
 * Фаза 2 (фронт 1:1): пока игрок идёт, за каждый 1 пройденный чанк генерируется
 * 1 чанк НАПЕРЕДИ (коридор в направлении движения) — красная зона расширяется,
 * игрок всегда остаётся внутри готовой на диске территории.
 *
 * Ключевое для красной зоны: после генерации тикет снимается и чанк ВЫГРУЖАЕТСЯ
 * из памяти, оставаясь на диске (статус features). Мы НЕ держим красную зону в RAM —
 * «без симуляции и даже без прогруженности какой-либо».
 *
 * Память: heap >= memorySlowThreshold — генерация в 4 раза медленнее;
 * >= memoryPauseThreshold — новые чанки не генерируются вообще.
 *
 * Важные инженерные решения (по итогам Chunky/C2ME-ресёрча и плейтестов):
 *  - целевой статус FEATURES и уровень тикета 34: нет света/спавна/FULL-конверсии/тиков;
 *  - неблокирующий getChunkFutureMainThread (генерация на worker-потоках, тик не стопорится);
 *  - rate limiter (чанков/сек) + лимит одновременных запросов + TPS-guard;
 *  - очередь ретраев: упавший/таймаутнутый чанк повторяется до 3 раз — без дыр;
 *  - тикет снимается всегда в whenComplete; join()/get() с серверного потока не вызываются.
 */
public final class ChunkPregenerator {
	private static final ChunkPregenerator INSTANCE = new ChunkPregenerator();
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	/** Тикет с таймаутом 900 тиков (45с) — больше future-таймаута, защита от утечки. */
	private static final TicketType<ChunkPos> TICKET =
			TicketType.create("mc2optimizer", Comparator.comparingLong(ChunkPos::toLong), 900);

	/**
	 * Целевой статус прегенерации. FEATURES = террейн + структуры + декорации.
	 * Свет и FULL-конверсия быстро доделаются при обычной загрузке, когда игрок придёт.
	 */
	private static final ChunkStatus TARGET_STATUS = ChunkStatus.FEATURES;

	/**
	 * Дистанция тикета, дающая уровень FEATURES.
	 * {@code addRegionTicket} считает ticketLevel = byStatus(FULL) - distance = 33 - distance.
	 * Нам нужен ticketLevel = byStatus(FEATURES) = 34: чанк генерится "вхолодную" до FEATURES/
	 * INITIALIZE_LIGHT, БЕЗ расчёта света, спавна, конверсии в LevelChunk и без симуляции
	 * (isEntityTicking(34) = isBlockTicking(34) = false). Отсюда distance = 33 - 34 = -1.
	 * Именно так прегенерация остаётся "просто генерацией", а не живой прогрузкой.
	 */
	private static final int PREGEN_TICKET_DISTANCE =
			ChunkLevel.byStatus(FullChunkStatus.FULL) - ChunkLevel.byStatus(TARGET_STATUS);

	private static final int MAX_RETRIES = 3;
	private static final int MAX_FRONTIER_QUEUE = 32768;
	private static final int MAX_STEPS_PER_TICK = 64; // защита от телепортов на 1000 чанков
	private static final long FUTURE_TIMEOUT_SECONDS = 40L;

	public static ChunkPregenerator get() {
		return INSTANCE;
	}

	/** Задача генерации: позиция + номер попытки (для ретраев). */
	private record Task(ChunkPos pos, int attempts) {
	}

	private MinecraftServer server;
	private ServerLevel level;
	private ChunkPos center = new ChunkPos(0, 0);

	/** Радиус прорисовки (чанков view-distance) и радиус красной зоны = view + 1 + leadChunks. */
	private int viewDistance = 12;
	private int redRadius = 21;

	// --- Фаза 1: спираль начального квадрата ---
	private int ring = 0;
	private int ringStep = 0;
	private boolean bootstrapDone = false;

	// --- Фаза 2: направленный фронт ("коридор" впереди игрока) ---
	// Карты границ: координата вдоль границы -> крайний сгенерированный чанк в этом направлении.
	private final Map<Integer, Integer> northEdge = new HashMap<>(); // x -> минимальный z
	private final Map<Integer, Integer> southEdge = new HashMap<>(); // x -> максимальный z
	private final Map<Integer, Integer> westEdge = new HashMap<>();  // z -> минимальный x
	private final Map<Integer, Integer> eastEdge = new HashMap<>();  // z -> максимальный x
	private final ArrayDeque<Long> frontierQueue = new ArrayDeque<>();

	// --- Ретраи, счётчики, rate limit ---
	private final ArrayDeque<Task> retryQueue = new ArrayDeque<>();
	private final Map<UUID, ChunkPos> lastChunks = new HashMap<>();
	private final AtomicInteger inFlight = new AtomicInteger();
	private final AtomicLong generated = new AtomicLong();
	private final AtomicLong skippedExisting = new AtomicLong();
	private final AtomicLong failed = new AtomicLong();
	private final ArrayDeque<Long> rateWindow = new ArrayDeque<>();

	// --- TPS-guard ---
	private long lastTickNanos = System.nanoTime();
	private double tickTimeEmaMs = 20.0;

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
		refreshRadii();
		loadProgress();
		if (bootstrapDone) {
			initEdgesIfEmpty();
		}
		this.active = true;
		this.lastTickNanos = System.nanoTime();
		this.tickTimeEmaMs = 20.0;

		int r = cfg.pregen.initialSquareRadius;
		long total = (long) (2 * r + 1) * (2 * r + 1);
		if (bootstrapDone) {
			MC2Optimizer.LOGGER.info("[MC2] Квадрат {}x{} уже готов — фронт: сдвиг прорисовки на 1 чанк = новая полоса красной зоны (ширина {})",
					2 * r + 1, 2 * r + 1, 2 * redRadius + 1);
		} else {
			MC2Optimizer.LOGGER.info("[MC2] Прегенерация: квадрат {}x{} ({} чанков, статус {}) вокруг спавна {}, кольцо {}/{}; прорисовка {} +1 + опережение {} = красная ширина {}; лимит {} чанков/сек",
					2 * r + 1, 2 * r + 1, total, TARGET_STATUS, center, ring, r,
					viewDistance, cfg.pregen.leadChunks, 2 * redRadius + 1, cfg.pregen.maxChunksPerSecond);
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
		rateWindow.clear();
	}

	/**
	 * Радиус красной зоны. База — серверный view-distance (в ванилле 1.20.1 он один на всех,
	 * per-player нет; в singleplayer = render distance). +1 покрывает осевое протяжение
	 * «скруглённого квадрата» прорисовки (vanilla isChunkInRange тянется до vd+1 по осям).
	 * leadChunks — опережение на время генерации/скорость игрока. Пересчитываем каждый тик,
	 * чтобы красная росла при увеличении прорисовки в рантайме.
	 */
	private void refreshRadii() {
		ModConfig.PregenConfig cfg = ModConfig.get().pregen;
		this.viewDistance = cfg.viewDistanceOverride > 0
				? cfg.viewDistanceOverride
				: Math.max(2, server.getPlayerList().getViewDistance());
		this.redRadius = this.viewDistance + 1 + Math.max(0, cfg.leadChunks);
	}

	public void onServerTick(MinecraftServer server) {
		if (!active || level == null) {
			return;
		}
		tick++;
		refreshRadii(); // реагируем на смену view-distance в рантайме

		// TPS-guard: EMA времени тика
		long nowNanos = System.nanoTime();
		double dtMs = (nowNanos - lastTickNanos) / 1.0e6;
		lastTickNanos = nowNanos;
		tickTimeEmaMs = tickTimeEmaMs * 0.95 + Math.min(dtMs, 1000.0) * 0.05;

		collectPlayerTriggers();
		drain();
		if (tick % 1200 == 0) { // каждые 60 секунд
			saveProgress();
		}
	}

	// ================= Фаза 2: триггеры движения =================

	/** Каждый шаг квадрата прорисовки на 1 чанк по оси => новая полоса красной зоны впереди (см. enqueueFrontier). */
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
			if (!cfg.pregen.frontierEnabled || last == null) {
				continue;
			}
			int dx = now.x - last.x;
			int dz = now.z - last.z;
			int stepsX = Math.min(Math.abs(dx), MAX_STEPS_PER_TICK);
			int stepsZ = Math.min(Math.abs(dz), MAX_STEPS_PER_TICK);
			for (int i = 0; i < stepsX; i++) {
				enqueueFrontier(dx > 0 ? 1 : -1, 0, now);
			}
			for (int i = 0; i < stepsZ; i++) {
				enqueueFrontier(0, dz > 0 ? 1 : -1, now);
			}
		}
		lastChunks.keySet().retainAll(seen);
	}

	/**
	 * Сдвиг квадрата прорисовки на 1 чанк в направлении (dirX,dirZ) => генерируем СООТВЕТСТВУЮЩУЮ
	 * новую часть красной зоны: полосу шириной (2*redRadius+1) поперёк движения на том краю,
	 * куда сдвинулась прорисовка. Красная всегда опережает жёлтую на leadChunks, подстилая диск.
	 */
	private void enqueueFrontier(int dirX, int dirZ, ChunkPos playerPos) {
		int r = ModConfig.get().pregen.initialSquareRadius;
		int R = redRadius;
		if (dirZ < 0) { // север: новая строка по x в [player.x-R, player.x+R]
			for (int x = playerPos.x - R; x <= playerPos.x + R; x++) {
				int edge = northEdge.getOrDefault(x, Math.min(center.z - r, playerPos.z));
				northEdge.put(x, edge - 1);
				enqueue(new ChunkPos(x, edge - 1));
			}
		} else if (dirZ > 0) { // юг
			for (int x = playerPos.x - R; x <= playerPos.x + R; x++) {
				int edge = southEdge.getOrDefault(x, Math.max(center.z + r, playerPos.z));
				southEdge.put(x, edge + 1);
				enqueue(new ChunkPos(x, edge + 1));
			}
		} else if (dirX < 0) { // запад: новая колонка по z в [player.z-R, player.z+R]
			for (int z = playerPos.z - R; z <= playerPos.z + R; z++) {
				int edge = westEdge.getOrDefault(z, Math.min(center.x - r, playerPos.x));
				westEdge.put(z, edge - 1);
				enqueue(new ChunkPos(edge - 1, z));
			}
		} else { // восток
			for (int z = playerPos.z - R; z <= playerPos.z + R; z++) {
				int edge = eastEdge.getOrDefault(z, Math.max(center.x + r, playerPos.x));
				eastEdge.put(z, edge + 1);
				enqueue(new ChunkPos(edge + 1, z));
			}
		}
	}

	private void enqueue(ChunkPos pos) {
		if (frontierQueue.size() >= MAX_FRONTIER_QUEUE) {
			frontierQueue.pollFirst();
		}
		frontierQueue.addLast(pos.toLong());
	}

	private void initEdgesIfEmpty() {
		if (!northEdge.isEmpty()) {
			return;
		}
		int r = ModConfig.get().pregen.initialSquareRadius;
		for (int i = -r; i <= r; i++) {
			northEdge.put(center.x + i, center.z - r);
			southEdge.put(center.x + i, center.z + r);
			westEdge.put(center.z + i, center.x - r);
			eastEdge.put(center.z + i, center.x + r);
		}
	}

	// ================= Диспетчер запросов =================

	private void drain() {
		ModConfig cfg = ModConfig.get();
		if (cfg.manuallyPaused) {
			return;
		}
		MemoryMonitor.Pressure pressure = MemoryMonitor.get().pressure();
		if (pressure == MemoryMonitor.Pressure.PAUSED) {
			return; // heap на исходе — новые чанки не генерим вообще
		}

		int cap = pressure == MemoryMonitor.Pressure.SLOW
				? Math.max(1, cfg.pregen.maxConcurrentChunks / 2)
				: cfg.pregen.maxConcurrentChunks;
		// TPS-guard: сервер задыхается — оставляем минимум, игра важнее прегена
		if (cfg.pregen.yieldOnLowTps && tickTimeEmaMs > 45.0) {
			cap = Math.min(cap, 1);
		}

		// rate limiter: скользящее окно 1 секунда
		long nowMs = System.currentTimeMillis();
		while (!rateWindow.isEmpty() && rateWindow.peekFirst() < nowMs - 1000L) {
			rateWindow.pollFirst();
		}
		int rateCap = pressure == MemoryMonitor.Pressure.SLOW
				? Math.max(1, cfg.pregen.maxChunksPerSecond / 4)
				: cfg.pregen.maxChunksPerSecond;

		int guard = 0;
		while (inFlight.get() < cap && rateWindow.size() < rateCap && guard++ < 512) {
			Task task = nextTask(cfg);
			if (task == null) {
				break;
			}
			rateWindow.addLast(nowMs);
			request(task);
		}
	}

	private Task nextTask(ModConfig cfg) {
		// 1) ретраи — всегда в приоритете (чтобы не оставалось дыр)
		Task retry = retryQueue.pollFirst();
		if (retry != null) {
			return retry;
		}
		// 2) фаза 1: спираль начального квадрата
		if (!bootstrapDone) {
			if (ring > cfg.pregen.initialSquareRadius) {
				bootstrapDone = true;
				initEdgesIfEmpty();
				saveProgress();
				MC2Optimizer.LOGGER.info("[MC2] Начальный квадрат готов! Сгенерировано: {}, пропущено (уже было): {}. Режим фронта: 1 пройденный чанк = 1 чанк впереди игрока.",
						generated.get(), skippedExisting.get());
				return null;
			}
			return new Task(spiralNext(), 0);
		}
		// 3) фаза 2: фронт в направлении движения игроков
		Long packed = frontierQueue.pollFirst();
		if (packed != null) {
			return new Task(new ChunkPos(packed), 0);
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

	private void request(Task task) {
		ChunkPos pos = task.pos();
		ServerChunkCache source = level.getChunkSource();
		LevelChunk loaded = source.getChunkNow(pos.x, pos.z);
		if (loaded != null) {
			skippedExisting.incrementAndGet();
			return;
		}
		inFlight.incrementAndGet();
		// duck-typing: ServerChunkCache реализует accessor через mixin
		ServerChunkCacheAccessor accessor = (ServerChunkCacheAccessor) source;
		try {
			// Тикет уровня FEATURES (34) держит чанк "вхолодную": террейн+декор, без света/спавна/
			// FULL-конверсии и без симуляции. Снимем его, как только генерация завершится.
			source.addRegionTicket(TICKET, pos, PREGEN_TICKET_DISTANCE, pos);
			// getChunkFutureMainThread — БЕЗ managedBlock: generation реально асинхронна на worker-потоках
			// (публичный getChunkFuture блокировал бы серверный тик до конца генерации — отсюда и были лаги).
			accessor.mc2$getChunkFutureMainThread(pos.x, pos.z, TARGET_STATUS, true)
					// страховка от ванильной гонки ChunkHolder (future может не завершиться -> утечка)
					.completeOnTimeout(null, FUTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
					.whenComplete((either, error) -> server.execute(() -> {
						try {
							source.removeRegionTicket(TICKET, pos, PREGEN_TICKET_DISTANCE, pos);
						} catch (Throwable t) {
							MC2Optimizer.LOGGER.warn("[MC2] Не удалось снять тикет для {}", pos, t);
						}
						inFlight.decrementAndGet();
						boolean ok = error == null && either != null && either.left().isPresent();
						if (ok) {
							generated.incrementAndGet();
						} else {
							failed.incrementAndGet();
							if (task.attempts() < MAX_RETRIES) {
								retryQueue.addLast(new Task(pos, task.attempts() + 1));
							} else {
								MC2Optimizer.LOGGER.warn("[MC2] Чанк {} не сгенерирован после {} попыток — пропуск",
										pos, MAX_RETRIES + 1, error);
							}
						}
					}));
		} catch (Throwable t) {
			inFlight.decrementAndGet();
			failed.incrementAndGet();
			if (task.attempts() < MAX_RETRIES) {
				retryQueue.addLast(new Task(pos, task.attempts() + 1));
			}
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
		long generated;
		Map<Integer, Integer> north;
		Map<Integer, Integer> south;
		Map<Integer, Integer> west;
		Map<Integer, Integer> east;
		List<Long> frontier;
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
				generated.set(p.generated);
				if (p.north != null) northEdge.putAll(p.north);
				if (p.south != null) southEdge.putAll(p.south);
				if (p.west != null) westEdge.putAll(p.west);
				if (p.east != null) eastEdge.putAll(p.east);
				if (p.frontier != null) frontierQueue.addAll(p.frontier);
				MC2Optimizer.LOGGER.info("[MC2] Прогресс восстановлен: кольцо {}, bootstrapDone={}, очередь фронта {}",
						ring, bootstrapDone, frontierQueue.size());
			} else {
				MC2Optimizer.LOGGER.info("[MC2] Спавн изменился ({} -> {}) — прогресс начат заново",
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
			p.generated = generated.get();
			p.north = new HashMap<>(northEdge);
			p.south = new HashMap<>(southEdge);
			p.west = new HashMap<>(westEdge);
			p.east = new HashMap<>(eastEdge);
			p.frontier = new ArrayList<>(frontierQueue);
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

	public int getFrontierQueueSize() {
		return frontierQueue.size();
	}

	public int getRetryQueueSize() {
		return retryQueue.size();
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

	public long getFailed() {
		return failed.get();
	}

	public double getTickTimeEmaMs() {
		return tickTimeEmaMs;
	}
}
