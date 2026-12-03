package com.netcracker.core.declarative.client.k8s;

import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrant;
import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrantBuilder;
import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrantFrom;
import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrantFromBuilder;
import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrantTo;
import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrantToBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * Manages the Gateway API {@code ReferenceGrant} that lets fallback HTTPRoutes of satellite namespaces
 * reference the baseline gateway Services. Ownership rules are those of {@link OwnedResourceClient},
 * except that a grant without the {@code managed-by} label was created by someone else and is never taken over.
 */
@ApplicationScoped
public class ReferenceGrantClient extends OwnedResourceClient<ReferenceGrant> {
    public static final String NAME = "composite-fallback-routes";

    static final String LABEL_NAME = "app.kubernetes.io/name";
    static final String LABEL_MANAGED_BY_OPERATOR = "app.kubernetes.io/managed-by-operator";
    static final String LABEL_PROCESSED_BY_OPERATOR = "app.kubernetes.io/processed-by-operator";
    /** Gateway API resources are processed by the mesh control plane; same value as the mesh-config chart uses. */
    static final String PROCESSED_BY = "istiod";

    static final String GATEWAY_API_GROUP = "gateway.networking.k8s.io";
    static final List<String> TARGET_SERVICES =
            List.of("public-gateway-service", "private-gateway-service", "internal-fallback-gateway-istio");

    private final KubernetesClient client;
    private final String microserviceName;

    @Inject
    public ReferenceGrantClient(KubernetesClient client,
                                @ConfigProperty(name = "cloud.microservice.name") String microserviceName) {
        this.client = client;
        this.microserviceName = microserviceName;
    }

    @Override
    protected NonNamespaceOperation<ReferenceGrant, ?, Resource<ReferenceGrant>> operation(String namespace) {
        return client.resources(ReferenceGrant.class).inNamespace(namespace);
    }

    @Override
    protected boolean adoptUnlabeled() {
        return false;
    }

    public boolean shouldBeManagedByCoreOperator(String namespace) {
        return shouldBeManagedByCoreOperator(NAME, namespace);
    }

    /**
     * Removes the grant from {@code namespace} if it exists and is owned by core-operator.
     */
    public void remove(String namespace) {
        deleteIfOwned(NAME, Objects.requireNonNull(namespace, "namespace"));
    }

    /**
     * Makes the grant in {@code namespace} allow HTTPRoutes from exactly {@code fromNamespaces}.
     * When the set is empty the grant is removed, since {@code spec.from} must not be empty.
     */
    public void apply(String namespace, Set<String> fromNamespaces) {
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(fromNamespaces, "fromNamespaces");

        if (fromNamespaces.isEmpty()) {
            deleteIfOwned(NAME, namespace);
            return;
        }
        createOrUpdate(buildGrant(namespace, fromNamespaces), null);
    }

    ReferenceGrant buildGrant(String namespace, Set<String> fromNamespaces) {
        List<ReferenceGrantFrom> from = new TreeSet<>(fromNamespaces).stream()
                .map(ns -> new ReferenceGrantFromBuilder()
                        .withGroup(GATEWAY_API_GROUP)
                        .withKind("HTTPRoute")
                        .withNamespace(ns)
                        .build())
                .toList();
        List<ReferenceGrantTo> to = TARGET_SERVICES.stream()
                .map(service -> new ReferenceGrantToBuilder()
                        .withGroup("")
                        .withKind("Service")
                        .withName(service)
                        .build())
                .toList();

        Map<String, String> labels = new HashMap<>();
        labels.put(LABEL_NAME, microserviceName);
        labels.put(LABEL_MANAGED_BY_OPERATOR, MANAGED_BY_CORE_OPERATOR);
        labels.put(LABEL_PROCESSED_BY_OPERATOR, PROCESSED_BY);

        return new ReferenceGrantBuilder()
                .withNewMetadata()
                .withName(NAME)
                .withNamespace(namespace)
                .withLabels(labels)
                .endMetadata()
                .withNewSpec()
                .withFrom(from)
                .withTo(to)
                .endSpec()
                .build();
    }
}
