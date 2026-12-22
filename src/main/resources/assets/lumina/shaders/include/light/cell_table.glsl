void CELL_TOUCH(uint slot) {
#ifdef LUMINA_SUBGROUP_COALESCE
    if (!subgroupAllEqual(slot) || subgroupElect())
#endif
    {
        uint w = slot >> 5u;
        uint bit = 1u << (slot & 31u);
        if ((CELL_VISITED[w] & bit) == 0u) atomicOr(CELL_VISITED[w], bit);
    }
}

uint CELL_FIND(uint64_t key, bool insert, bool touch) {
    uint bucket = pcgHash(uint(key) ^ pcgHash(uint(key >> 32))) & (CELL_BUCKETS - 1u);
    uint occWord = bucket >> 1u;
    uint occShift = (bucket & 1u) * CELL_BUCKET_SLOTS;
    uint occMask = (CELL_OCCUPIED[occWord] >> occShift) & 0xFFFFu;
    uint base = bucket * CELL_BUCKET_SLOTS;

    for (uint s = occMask; s != 0u; s &= s - 1u) {
        uint slot = base + uint(findLSB(s));
        if (CELL_KEYS[slot] == key) {
            if (touch) CELL_TOUCH(slot);
            return slot;
        }
    }
    if (!insert) return CELL_NONE;

    for (uint f = (~occMask) & 0xFFFFu; f != 0u; f &= f - 1u) {
        uint i = uint(findLSB(f));
        uint slot = base + i;
        uint64_t prev = atomicCompSwap(CELL_KEYS[slot], CELL_EMPTY, key);
        if (prev == CELL_EMPTY || prev == key) {
            if (prev == CELL_EMPTY) atomicOr(CELL_OCCUPIED[occWord], 1u << (occShift + i));
            if (touch) CELL_TOUCH(slot);
            return slot;
        }
    }
    return CELL_NONE;
}

uint CELL_AGE_BUCKET(uint bucket, uint frame, out uint occupied) {
    uint word = bucket >> 1u;
    uint shift = (bucket & 1u) * CELL_BUCKET_SLOTS;
    occupied = (CELL_OCCUPIED[word] >> shift) & 0xFFFFu;
    uint visited = (atomicAnd(CELL_VISITED[word], ~(0xFFFFu << shift)) >> shift) & occupied;
    uint base = bucket * CELL_BUCKET_SLOTS;
    for (uint s = visited; s != 0u; s &= s - 1u) CELL_LAST_HIT[base + uint(findLSB(s))] = frame;
    if (occupied != 0xFFFFu) return CELL_NONE;
    uint oldest = CELL_NONE;
    uint oldestAge = 0u;
    for (uint cell = base; cell < base + CELL_BUCKET_SLOTS; ++cell) {
        uint age = frame - CELL_LAST_HIT[cell];
        if (age > oldestAge) {
            oldest = cell;
            oldestAge = age;
        }
    }
    return oldest;
}

#undef CELL_KEYS
#undef CELL_VISITED
#undef CELL_OCCUPIED
#undef CELL_LAST_HIT
#undef CELL_TOUCH
#undef CELL_FIND
#undef CELL_AGE_BUCKET
