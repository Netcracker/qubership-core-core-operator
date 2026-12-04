package com.netcracker.core.declarative.service.composite;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Runs the writes of one resource one at a time, so a retrying older write can never finish after, and override,
 * a newer one. A failed write does not block later ones.
 * <ul>
 *   <li>{@link #inOrder}: every submission is written, in order, with the state it was submitted with. Its future
 *   completes when <i>that</i> state was written.</li>
 *   <li>{@link #latestWins}: one write in flight and at most one pending; a pending state is replaced by a newer
 *   one and the submissions share its completion. Every attempt applies the newest state.</li>
 * </ul>
 *
 * @param <D> desired state of the resource
 */
public class SerialWriteQueue<D> {

    private final K8sResourceWriter writer;
    private final String description;
    private final Consumer<D> operation;
    private final boolean latestWins;

    private final Object lock = new Object();
    /** Writes that have not started yet. Guarded by {@code lock}. */
    private final Deque<Entry<D>> pending = new ArrayDeque<>();
    /** Whether a drain is active: a write is in flight or about to start. Guarded by {@code lock}. */
    private boolean running;

    private static final int REGISTERING = 0;
    /** The write completed before the drain loop finished registering its callback: the loop continues. */
    private static final int COMPLETED_INLINE = 1;
    /** The callback is registered and the write is still running: the callback continues the drain. */
    private static final int REGISTERED = 2;

    private SerialWriteQueue(K8sResourceWriter writer, String description, Consumer<D> operation, boolean latestWins) {
        this.writer = Objects.requireNonNull(writer, "writer");
        this.description = Objects.requireNonNull(description, "description");
        this.operation = Objects.requireNonNull(operation, "operation");
        this.latestWins = latestWins;
    }

    /**
     * @param operation writes the given state to Kubernetes; may be retried
     */
    public static <D> SerialWriteQueue<D> inOrder(K8sResourceWriter writer, String description, Consumer<D> operation) {
        return new SerialWriteQueue<>(writer, description, operation, false);
    }

    /**
     * @param operation writes the given state to Kubernetes; may be retried
     */
    public static <D> SerialWriteQueue<D> latestWins(K8sResourceWriter writer, String description, Consumer<D> operation) {
        return new SerialWriteQueue<>(writer, description, operation, true);
    }

    /**
     * @return a future that completes when the write of {@code desired} (or, for {@link #latestWins}, of a newer
     * state that superseded it) is done, or fails after all retries
     */
    public CompletionStage<Void> submit(D desired) {
        Objects.requireNonNull(desired, "desired");
        Entry<D> entry;
        boolean startDrain;
        synchronized (lock) {
            Entry<D> last = pending.peekLast();
            if (latestWins && last != null) {
                pending.removeLast();
                entry = new Entry<>(desired, last.done());
            } else {
                entry = new Entry<>(desired, new CompletableFuture<>());
            }
            pending.addLast(entry);
            startDrain = !running;
            running = true;
        }
        if (startDrain) {
            drain();
        }
        return entry.done();
    }

    /**
     * Writes pending entries one at a time until none is left. A loop instead of a callback calling itself: when
     * writes complete inline the next one is started by this loop, so a long backlog does not grow the call stack.
     * When a write completes later, on another thread, its callback continues the drain there. Exactly one of the
     * two continues, decided by {@code handoff}.
     */
    private void drain() {
        while (true) {
            Entry<D> entry;
            synchronized (lock) {
                entry = pending.pollFirst();
                if (entry == null) {
                    running = false;
                    return;
                }
            }
            CompletionStage<Void> write;
            try {
                write = writer.submit(description, () -> operation.accept(stateToWrite(entry)));
            } catch (RuntimeException e) {
                entry.done().completeExceptionally(e);
                continue;
            }
            AtomicInteger handoff = new AtomicInteger(REGISTERING);
            write.whenComplete((result, failure) -> {
                if (failure == null) {
                    entry.done().complete(null);
                } else {
                    entry.done().completeExceptionally(failure);
                }
                if (!handoff.compareAndSet(REGISTERING, COMPLETED_INLINE)) {
                    drain();
                }
            });
            if (handoff.compareAndSet(REGISTERING, REGISTERED)) {
                return;
            }
        }
    }

    private D stateToWrite(Entry<D> entry) {
        if (!latestWins) {
            return entry.desired();
        }
        synchronized (lock) {
            Entry<D> newest = pending.peekLast();
            return newest != null ? newest.desired() : entry.desired();
        }
    }

    private record Entry<D>(D desired, CompletableFuture<Void> done) {
    }
}
