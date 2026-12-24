package com.example.pregen;

import com.example.MC2Optimizer;
import com.example.config.ModConfig;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Фоновый поток контроля памяти — одна из "многопоточных" частей мода:
 * семплирует использование RAM вне серверного тика и переключает уровни давления.
 *
 * Уровни:
 *  - NORMAL  — генерация на полной скорости;
 *  - SLOW    — оперативка заканчивается (>= memorySlowThreshold): генерация в 4 раза медленнее,
 *              тики далёких сущностей ещё реже;
 *  - PAUSED  — оперативка на исходе (>= memoryPauseThreshold): чанки впервые НЕ генерируются вообще.
 *
 * Используется max(системная RAM, JVM heap): на выделенном сервере важно и то, и другое.
 */
public final class MemoryMonitor {
	public enum Pressure { NORMAL, SLOW, PAUSED }

	private static final MemoryMonitor INSTANCE = new MemoryMonitor();

	public static MemoryMonitor get() {
		return INSTANCE;
	}

	private final AtomicReference<Pressure> pressure = new AtomicReference<>(Pressure.NORMAL);
	/** Гистерезис возобновления: 10 процентных пунктов. */
	private static final double RESUME_MARGIN = 0.10;
	private volatile double usage = 0.0;
	private volatile boolean running = false;
	private Thread thread;

	public void start() {
		if (running) {
			return;
		}
		running = true;
		thread = new Thread(this::loop, "MC2-MemoryMonitor");
		thread.setDaemon(true);
		thread.setPriority(Thread.MIN_PRIORITY + 1);
		thread.start();
		MC2Optimizer.LOGGER.info("[MC2] Поток контроля памяти запущен");
	}

	public void stop() {
		running = false;
		if (thread != null) {
			thread.interrupt();
			thread = null;
		}
		pressure.set(Pressure.NORMAL);
	}

	private void loop() {
		while (running) {
			try {
				Pressure before = pressure.get();
				double raw = sample();
				// EMA-сглаживание: пила GC в singleplayer давала ложные паузы на "в лоб" измерении
				usage = usage == 0.0 ? raw : usage * 0.9 + raw * 0.1;
				double u = usage;
				ModConfig.PregenConfig cfg = ModConfig.get().pregen;
				Pressure now = nextPressure(before, u, cfg.memorySlowThreshold, cfg.memoryPauseThreshold);
				if (now != before) {
					pressure.set(now);
					MC2Optimizer.LOGGER.info("[MC2] Давление на память: {} (heap {}%, сглаж.)", now,
							String.format("%.1f", u * 100));
				}
				Thread.sleep(Math.max(200L, cfg.memorySampleIntervalMs));
			} catch (InterruptedException e) {
				return;
			} catch (Throwable t) {
				MC2Optimizer.LOGGER.warn("[MC2] Ошибка в потоке контроля памяти", t);
			}
		}
	}

	/** Гистерезис RESUME_MARGIN: выход из состояния только когда использование упало на 10 п.п. ниже порога — иначе будет дребезг пауза/возобновление. */
	private static Pressure nextPressure(Pressure before, double usage, double slow, double pause) {
		switch (before) {
			case PAUSED:
				if (usage >= pause - RESUME_MARGIN) {
					return Pressure.PAUSED;
				}
				return usage >= slow ? Pressure.SLOW : Pressure.NORMAL;
			case SLOW:
				if (usage >= pause) {
					return Pressure.PAUSED;
				}
				if (usage < slow - RESUME_MARGIN) {
					return Pressure.NORMAL;
				}
				return Pressure.SLOW;
			default:
				if (usage >= pause) {
					return Pressure.PAUSED;
				}
				return usage >= slow ? Pressure.SLOW : Pressure.NORMAL;
		}
	}

	/**
	 * Heap — основной сигнал: worldgen аллоцирует именно в куче JVM.
	 * Системную RAM намеренно НЕ используем: на Linux page cache выглядит как
	 * "90% занято" при куче свободной памяти, а на shared-хостинге шумят соседи.
	 */
	private double sample() {
		MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
		long max = heap.getMax();
		if (max <= 0) {
			return 0.0;
		}
		return (double) heap.getUsed() / (double) max;
	}

	public Pressure pressure() {
		return pressure.get();
	}

	public double usage() {
		return usage;
	}
}
