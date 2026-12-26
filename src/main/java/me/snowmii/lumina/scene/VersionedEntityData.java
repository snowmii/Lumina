package me.snowmii.lumina.scene;

import java.util.concurrent.atomic.AtomicInteger;

public interface VersionedEntityData {
    AtomicInteger CLIENT_EPOCH = new AtomicInteger();

    int lumina$version();

    static int clientEpoch() {
        return CLIENT_EPOCH.get();
    }

    static void bumpClientEpoch() {
        CLIENT_EPOCH.incrementAndGet();
    }
}

