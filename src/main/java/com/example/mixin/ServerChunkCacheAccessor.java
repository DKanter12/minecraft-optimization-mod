package com.example.mixin;

import com.mojang.datafixers.util.Either;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.concurrent.CompletableFuture;

/**
 * Доступ к приватному {@code ServerChunkCache.getChunkFutureMainThread}.
 *
 * Зачем: публичный {@code getChunkFuture(...)}, вызванный с серверного потока, делает
 * {@code managedBlock(future::isDone)} — то есть БЛОКИРУЕТ тик до конца генерации
 * (синхронно, с просадкой TPS). {@code getChunkFutureMainThread} лишь строит DAG задач
 * и возвращает future, который доделывается на worker-потоках чанковой системы — без блокировки.
 * Это тот же приём, что использует Chunky. Вызывать строго с серверного потока
 * (внутри — работа с DistanceManager, он не thread-safe).
 */
@Mixin(ServerChunkCache.class)
public interface ServerChunkCacheAccessor {

	@Invoker("getChunkFutureMainThread")
	CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>> mc2$getChunkFutureMainThread(
			int chunkX, int chunkZ, ChunkStatus status, boolean create);
}
