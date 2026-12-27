package com.example.client.mixin;

import com.example.config.ModConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.HashMap;
import java.util.Map;

/**
 * ЭКСПЕРИМЕНТАЛЬНЫЙ окклюзионный кulling секций блоков (opt-in, по умолчанию ВЫКЛ).
 *
 * Идея (по запросу): не рендерить полностью скрытые/закрытые подземные секции (пещеры за
 * рельефом, толща камня), НО всегда держать видимую поверхность + оболочку вокруг неё,
 * чтобы при копании соседи (снизу/сбоку) были с текстурой без дыр/мерцания.
 *
 * Хук: Frustum.isVisible(AABB) — ванила через него решает рисовать ли секцию. Мы отсекаем
 * ТОЛЬКО AABB размера 16x16x16, выровненные по сетке секций (сущности не затрагиваются).
 *
 * Секция считается скрытой, если в ней НЕТ воздуха, видимого с неба (canSeeSky). Поверхность
 * и открытые пещерные входы имеют такой воздух → не куллятся. Глубокие закрытые секции — куллятся.
 *
 * Защиты от see-through:
 *  - игрок под землёй (canSeeSky(player)=false) → кulling полностью выключен;
 *  - оболочка: секция куллится только если ВСЕ 6 соседних секций тоже скрыты (т.е. вокруг
 *    видимой поверхности остаётся пояс непустых секций — текстуры соседей при копании готовы);
 *  - секции рядом с игроком (<=1 по x/z) не куллятся;
 *  - кэш пересчитывается раз в N тиков ( reacts на изменения мира с задержкой).
 */
@Mixin(Frustum.class)
public class BlockOcclusionCullingMixin {

	// key = BlockPos.asLong(origin) -> {noSkyAir ? 1 : 0, gameTime}
	private static final Map<Long, long[]> MC2$CACHE = new HashMap<>();

	@Inject(method = "isVisible", at = @At("HEAD"), cancellable = true)
	private void mc2$occludeHiddenSections(AABB box, CallbackInfoReturnable<Boolean> cir) {
		ModConfig.ClientConfig cfg = ModConfig.get().client;
		if (!cfg.blockOcclusionCulling) {
			return;
		}
		if (box.getXsize() != 16 || box.getYsize() != 16 || box.getZsize() != 16) {
			return; // не секция (сущности и т.п.) — не трогаем
		}
		int minX = (int) Math.floor(box.minX);
		int minY = (int) Math.floor(box.minY);
		int minZ = (int) Math.floor(box.minZ);
		if ((minX & 15) != 0 || (minY & 15) != 0 || (minZ & 15) != 0) {
			return; // не выровнено по сетке секций
		}
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc.level;
		Player player = mc.player;
		if (level == null || player == null) {
			return;
		}
		if (!level.canSeeSky(player.blockPosition())) {
			return; // игрок под землёй — кulling выключен (пещеры должны рисоваться)
		}
		int sx = minX >> 4;
		int sy = minY >> 4;
		int sz = minZ >> 4;
		int px = player.chunkPosition().x;
		int pz = player.chunkPosition().z;
		if (Math.abs(sx - px) <= 1 && Math.abs(sz - pz) <= 1) {
			return; // рядом с игроком не куллим
		}
		if (!mc2$noSkyAir(level, sx, sy, sz)) {
			return; // видимая поверхность / открытый вход — держим
		}
		// оболочка: держим, если хоть один сосед видим (has sky air)
		if (!mc2$noSkyAir(level, sx + 1, sy, sz) || !mc2$noSkyAir(level, sx - 1, sy, sz)
				|| !mc2$noSkyAir(level, sx, sy + 1, sz) || !mc2$noSkyAir(level, sx, sy - 1, sz)
				|| !mc2$noSkyAir(level, sx, sy, sz + 1) || !mc2$noSkyAir(level, sx, sy, sz - 1)) {
			return;
		}
		cir.setReturnValue(false); // полностью скрытая подземная секция — не рендерим
	}

	/** true если в секции НЕТ воздуха, видимого с неба (т.е. секция закрытая/подземная). Кэшируется. */
	private static boolean mc2$noSkyAir(ClientLevel level, int sx, int sy, int sz) {
		long key = BlockPos.asLong(sx << 4, sy << 4, sz << 4);
		long now = level.getGameTime();
		long[] entry = MC2$CACHE.get(key);
		if (entry != null && now - entry[1] <= ModConfig.get().client.occlusionRefreshTicks) {
			return entry[0] == 1;
		}
		boolean noSky = true;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		int x0 = sx << 4, y0 = sy << 4, z0 = sz << 4;
		outer:
		for (int x = x0; x < x0 + 16; x++) {
			for (int y = y0; y < y0 + 16; y++) {
				for (int z = z0; z < z0 + 16; z++) {
					pos.set(x, y, z);
					if (level.isEmptyBlock(pos) && level.canSeeSky(pos)) {
						noSky = false;
						break outer;
					}
				}
			}
		}
		MC2$CACHE.put(key, new long[]{noSky ? 1 : 0, now});
		return noSky;
	}
}
