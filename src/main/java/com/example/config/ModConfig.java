package com.example.config;

import com.example.MC2Optimizer;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Конфиг MC2 Optimizer. Хранится в config/mc2optimizer.json.
 * Все значения можно менять без пересборки (перезагрузка — рестарт сервера/мира).
 */
public class ModConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static volatile ModConfig INSTANCE = new ModConfig();

	public static ModConfig get() {
		return INSTANCE;
	}

	/** Система прегенерации чанков. */
	public static class PregenConfig {
		/** Главный переключатель прегенерации. */
		public boolean enabled = true;
		/** Радиус стартового квадрата (в чанках) вокруг спавна при создании мира. 32 => ~64x64 чанков. */
		public int initialSquareRadius = 32;
		/** Сколько чанков может генерироваться одновременно (при NORMAL-давлении на память). */
		public int maxConcurrentChunks = 6;
		/** Лимит скорости прегенерации, чанков в секунду (скользящее окно). */
		public int maxChunksPerSecond = 40;
		/** Если сервер не держит TPS (тик > 45мс), урезать прегенерацию до минимума. */
		public boolean yieldOnLowTps = true;
		/** Принцип "сдвиг квадрата прорисовки на 1 чанк = генерится соответствующая новая часть красной зоны". */
		public boolean frontierEnabled = true;
		/** Абсолютное опережение красной зоны впереди игрока, в чанках («проверка через 64 в одну
		 *  и в другую сторону»). Если край уже дальше — ничего не генерим; если ближе — догенерируем
		 *  недостающую полосу. Красный = создано на диске, но НЕ загружено в память. */
		public int leadChunks = 64;
		/** Ручной override радиуса прорисовки (чанков). -1 = брать view-distance сервера автоматически. */
		public int viewDistanceOverride = -1;
		/** При телепорте в неизведанное: сначала ванила догружает ближайшие чанки вокруг точки,
		 *  и только потом мод начинает красную зону 64+. Преген на паузе до готовности ванилы. */
		public boolean vanillaFirstOnTeleport = true;
		/** Доля использования heap (0..1), при которой генерация замедляется в 4 раза. */
		public double memorySlowThreshold = 0.80;
		/** Доля использования heap (0..1), при которой генерация полностью останавливается. */
		public double memoryPauseThreshold = 0.90;
		/** Период семплирования памяти фоновым потоком, мс. */
		public long memorySampleIntervalMs = 1000;
	}

	/** Троттлинг AI мобов по расстоянию до ближайшего игрока (модуль vanilla). */
	public static class AiConfig {
		public boolean throttleEnabled = true;
		/** До этой дистанции AI работает каждый тик (без потерь). */
		public double nearDistance = 32;
		/** Дальше этой дистанции AI работает с интервалом farInterval. */
		public double farDistance = 64;
		/** Интервал тиков AI между nearDistance и farDistance. */
		public int midInterval = 2;
		/** Интервал тиков AI дальше farDistance. */
		public int farInterval = 4;
	}

	/** Пропуск тиков далёких сущностей (TPS-буст, модуль vanilla). */
	public static class EntityConfig {
		public boolean tickSkipEnabled = true;
		/** До этой дистанции сущности тикают каждый тик. */
		public double nearDistance = 64;
		/** Граница между midInterval и farInterval. */
		public double midDistance = 128;
		/** Интервал тиков между nearDistance и midDistance. */
		public int midInterval = 2;
		/** Интервал тиков дальше midDistance. */
		public int farInterval = 4;
	}

	/** Клиентские оптимизации FPS (модуль vanilla). */
	public static class ClientConfig {
		/** Отсечение рендера далёких сущностей. */
		public boolean entityCullingEnabled = true;
		/** Базовая дистанция отсечения (блоков). Мелкие сущности отсекаются раньше. */
		public double entityCullDistance = 96;
		/** Отсекать ли других игроков (по умолчанию нет, чтобы не ломать PvP). */
		public boolean cullPlayers = false;
		/** Кап частиц при низком FPS. */
		public boolean particleCapEnabled = true;
		/** Ниже этого FPS включается агрессивный кап частиц. */
		public int particleFpsThreshold = 45;
		/** Максимум частиц при низком FPS. */
		public int particleCap = 1500;
		/** ЭКСПЕРИМЕНТАЛЬНО (opt-in): окклюзионный кulling скрытых подземных секций блоков.
		 *  Видимая поверхность + оболочка вокруг неё сохраняются (текстуры соседей при копании готовы). */
		public boolean blockOcclusionCulling = false;
		/** Период пересчёта кэша окклюзии, тиков (реакция на изменения мира). */
		public int occlusionRefreshTicks = 40;
	}

	/** Мастер-переключатель ОТДЕЛЬНОГО модуля «оптимизация ванилы» (AI-троттлинг, пропуск тиков
	 *  сущностей, клиентский кulling, кап частиц). НЕ зависит от pregen.enabled — чанки и
	 *  ванилла-оптимизации включаются/выключаются независимо. */
	public boolean vanillaOptimizations = true;

	public PregenConfig pregen = new PregenConfig();
	public AiConfig ai = new AiConfig();
	public EntityConfig entities = new EntityConfig();
	public ClientConfig client = new ClientConfig();

	/** Ручная пауза прегенерации (/mc2 pause). В файл не сохраняется. */
	public transient volatile boolean manuallyPaused = false;

	private static Path file() {
		return FabricLoader.getInstance().getConfigDir().resolve("mc2optimizer.json");
	}

	public static void load() {
		Path path = file();
		try {
			if (Files.exists(path)) {
				ModConfig loaded = GSON.fromJson(Files.readString(path), ModConfig.class);
				if (loaded != null) {
					if (loaded.pregen == null) loaded.pregen = new PregenConfig();
					if (loaded.ai == null) loaded.ai = new AiConfig();
					if (loaded.entities == null) loaded.entities = new EntityConfig();
					if (loaded.client == null) loaded.client = new ClientConfig();
					INSTANCE = loaded;
					MC2Optimizer.LOGGER.info("[MC2] Конфиг загружен из {}", path);
					return;
				}
			}
		} catch (Exception e) {
			MC2Optimizer.LOGGER.warn("[MC2] Не удалось прочитать конфиг, использую значения по умолчанию", e);
		}
		save();
	}

	public static void save() {
		try {
			Files.writeString(file(), GSON.toJson(INSTANCE));
		} catch (Exception e) {
			MC2Optimizer.LOGGER.warn("[MC2] Не удалось сохранить конфиг", e);
		}
	}
}
