package com.netcracker.core.declarative.service.composite;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class SerialWriteQueueTest {

    private final List<Integer> written = Collections.synchronizedList(new ArrayList<>());

    @Test
    void inOrderWritesEverySubmissionWithItsOwnStateOneAtATime() {
        HeldWriter writer = new HeldWriter();
        SerialWriteQueue<Integer> queue = SerialWriteQueue.inOrder(writer, "thing", written::add);

        CompletionStage<Void> first = queue.submit(1);
        CompletionStage<Void> second = queue.submit(2);
        CompletionStage<Void> third = queue.submit(3);

        assertThat(writer.heldCount()).isEqualTo(1);
        writer.releaseNext();
        assertThat(first.toCompletableFuture()).isCompleted();
        assertThat(second.toCompletableFuture()).isNotDone();
        writer.releaseAll();

        assertThat(written).containsExactly(1, 2, 3);
        assertThat(second.toCompletableFuture()).isCompleted();
        assertThat(third.toCompletableFuture()).isCompleted();
    }

    @Test
    void latestWinsKeepsOneWriteInFlightAndAtMostOnePending() {
        HeldWriter writer = new HeldWriter();
        SerialWriteQueue<Integer> queue = SerialWriteQueue.latestWins(writer, "thing", written::add);

        List<CompletionStage<Void>> submissions = IntStream.rangeClosed(1, 50).mapToObj(queue::submit).toList();

        assertThat(writer.heldCount()).isEqualTo(1);
        writer.releaseAll();

        assertThat(written).hasSizeLessThanOrEqualTo(2).containsOnly(50);
        assertThat(submissions).allSatisfy(s -> assertThat(s.toCompletableFuture()).isCompleted());
    }

    @Test
    void latestWinsSupersededSubmissionsShareTheCompletionOfThePendingWrite() {
        HeldWriter writer = new HeldWriter();
        SerialWriteQueue<Integer> queue = SerialWriteQueue.latestWins(writer, "thing", written::add);

        CompletionStage<Void> inFlight = queue.submit(1);
        CompletionStage<Void> superseded = queue.submit(2);
        CompletionStage<Void> newest = queue.submit(3);

        assertThat(superseded).isSameAs(newest);
        assertThat(inFlight).isNotSameAs(newest);
    }

    @Test
    void latestWinsRetryOfOlderStateAppliesTheNewestState() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        AtomicReference<String> stored = new AtomicReference<>();
        BackingOffWriter writer = new BackingOffWriter();
        SerialWriteQueue<String> queue = SerialWriteQueue.latestWins(writer, "thing", state -> {
            if (attempts.incrementAndGet() == 1) {
                throw new RuntimeException("503");
            }
            stored.set(state);
        });

        CompletionStage<Void> first = queue.submit("old");
        await().untilAsserted(() -> assertThat(attempts).hasValue(1));
        CompletionStage<Void> second = queue.submit("new");
        writer.retryGate.countDown();
        first.toCompletableFuture().get(10, TimeUnit.SECONDS);
        second.toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertThat(stored).hasValue("new");
    }

    @Test
    void failedWriteDoesNotBlockLaterWrites() {
        HeldWriter writer = new HeldWriter();
        SerialWriteQueue<Integer> queue = SerialWriteQueue.inOrder(writer, "thing", state -> {
            if (state == 1) {
                throw new RuntimeException("gave up");
            }
            written.add(state);
        });

        CompletionStage<Void> first = queue.submit(1);
        CompletionStage<Void> second = queue.submit(2);
        writer.releaseAll();

        assertThat(first.toCompletableFuture()).isCompletedExceptionally();
        assertThat(second.toCompletableFuture()).isCompleted();
        assertThat(written).containsExactly(2);
    }

    @Test
    void largeBacklogDrainsInOrderWhenWritesCompleteInline() throws Exception {
        // the first write is held while a big backlog piles up; after it is released every further write
        // completes immediately, which must not grow the call stack per queued entry
        int backlog = 20_000;
        List<CompletionStage<Void>> held = new ArrayList<>();
        AtomicReference<Runnable> firstWrite = new AtomicReference<>();
        K8sResourceWriter writer = new K8sResourceWriter() {
            @Override
            public CompletionStage<Void> submit(String description, Runnable operation) {
                if (firstWrite.get() == null) {
                    java.util.concurrent.CompletableFuture<Void> done = new java.util.concurrent.CompletableFuture<>();
                    firstWrite.set(() -> {
                        operation.run();
                        done.complete(null);
                    });
                    return done;
                }
                operation.run();
                return java.util.concurrent.CompletableFuture.completedFuture(null);
            }
        };
        SerialWriteQueue<Integer> queue = SerialWriteQueue.inOrder(writer, "thing", written::add);

        for (int i = 1; i <= backlog; i++) {
            held.add(queue.submit(i));
        }
        firstWrite.get().run();

        held.get(backlog - 1).toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertThat(written).hasSize(backlog);
        assertThat(written).isSorted();
        assertThat(written.get(0)).isEqualTo(1);
        assertThat(written.get(backlog - 1)).isEqualTo(backlog);
    }

    @Test
    void drainNeitherLosesNorRepeatsWritesWhenCompletionsMixInlineAndAsync() throws Exception {
        int total = 3_000;
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            AtomicInteger calls = new AtomicInteger();
            K8sResourceWriter writer = new K8sResourceWriter() {
                @Override
                public CompletionStage<Void> submit(String description, Runnable operation) {
                    int n = calls.incrementAndGet();
                    if (n % 3 == 0) {                       // completes inline
                        operation.run();
                        return java.util.concurrent.CompletableFuture.completedFuture(null);
                    }
                    if (n % 3 == 1) {                       // completes right away on another thread
                        return java.util.concurrent.CompletableFuture.runAsync(operation, pool);
                    }
                    return java.util.concurrent.CompletableFuture.runAsync(() -> {   // completes a bit later
                        try {
                            Thread.sleep(0, 200_000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        operation.run();
                    }, pool);
                }
            };
            SerialWriteQueue<Integer> queue = SerialWriteQueue.inOrder(writer, "thing", written::add);

            CompletionStage<Void> last = null;
            for (int i = 1; i <= total; i++) {
                last = queue.submit(i);
            }

            last.toCompletableFuture().get(30, TimeUnit.SECONDS);
            assertThat(written).isEqualTo(IntStream.rangeClosed(1, total).boxed().toList());
        } finally {
            pool.shutdownNow();
        }
    }
}
