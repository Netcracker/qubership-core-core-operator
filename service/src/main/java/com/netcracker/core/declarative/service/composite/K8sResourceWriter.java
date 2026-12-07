package com.netcracker.core.declarative.service.composite;

import com.netcracker.core.declarative.client.k8s.NonRetryableK8sException;
import io.smallrye.faulttolerance.api.ExponentialBackoff;
import jakarta.enterprise.context.ApplicationScoped;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.faulttolerance.Asynchronous;
import org.eclipse.microprofile.faulttolerance.Retry;

import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Asynchronously runs Kubernetes write operations with retry support.
 * <p>
 * Uses exponential backoff (3s -> 6s -> 12s -> 24s -> 30s max) for retries
 * on failure, up to 10 retries after the first attempt (within 5 minutes). A {@link NonRetryableK8sException} (4xx other than 408/409/429)
 * aborts retrying immediately.
 */
@ApplicationScoped
@Slf4j
public class K8sResourceWriter {

    @Asynchronous
    @Retry(maxRetries = 10, delay = 3000, maxDuration = 5, durationUnit = ChronoUnit.MINUTES,
            abortOn = NonRetryableK8sException.class)
    @ExponentialBackoff(maxDelay = 30, maxDelayUnit = ChronoUnit.SECONDS)
    public CompletionStage<Void> submit(String description, Runnable operation) {
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(operation, "operation");

        try {
            operation.run();
            log.debug("Successfully updated {}", description);
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException ex) {
            log.warn("Failed to update {}", description, ex);
            throw ex;
        }
    }
}
