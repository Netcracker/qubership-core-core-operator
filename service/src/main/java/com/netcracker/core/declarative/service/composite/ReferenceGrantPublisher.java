package com.netcracker.core.declarative.service.composite;

import com.netcracker.core.declarative.client.k8s.ReferenceGrantClient;
import com.netcracker.core.declarative.client.reconciler.BaseCompositeReconciler;
import com.netcracker.core.declarative.resources.composite.Composite;
import com.netcracker.core.declarative.service.CompositeCRHolder;
import com.netcracker.core.declarative.service.CompositeSpec;
import com.netcracker.core.declarative.service.composite.model.CompositeStructure;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Keeps the Gateway API {@code ReferenceGrant} in the baseline in sync with the composite structure:
 * it allows HTTPRoutes from the origin and peer namespaces of every satellite.
 * <p>
 * The grant lives in exactly one baseline namespace: the baseline controller namespace if there is one,
 * otherwise the baseline origin namespace. Every other baseline namespace (origin or peer of a blue-green
 * baseline) removes its own grant, if it owns one; this also cleans up the origin when a controller appears.
 * <p>
 * Active only for Istio service mesh and only when this namespace is a baseline namespace.
 * <p>
 * Writes go through a latest-wins {@link SerialWriteQueue}: one write in flight, at most one pending, and every attempt
 * applies the newest state, so a write that is backing off can never restore an older allowlist or delete a newer grant.
 */
@ApplicationScoped
@Slf4j
public class ReferenceGrantPublisher {
    static final String ISTIO = "Istio";

    private final ReferenceGrantClient referenceGrantClient;
    private final CompositeCRHolder compositeCRHolder;
    private final String meshType;
    private final String namespace;
    private final SerialWriteQueue<Set<String>> writes;

    @Inject
    public ReferenceGrantPublisher(K8sResourceWriter writer,
                                   ReferenceGrantClient referenceGrantClient,
                                   CompositeCRHolder compositeCRHolder,
                                   @ConfigProperty(name = "service.mesh.type", defaultValue = "Core") String meshType,
                                   @ConfigProperty(name = "cloud.microservice.namespace") String namespace) {
        this.referenceGrantClient = referenceGrantClient;
        this.compositeCRHolder = compositeCRHolder;
        this.meshType = meshType;
        this.namespace = namespace;
        this.writes = SerialWriteQueue.latestWins(writer, "ReferenceGrant '" + ReferenceGrantClient.NAME + "'",
                fromNamespaces -> referenceGrantClient.apply(namespace, fromNamespaces));
    }

    /**
     * @return {@code true} if the ReferenceGrant must be managed: Istio mesh and the current Composite CR is a baseline
     */
    public boolean isActive() {
        if (!isIstio()) {
            return false;
        }
        Composite composite = compositeCRHolder.get();
        return composite != null && BaseCompositeReconciler.fromResource(composite).isBaseline();
    }

    /**
     * Records the desired state for {@code structure} and schedules a write: the grant for the satellites if this
     * namespace is the one that holds it, otherwise the removal of an owned grant from this namespace.
     * Does nothing when inactive.
     *
     * @param composite the Composite CR of this namespace; the same snapshot the topology ConfigMap is published with
     * @return a future that completes when this write (or a later one that superseded it) is done, or fails after all retries
     */
    public CompletionStage<Void> publish(CompositeStructure structure, Composite composite) {
        if (!isIstio()) {
            return CompletableFuture.completedFuture(null);
        }
        CompositeSpec spec = BaseCompositeReconciler.fromResource(composite);
        if (!spec.isBaseline()) {
            return CompletableFuture.completedFuture(null);
        }

        // a namespace that does not hold the grant allows nobody, which removes an owned grant
        Set<String> fromNamespaces = namespace.equals(resolveGrantNamespace(structure, spec))
                ? satelliteNamespaces(structure)
                : Set.of();
        log.info("Publishing ReferenceGrant '{}' for source namespaces: {}", ReferenceGrantClient.NAME, fromNamespaces);

        return writes.submit(fromNamespaces);
    }

    private boolean isIstio() {
        return ISTIO.equalsIgnoreCase(meshType);
    }

    /**
     * Baseline controller namespace if present, otherwise baseline origin namespace. Taken from the baseline of
     * {@code structure}, falling back to the Composite CR of this (baseline) namespace.
     */
    private static String resolveGrantNamespace(CompositeStructure structure, CompositeSpec spec) {
        CompositeStructure.NamespaceRoles baseline = structure == null ? null : structure.baseline();
        if (baseline != null) {
            if (isNotBlank(baseline.controller())) {
                return baseline.controller();
            }
            if (isNotBlank(baseline.origin())) {
                return baseline.origin();
            }
        }
        return isNotBlank(spec.getControllerNamespace()) ? spec.getControllerNamespace() : spec.getOriginNamespace();
    }

    /**
     * Origin and peer namespaces of all satellites; controller namespaces are not included.
     * The grant client keeps the result ordered.
     */
    static Set<String> satelliteNamespaces(CompositeStructure structure) {
        List<CompositeStructure.NamespaceRoles> satellites =
                structure == null || structure.satellites() == null ? Collections.emptyList() : structure.satellites();
        Set<String> result = new HashSet<>();
        for (CompositeStructure.NamespaceRoles satellite : satellites) {
            if (satellite == null) {
                continue;
            }
            if (isNotBlank(satellite.origin())) {
                result.add(satellite.origin());
            }
            if (isNotBlank(satellite.peer())) {
                result.add(satellite.peer());
            }
        }
        return result;
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.isBlank();
    }
}
