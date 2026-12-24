package com.example.pregen;

import com.example.MC2Optimizer;
import com.example.config.ModConfig;

import java.lang.management.ManagementFactory;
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
				double u = sample();
				usage = u;
				ModConfig.PregenConfig cfg = ModConfig.get().pregen;
				Pressure now = u >= cfg.memoryPauseThreshold ? Pressure.PAUSED
						: u >= cfg.memorySlowThreshold ? Pressure.SLOW : Pressure.NORMAL;
				if (now != before) {
					pressure.set(now);
					MC2Optimizer.LOGGER.info("[MC2] Давление на память: {} (использование {}%)", now,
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

	private double sample() {
		double system = -1.0;
		try {
			var osBean = ManagementFactory.getOperatingSystemMXBean();
			if (osBean instanceof com.sun.management.OperatingSystemMXBean sun) {
				long total = sun.getTotalMemorySize();
				long free = sun.getFreeMemorySize();
				if (total > 0) {
					system = 1.0 - (double) free / (double) total;
				}
			}
		} catch (Throwable ignored) {
			// нет com.sun.management — падаем на heap
		}
		Runtime rt = Runtime.getRuntime();
		double heap = (double) (rt.totalMemory() - rt.freeMemory()) / Math.max(1L, rt.maxMemory());
		return Math.max(system, heap);
	}

	public Pressure pressure() {
		return pressure.get();
	}

	public double usage() {
		return usage;
	}
}
