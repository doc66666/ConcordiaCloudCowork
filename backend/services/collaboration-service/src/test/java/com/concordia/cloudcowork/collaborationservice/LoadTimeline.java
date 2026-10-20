package com.concordia.cloudcowork.collaborationservice;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Opt-in bounded test-only timeline. No disk I/O while requests are being measured. */
final class LoadTimeline {
    private static final long ORIGIN = System.nanoTime();
    private static final Queue<Map<String,Object>> EVENTS = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger COUNT = new AtomicInteger();
    static void event(String phase, long started, int queued, int active) {
        if (!Boolean.getBoolean("load.trace")) return;
        long end=System.nanoTime();
        if(COUNT.getAndIncrement()<100_000) EVENTS.add(Map.of("phase",phase,
                "startMs",(started-ORIGIN)/1e6,"endMs",(end-ORIGIN)/1e6,
                "durationMs",(end-started)/1e6,"queued",queued,"active",active,
                "thread",Thread.currentThread().getName()));
    }
    static <T> T measure(String phase, Supplier<T> work) {
        long start=System.nanoTime();
        try { return work.get(); } finally { event(phase,start,0,0); }
    }
    static void save(Path ready) throws Exception {
        if(Boolean.getBoolean("load.trace")) Files.writeString(ready.resolveSibling(ready.getFileName()+"-timeline.json"),
                DocumentContentClusterTest.JSON.writeValueAsString(Map.of("recorded",EVENTS.size(),"total",COUNT.get(),"events",EVENTS)));
    }
}
