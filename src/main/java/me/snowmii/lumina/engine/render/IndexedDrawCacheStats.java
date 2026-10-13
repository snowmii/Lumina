package me.snowmii.lumina.engine.render;

/** Read-only cache counters for frame diagnostics. */
public interface IndexedDrawCacheStats {
    long lumina$indexedDrawCacheHits();

    long lumina$indexedDrawCacheMisses();
}
