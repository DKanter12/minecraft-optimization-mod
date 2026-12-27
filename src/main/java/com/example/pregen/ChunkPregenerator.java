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
 * Фаза 1 (создание мира): вокруг спавна генерируется квадрат ~64x64 чанков
 * (спираль от центра наружу) — стартовая красная зона (создано на диске, не в RAM).
 *
 * Фаза 2 (поддержание запаса): с момента спавна, для каждого чанка прорисовки проверяем
 * по 4 направлениям: есть ли уже созданный красный чанк на leadChunks (дефолт 64) впереди?
 * Если край уже дальше — НИЧЕГО не делаем; если не хватает — догенерируем только недостающую
 * полосу (полуширина = прорисовка+1) на том краю. Красная всегда опережает жёлтую на 64,
 * игрок всегда внутри готовой на диске территории. Без имитации «как игрок грузит чанк».
 *
 * Телепорт в неизведанное: сначала ВАНИЛА догружает ближайшие чанки вокруг новой точки
 * (pregen на паузе, старая очередь сброшена), и только когда ванильная прорисовка вокруг
 * точки готова — возобновляем красную зону 64+ (vanillaFirstOnTeleport).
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
	private static final long FUTURE_TIMEOUT_SECONDS = 40L;
	/** Сколько тиков ждём ванильную прогрузку после телепорта, прежде чем возобновить преген принудительно. */
	private static final int DEFER_TIMEOUT_TICKS = 200;

	// --- teleport: vanilla-first ---
	private boolean deferPreGen = false;
	private ChunkPos deferCenter = null;
	private int deferTicks = 0;

	public static ChunkPregenerator get() {
		return INSTANCE;
	}

	/** Задача генерации: позиция + номер попытки (для ретраев). */
	private record Task(ChunkPos pos, int attempts) {
	}

	private MinecraftServer server;
	private ServerLevel level;
	private ChunkPos center = new ChunkPos(0, 0);

	/** Радиус прорисовки (чанков view-distance) и опережение красной зоны впереди игрока (leadChunks). */
	private int viewDistance = 16;
	private int redRadius = 64;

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
	private final Map<UUID, ChunkPos> lastPos = new HashMap<>();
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
			MC2Optimizer.LOGGER.info("[MC2] Стартовый квадрат {}x{} готов — поддержание запаса: красная опережает игрока на {} чанков",
					2 * r + 1, 2 * r + 1, redRadius);
		} else {
			MC2Optimizer.LOGGER.info("[MC2] Прегенерация: стартовый квадрат {}x{} ({} чанков, статус {}) вокруг спавна {}, кольцо {}/{}; опережение красной {} чанков, полоса шириной {}; лимит {} чанков/сек",
					2 * r + 1, 2 * r + 1, total, TARGET_STATUS, center, ring, r,
					redRadius, 2 * (viewDistance + 1) + 1, resolveRate(cfg.pregen));
		}
	}

	public synchronized void stop() {
		if (active) {
			saveProgress();
		}
		active = false;
		level = null;
		server = null;
		lastPos.clear();
		deferPreGen = false;
		deferCenter = null;
		rateWindow.clear();
	}

	/**
	 * viewDistance — серверный view-distance (в ванилле 1.20.1 один на всех, per-player нет;
	 * в singleplayer = render distance); задаёт полуширина полосы догенерации (cross=view+1).
	 * redRadius = leadChunks — абсолютное опережение красной зоны впереди игрока (дефолт 64).
	 * Пересчитываем каждый тик, чтобы реагировать на смену прорисовки в рантайме.
	 */
	private void refreshRadii() {
		ModConfig.PregenConfig cfg = ModConfig.get().pregen;
		this.viewDistance = cfg.viewDistanceOverride > 0
				? cfg.viewDistanceOverride
				: Math.max(2, server.getPlayerList().getViewDistance());
		// redRadius = абсолютное опережение красной зоны впереди игрока (дефолт 64).
		this.redRadius = Math.max(1, cfg.leadChunks);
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

		detectTeleports();
		if (deferPreGen) {
			deferTicks++;
			if (vanillaReady(deferCenter) || deferTicks > DEFER_TIMEOUT_TICKS) {
				deferPreGen = false;
				MC2Optimizer.LOGGER.info("[MC2] Ванильная прогрузка вокруг {} готова — возобновляю преген красной зоны (64+)", deferCenter);
			}
		}
		if (!deferPreGen) {
			maintainMargins();
			drain();
		}
		if (tick % 1200 == 0) { // каждые 60 секунд
			saveProgress();
		}
	}

	/**
	 * Детект телепорта/большого прыжка в неизведанное: если игрок сместился больше чем на
	 * view-distance за тик — сначала отдаём ваниле догрузку ближайших чанков вокруг новой
	 * точки (pregen на паузе, старая очередь сброшена), и только потом возобновляем 64+.
	 */
	private void detectTeleports() {
		ModConfig cfg = ModConfig.get();
		int threshold = Math.max(4, viewDistance);
		Set<UUID> seen = new HashSet<>();
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (player.level() != level) {
				lastPos.remove(player.getUUID());
				continue;
			}
			seen.add(player.getUUID());
			ChunkPos now = player.chunkPosition();
			ChunkPos last = lastPos.put(player.getUUID(), now);
			if (last == null) {
				continue;
			}
			int jump = Math.max(Math.abs(now.x - last.x), Math.abs(now.z - last.z));
			if (cfg.pregen.vanillaFirstOnTeleport && jump > threshold) {
				deferPreGen = true;
				deferCenter = now;
				deferTicks = 0;
				frontierQueue.clear();
				retryQueue.clear();
				MC2Optimizer.LOGGER.info("[MC2] Прыжок на {} чанков (телепорт?) — сначала ванильная прогрузка вокруг {}, преген на паузе", jump, now);
			}
		}
		lastPos.keySet().retainAll(seen);
	}

	/** Готова ли ванильная прогрузка вокруг точки: все чанки в радиусе view загружены (FULL). */
	private boolean vanillaReady(ChunkPos c) {
		if (c == null) {
			return true;
		}
		int r = Math.max(2, viewDistance);
		for (int dx = -r; dx <= r; dx++) {
			for (int dz = -r; dz <= r; dz++) {
				if (level.getChunkSource().getChunkNow(c.x + dx, c.z + dz) == null) {
					return false;
				}
			}
		}
		return true;
	}

	// ================= Фаза 2: поддержание запаса красной зоны =================

	/**
	 * Для каждого игрока по 4 направлениям проверяем: есть ли уже созданный (красный) чанк
	 * на redRadius (дефолт 64) впереди? Если край уже дальше — НИЧЕГО не делаем; если не
	 * хватает — догенерируем ТОЛЬКО недостающую полосу (полуширина = прорисовка+1), чтобы
	 * красный всегда опережал жёлтый на redRadius. Это и есть «проверка через 64 в одну и
	 * в другую сторону»: не имитируем загрузку игрока, просто холодная догенерация на диск.
	 */
	private void maintainMargins() {
		ModConfig cfg = ModConfig.get();
		if (!cfg.pregen.frontierEnabled || !bootstrapDone) {
			return;
		}
		int lead = redRadius;         // насколько красный опережает игрока (64)
		int cross = viewDistance + 1; // полуширина полосы = прорисовка (+1 осевое протяжение)
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (player.level() != level) {
				continue;
			}
			ChunkPos p = player.chunkPosition();
			// восток/запад: край по x для строк z в [p.z-cross, p.z+cross]
			for (int z = p.z - cross; z <= p.z + cross; z++) {
				int eastTarget = p.x + lead;
				int curE = eastEdge.getOrDefault(z, p.x);
				if (curE < eastTarget) {
					for (int x = curE + 1; x <= eastTarget; x++) enqueue(new ChunkPos(x, z));
					eastEdge.put(z, eastTarget);
				}
				int westTarget = p.x - lead;
				int curW = westEdge.getOrDefault(z, p.x);
				if (curW > westTarget) {
					for (int x = curW - 1; x >= westTarget; x--) enqueue(new ChunkPos(x, z));
					westEdge.put(z, westTarget);
				}
			}
			// север/юг: край по z для колонок x в [p.x-cross, p.x+cross]
			for (int x = p.x - cross; x <= p.x + cross; x++) {
				int southTarget = p.z + lead;
				int curS = southEdge.getOrDefault(x, p.z);
				if (curS < southTarget) {
					for (int z = curS + 1; z <= southTarget; z++) enqueue(new ChunkPos(x, z));
					southEdge.put(x, southTarget);
				}
				int northTarget = p.z - lead;
				int curN = northEdge.getOrDefault(x, p.z);
				if (curN > northTarget) {
					for (int z = curN - 1; z >= northTarget; z--) enqueue(new ChunkPos(x, z));
					northEdge.put(x, northTarget);
				}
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

	/** Конкурентность: конфиг >0 = вручную, иначе auto от CPU (clamp 4..16). */
	private static int resolveConc(ModConfig.PregenConfig cfg) {
		return cfg.maxConcurrentChunks > 0
				? cfg.maxConcurrentChunks
				: Math.max(4, Math.min(16, Runtime.getRuntime().availableProcessors() - 2));
	}

	/** Rate (чанков/сек): конфиг >0 = вручную, иначе concurrency*10. */
	private static int resolveRate(ModConfig.PregenConfig cfg) {
		return cfg.maxChunksPerSecond > 0 ? cfg.maxChunksPerSecond : resolveConc(cfg) * 10;
	}

	private void drain() {
		ModConfig cfg = ModConfig.get();
		if (cfg.manuallyPaused) {
			return;
		}
		MemoryMonitor.Pressure pressure = MemoryMonitor.get().pressure();
		if (pressure == MemoryMonitor.Pressure.PAUSED) {
			return; // heap на исходе — новые чанки не генерим вообще
		}

		// Авто-масштаб под железо: 0 в конфиге = auto (от числа CPU). Больше worker-потоков = быстрее преген.
		int baseConc = resolveConc(cfg.pregen);
		int baseRate = resolveRate(cfg.pregen);

		int cap = pressure == MemoryMonitor.Pressure.SLOW
				? Math.max(1, baseConc / 2)
				: baseConc;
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
				? Math.max(1, baseRate / 4)
				: baseRate;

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
		// локальные ссылки: после остановки мира поля обнулятся, колбэк не должен NPE
		final MinecraftServer srv = server;
		try {
			// Тикет уровня FEATURES (34) держит чанк "вхолодную": террейн+декор, без света/спавна/
			// FULL-конверсии и без симуляции. Снимем его, как только генерация завершится.
			source.addRegionTicket(TICKET, pos, PREGEN_TICKET_DISTANCE, pos);
			// getChunkFutureMainThread — БЕЗ managedBlock: generation реально асинхронна на worker-потоках
			// (публичный getChunkFuture блокировал бы серверный тик до конца генерации — отсюда и были лаги).
			accessor.mc2$getChunkFutureMainThread(pos.x, pos.z, TARGET_STATUS, true)
					// страховка от ванильной гонки ChunkHolder (future может не завершиться -> утечка)
					.completeOnTimeout(null, FUTURE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
					.whenComplete((either, error) -> srv.execute(() -> {
						try {
							try {
								source.removeRegionTicket(TICKET, pos, PREGEN_TICKET_DISTANCE, pos);
							} catch (Throwable t) {
								MC2Optimizer.LOGGER.warn("[MC2] Не удалось снять тикет для {}", pos, t);
							}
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
						} finally {
							inFlight.decrementAndGet(); // всегда, даже при исключении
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
