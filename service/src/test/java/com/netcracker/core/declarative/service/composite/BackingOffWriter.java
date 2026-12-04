package com.netcracker.core.declarative.service.composite;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Test stand-in for the asynchronous retrying {@link K8sResourceWriter}: an operation whose first attempt fails
 * waits until the test releases the retry (and a little longer), as if the write was backing off while newer
 * structure updates arrived.
 */
class BackingOffWriter extends K8sResourceWriter {
    final CountDownLatch retryGate = new CountDownLatch(1);

    @Override
    public CompletionStage<Void> submit(String description, Runnable operation) {
        return CompletableFuture.runAsync(() -> {
            try {
                operation.run();
            } catch (RuntimeException firstAttemptFailed) {
                awaitGate();
                operation.run();
            }
        });
    }

    private void awaitGate() {
        try {
            if (!retryGate.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("retry gate was not released");
            }
            // give a newer write that is NOT serialized behind this one the chance to finish first, so that a
            // missing queue is detected deterministically instead of depending on thread scheduling
            Thread.sleep(150);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
