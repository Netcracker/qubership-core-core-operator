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
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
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
 */
@ApplicationScoped
@Slf4j
public class ReferenceGrantPublisher {
    static final String ISTIO = "Istio";

    private final K8sResourceWriter writer;
    private final ReferenceGrantClient referenceGrantClient;
    private final CompositeCRHolder compositeCRHolder;
    private final String meshType;
    private final String namespace;

    @Inject
    public ReferenceGrantPublisher(K8sResourceWriter writer,
                                   ReferenceGrantClient referenceGrantClient,
                                   CompositeCRHolder compositeCRHolder,
                                   @ConfigProperty(name = "service.mesh.type", defaultValue = "Core") String meshType,
                                   @ConfigProperty(name = "cloud.microservice.namespace") String namespace) {
        this.writer = writer;
        this.referenceGrantClient = referenceGrantClient;
        this.compositeCRHolder = compositeCRHolder;
        this.meshType = meshType;
        this.namespace = namespace;
    }

    /**
     * @return {@code true} if the ReferenceGrant must be managed: Istio mesh and this is the baseline namespace
     */
    public boolean isActive() {
        if (!ISTIO.equalsIgnoreCase(meshType)) {
            return false;
        }
        Composite composite = compositeCRHolder.get();
        return composite != null && BaseCompositeReconciler.fromResource(composite).isBaseline();
    }

    /**
     * Writes the ReferenceGrant for the satellites of {@code structure} if this namespace is the one that
     * holds it, otherwise removes an owned grant from this namespace. Does nothing when inactive.
     *
     * @return a future that completes when the grant is written or removed, or fails after all retries
     */
    public CompletionStage<Void> publish(CompositeStructure structure) {
        if (!isActive()) {
            return CompletableFuture.completedFuture(null);
        }
        String grantNamespace = resolveGrantNamespace(structure);
        if (!namespace.equals(grantNamespace)) {
            log.info("ReferenceGrant '{}' belongs to namespace '{}', removing it from '{}' if owned",
                    ReferenceGrantClient.NAME, grantNamespace, namespace);
            return writer.submit("removal of ReferenceGrant '" + ReferenceGrantClient.NAME + "'",
                    () -> referenceGrantClient.remove(namespace));
        }
        Set<String> fromNamespaces = satelliteNamespaces(structure);
        log.info("Publishing ReferenceGrant '{}' for satellite namespaces: {}", ReferenceGrantClient.NAME, fromNamespaces);
        return writer.submit("ReferenceGrant '" + ReferenceGrantClient.NAME + "'",
                () -> referenceGrantClient.apply(namespace, fromNamespaces));
    }

    /**
     * Baseline controller namespace if present, otherwise baseline origin namespace. Taken from the baseline of
     * {@code structure}, falling back to the Composite CR of this (baseline) namespace.
     */
    private String resolveGrantNamespace(CompositeStructure structure) {
        CompositeStructure.NamespaceRoles baseline = structure == null ? null : structure.baseline();
        if (baseline != null) {
            if (isNotBlank(baseline.controller())) {
                return baseline.controller();
            }
            if (isNotBlank(baseline.origin())) {
                return baseline.origin();
            }
        }
        CompositeSpec spec = BaseCompositeReconciler.fromResource(compositeCRHolder.get());
        return isNotBlank(spec.getControllerNamespace()) ? spec.getControllerNamespace() : spec.getOriginNamespace();
    }

    private static boolean isNotBlank(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Origin and peer namespaces of all satellites; controller namespaces are not included.
     */
    static Set<String> satelliteNamespaces(CompositeStructure structure) {
        List<CompositeStructure.NamespaceRoles> satellites =
                structure == null || structure.satellites() == null ? Collections.emptyList() : structure.satellites();
        Set<String> result = new TreeSet<>();
        for (CompositeStructure.NamespaceRoles satellite : satellites) {
            if (satellite == null) {
                continue;
            }
            if (satellite.origin() != null && !satellite.origin().isBlank()) {
                result.add(satellite.origin());
            }
            if (satellite.peer() != null && !satellite.peer().isBlank()) {
                result.add(satellite.peer());
            }
        }
        return result;
    }
}
