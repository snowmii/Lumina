package me.snowmii.lumina.engine.render;

import net.minecraft.client.renderer.DynamicGpuData;

/** Bounded memoization for immutable terrain draw records. */
public final class IndexedDrawCache {
    static final int CAPACITY = 16_384;
    private static final int MASK = CAPACITY - 1;

    private final DynamicGpuData.IndexedDraw[] entries = new DynamicGpuData.IndexedDraw[CAPACITY];
    private long hits;
    private long misses;

    public DynamicGpuData.IndexedDraw find(
        int indexCount,
        int instanceCount,
        int firstIndex,
        int baseVertex,
        int baseInstance
    ) {
        int slot = slot(indexCount, instanceCount, firstIndex, baseVertex, baseInstance);
        DynamicGpuData.IndexedDraw cached = entries[slot];
        if (cached != null
            && cached.indexCount() == indexCount
            && cached.instanceCount() == instanceCount
            && cached.firstIndex() == firstIndex
            && cached.baseVertex() == baseVertex
            && cached.baseInstance() == baseInstance) {
            hits++;
            return cached;
        }

        misses++;
        return null;
    }

    public DynamicGpuData.IndexedDraw store(
        int indexCount,
        int instanceCount,
        int firstIndex,
        int baseVertex,
        int baseInstance,
        DynamicGpuData.IndexedDraw created
    ) {
        if (created.indexCount() != indexCount
            || created.instanceCount() != instanceCount
            || created.firstIndex() != firstIndex
            || created.baseVertex() != baseVertex
            || created.baseInstance() != baseInstance) {
            return created;
        }

        int slot = slot(indexCount, instanceCount, firstIndex, baseVertex, baseInstance);
        DynamicGpuData.IndexedDraw cached = entries[slot];
        if (cached != null
            && cached.indexCount() == indexCount
            && cached.instanceCount() == instanceCount
            && cached.firstIndex() == firstIndex
            && cached.baseVertex() == baseVertex
            && cached.baseInstance() == baseInstance) {
            return cached;
        }

        entries[slot] = created;
        return created;
    }

    public long hits() {
        return hits;
    }

    public long misses() {
        return misses;
    }

    static int slot(int indexCount, int instanceCount, int firstIndex, int baseVertex, int baseInstance) {
        int hash = indexCount;
        hash = 31 * hash + instanceCount;
        hash = 31 * hash + firstIndex;
        hash = 31 * hash + baseVertex;
        hash = 31 * hash + baseInstance;
        hash ^= hash >>> 16;
        hash *= 0x7feb352d;
        hash ^= hash >>> 15;
        return hash & MASK;
    }
}
