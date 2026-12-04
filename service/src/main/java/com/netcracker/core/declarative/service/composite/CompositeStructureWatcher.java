package com.netcracker.core.declarative.service.composite;

import com.netcracker.core.declarative.client.k8s.ConfigMapClient;
import com.netcracker.core.declarative.client.k8s.ReferenceGrantClient;
import com.netcracker.core.declarative.service.composite.consul.CompositeStructureUpdateEvent;
import com.netcracker.core.declarative.service.composite.consul.longpoll.ConsulLongPoller;
import com.netcracker.core.declarative.service.composite.consul.longpoll.LongPollSession;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * Watches Consul for composite structure changes using long-polling.
 * <p>
 * Periodically checks if the {@value TopologyConfigMap#NAME} ConfigMap or the baseline ReferenceGrant
 * is managed by core-operator. If either is managed, starts watching the Consul path {@code composite/{compositeId}/structure};
 * otherwise stops watching. This allows another operator to take over management of these resources when needed.
 * <p>
 * Structure updates are handled by {@link CompositeStructureChangeListener}.
 * <p>
 * The feature can be disabled via {@code cloud.composite.structure.sync.enabled=false}.
 * <p>
 * Call {@link #start(String)} to begin watching. This schedules periodic ownership checks.
 */
@ApplicationScoped
@Slf4j
public class CompositeStructureWatcher {
    private static final String COMPOSITE_STRUCTURE_KEY_TEMPLATE = "composite/%s/structure";

    private final ConsulLongPoller consulLongPoller;
    private final ConfigMapClient configMapClient;
    private final ReferenceGrantClient referenceGrantClient;
    private final ReferenceGrantPublisher referenceGrantPublisher;
    private final ScheduledExecutorService scheduler;
    private final String namespace;
    private final boolean featureEnabled;
    private final long checkIntervalMs;

    private LongPollSession longPollSession;
    private boolean started;

    @Inject
    public CompositeStructureWatcher(
            @ConfigProperty(name = "cloud.microservice.namespace") String namespace,
            @ConfigProperty(name = "cloud.composite.structure.sync.enabled", defaultValue = "true") boolean featureEnabled,
            @ConfigProperty(name = "cloud.composite.structure.sync.check-interval", defaultValue = "300000") long checkIntervalMs,
            ConsulLongPoller consulLongPoller,
            ConfigMapClient configMapClient,
            ReferenceGrantClient referenceGrantClient,
            ReferenceGrantPublisher referenceGrantPublisher) {
        this.consulLongPoller = consulLongPoller;
        this.configMapClient = configMapClient;
        this.referenceGrantClient = referenceGrantClient;
        this.referenceGrantPublisher = referenceGrantPublisher;
        this.namespace = namespace;
        this.featureEnabled = featureEnabled;
        this.checkIntervalMs = checkIntervalMs;
        this.scheduler = Executors.newSingleThreadScheduledExecutor();
    }

    /**
     * Starts the watcher and schedules periodic ownership checks.
     *
     * @param compositeId the composite ID to watch
     */
    public synchronized void start(String compositeId) {
        if (started) {
            log.debug("CompositeStructureWatcher already started, ignoring");
            return;
        }

        if (!featureEnabled) {
            log.info("Composite structure sync is disabled by configuration");
            return;
        }

        if (compositeId == null || compositeId.isBlank()) {
            log.warn("Cannot start CompositeStructureWatcher: compositeId is null or blank");
            return;
        }

        log.info("Starting CompositeStructureWatcher for compositeId={}", compositeId);
        started = true;

        scheduler.scheduleAtFixedRate(
                () -> ensureWatchState(compositeId),
                0,
                checkIntervalMs,
                TimeUnit.MILLISECONDS);
    }

    private void ensureWatchState(String compositeId) {
        try {
            // topology first: if it is ours the watch starts without touching the ReferenceGrant at all,
            // so a failing grant lookup (for example missing RBAC) can never block topology sync
            Optional<Boolean> manageTopology = check(TopologyConfigMap.NAME,
                    () -> configMapClient.shouldBeManagedByCoreOperator(TopologyConfigMap.NAME, namespace));
            if (manageTopology.orElse(false)) {
                startLongPoll(compositeId);
                return;
            }

            // an inactive grant (Core mesh, satellite) is simply not applicable, which is a confirmed "not managed"
            Optional<Boolean> manageReferenceGrant = check(ReferenceGrantClient.NAME,
                    () -> referenceGrantPublisher.isActive() && referenceGrantClient.shouldBeManagedByCoreOperator(namespace));
            log.debug("Should core-operator manage '{}': {}, '{}': {}", TopologyConfigMap.NAME,
                    manageTopology.map(String::valueOf).orElse("unknown"),
                    ReferenceGrantClient.NAME, manageReferenceGrant.map(String::valueOf).orElse("unknown"));
            if (manageReferenceGrant.orElse(false)) {
                startLongPoll(compositeId);
            } else if (manageTopology.isPresent() && manageReferenceGrant.isPresent()) {
                // stop only on confirmed non-ownership of everything that applies
                stopLongPoll();
            } else {
                // a failed check is not evidence that nothing is owned: keep the watch as it is
                log.warn("Ownership of '{}' or '{}' could not be determined, keeping the structure watch as is",
                        TopologyConfigMap.NAME, ReferenceGrantClient.NAME);
            }
        } catch (Exception ex) {
            log.error("Unexpected error in CompositeStructureWatcher", ex);
        }
    }

    /**
     * @return the result of the ownership check, or empty if the check itself failed
     */
    private Optional<Boolean> check(String resource, BooleanSupplier ownershipCheck) {
        try {
            return Optional.of(ownershipCheck.getAsBoolean());
        } catch (Exception ex) {
            log.error("Failed to check whether core-operator manages '{}'", resource, ex);
            return Optional.empty();
        }
    }

    private void startLongPoll(String compositeId) {
        if (isLongPollRunning()) {
            return;
        }
        String compositeStructureKey = COMPOSITE_STRUCTURE_KEY_TEMPLATE.formatted(compositeId);
        log.info("Starting Consul long-poll for key '{}'", compositeStructureKey);
        longPollSession = consulLongPoller.startWatch(compositeStructureKey, CompositeStructureUpdateEvent::new);
    }

    private void stopLongPoll() {
        if (isLongPollRunning()) {
            log.info("Stopping Consul long-poll for '{}'", TopologyConfigMap.NAME);
            longPollSession.cancel();
            longPollSession = null;
        }
    }

    private boolean isLongPollRunning() {
        return longPollSession != null && !longPollSession.isCancelled();
    }

    /**
     * Gracefully shuts down the watcher on pod termination.
     * Stops Consul polling and shuts down the executor service.
     */
    @PreDestroy
    public void shutdown() {
        log.info("Shutting down CompositeStructureWatcher");
        stopLongPoll();
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("Scheduler did not terminate in time, forcing shutdown");
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            log.warn("Interrupted while waiting for scheduler shutdown", e);
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
