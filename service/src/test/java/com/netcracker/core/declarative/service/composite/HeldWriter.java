package com.netcracker.core.declarative.service.composite;

import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Test stand-in for the asynchronous {@link K8sResourceWriter} that does not run anything until the test says so:
 * a submitted operation is held, and runs (on the caller's thread) when released, so the test decides when a write
 * "happens" and can pile up submissions meanwhile. Its future completes when the operation ran.
 */
class HeldWriter extends K8sResourceWriter {
    private final Queue<Runnable> held = new ConcurrentLinkedQueue<>();

    @Override
    public CompletionStage<Void> submit(String description, Runnable operation) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        held.add(() -> {
            try {
                operation.run();
                done.complete(null);
            } catch (RuntimeException e) {
                done.completeExceptionally(e);
            }
        });
        return done;
    }

    int heldCount() {
        return held.size();
    }

    /** Runs the oldest held operation. */
    void releaseNext() {
        held.remove().run();
    }

    /** Runs held operations, including those that get submitted while releasing, until none is left. */
    void releaseAll() {
        Runnable next;
        while ((next = held.poll()) != null) {
            next.run();
        }
    }
}
