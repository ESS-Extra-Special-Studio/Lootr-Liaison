package uk.co.extraspecialstudio.lootr_liaison.queue;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
// ResourceKey used by readLootTableId for 1.21 Optional/ResourceKey loot table fields
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import uk.co.extraspecialstudio.lootr_liaison.Config;
import uk.co.extraspecialstudio.lootr_liaison.LiaisonNbt;
import uk.co.extraspecialstudio.lootr_liaison.lootr.LootrAdapter;
import uk.co.extraspecialstudio.lootr_liaison.mimic.MimicStabilityLayer;

import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Queue of (dimension, pos, enqueueTick). Processes up to maxFinalizationsPerTick each server tick.
 * Only finalizes when currentTick >= enqueueTick + finalizationDelayTicks.
 */
public final class FinalizationQueue {

    private static final class Entry {
        final ResourceKey<Level> dim;
        final BlockPos pos;
        final long enqueueTick;

        Entry(ResourceKey<Level> dim, BlockPos pos, long enqueueTick) {
            this.dim = dim;
            this.pos = pos;
            this.enqueueTick = enqueueTick;
        }
    }

    private static final Deque<Entry> QUEUE = new ArrayDeque<>();
    private static final Map<String, Boolean> SEEN = new ConcurrentHashMap<>();

    public static void enqueue(ResourceKey<Level> dim, BlockPos pos, long currentTick) {
        String key = dim.location().toString() + "|" + pos.toShortString();
        if (SEEN.putIfAbsent(key, true) != null) return; // already enqueued
        QUEUE.addLast(new Entry(dim, pos, currentTick));
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        if (server == null) return;

        long now = server.overworld().getGameTime();
        int delay = Config.finalizationDelayTicks;
        int max = Config.maxFinalizationsPerTick;
        int done = 0;

        while (done < max && !QUEUE.isEmpty()) {
            Entry e = QUEUE.peekFirst();
            if (e == null) break;
            if (now < e.enqueueTick + delay) break; // still waiting; rest of queue is older so also waiting
            QUEUE.pollFirst();

            Level level = server.getLevel(e.dim);
            if (level == null || !level.isLoaded(e.pos)) continue;

            BlockEntity be = level.getBlockEntity(e.pos);
            if (!(be instanceof RandomizableContainerBlockEntity rcb)) continue;

            CompoundTag tag = be.getPersistentData();
            if (LiaisonNbt.isFinalized(tag)) continue;

            // Capture loot table before Lootr/vanilla may clear it — Dead Letters reads this stamp.
            ResourceLocation lootTable = readLootTableId(rcb);
            if (lootTable != null && !tag.contains(LiaisonNbt.LOOT_TABLE)) {
                tag.putString(LiaisonNbt.LOOT_TABLE, lootTable.toString());
            }

            // Finalize: hand to Lootr (adapter may no-op if Lootr does it itself) and stamp
            LootrAdapter.finalize(level, e.pos, rcb);

            tag.putBoolean(LiaisonNbt.FINALIZED, true);

            // Mimic: if roll at finalization, do it now
            if (Config.enableArtifactsMimicCompat && "finalization".equalsIgnoreCase(Config.mimicRollTiming)) {
                MimicStabilityLayer.rollAtFinalization(level, e.pos, rcb);
            }
            done++;
        }
    }

    @Nullable
    private static ResourceLocation readLootTableId(RandomizableContainerBlockEntity rcb) {
        try {
            Method m = RandomizableContainerBlockEntity.class.getMethod("getLootTable");
            Object result = m.invoke(rcb);
            if (result instanceof ResourceLocation rl) {
                return rl;
            }
            if (result instanceof ResourceKey<?> key) {
                return key.location();
            }
            if (result instanceof java.util.Optional<?> opt && opt.isPresent()) {
                Object inner = opt.get();
                if (inner instanceof ResourceLocation rl) {
                    return rl;
                }
                if (inner instanceof ResourceKey<?> key) {
                    return key.location();
                }
            }
        } catch (ReflectiveOperationException ignored) {
        }
        try {
            var field = RandomizableContainerBlockEntity.class.getDeclaredField("lootTable");
            field.setAccessible(true);
            Object result = field.get(rcb);
            if (result instanceof ResourceLocation rl) {
                return rl;
            }
            if (result instanceof ResourceKey<?> key) {
                return key.location();
            }
        } catch (ReflectiveOperationException ignored) {
        }
        return null;
    }
}
