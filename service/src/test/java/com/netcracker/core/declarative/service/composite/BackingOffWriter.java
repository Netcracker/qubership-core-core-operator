package com.netcracker.core.declarative.service.composite;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Test stand-in for the asynchronous retrying {@link K8sResourceWriter}: an operation whose first attempt fails
 * waits until the test releases the retry, as if the write was backing off while newer structure updates arrived.
 * Before retrying it also waits for every other write submitted to this writer, so a newer write that is NOT
 * serialized behind this one always finishes first and a missing queue is detected deterministically.
 */
class BackingOffWriter extends K8sResourceWriter {
    final CountDownLatch retryGate = new CountDownLatch(1);
    private final List<CompletableFuture<Void>> writes = new CopyOnWriteArrayList<>();

    @Override
    public CompletionStage<Void> submit(String description, Runnable operation) {
        CompletableFuture<Void> write = new CompletableFuture<>();
        writes.add(write);
        return write.completeAsync(() -> {
            try {
                operation.run();
            } catch (RuntimeException firstAttemptFailed) {
                awaitGate();
                awaitOtherWrites(write);
                operation.run();
            }
            return null;
        });
    }

    private void awaitGate() {
        try {
            if (!retryGate.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("retry gate was not released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private void awaitOtherWrites(CompletableFuture<Void> self) {
        for (CompletableFuture<Void> other : writes) {
            if (other == self) {
                continue;
            }
            try {
                other.get(10, TimeUnit.SECONDS);
            } catch (ExecutionException ignored) {
                // another write failing is fine, it only has to be done
            } catch (TimeoutException e) {
                throw new IllegalStateException("another write did not finish", e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }
}
