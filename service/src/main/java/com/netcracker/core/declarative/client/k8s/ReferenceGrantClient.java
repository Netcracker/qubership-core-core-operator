package com.netcracker.core.declarative.client.k8s;

import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrant;
import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrantBuilder;
import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrantFrom;
import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrantFromBuilder;
import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrantTo;
import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrantToBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.Resource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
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
 * <p>
 * Unlike other owned resources, a failed operation of this client is classified once as a whole (the read
 * included): a 4xx response other than 408, 409 and 429 is not retried ({@link NonRetryableK8sException}).
 * 409 is the optimistic-locking or already-exists conflict and is retried, which repeats the ownership check.
 */
@Slf4j
@ApplicationScoped
public class ReferenceGrantClient extends OwnedResourceClient<ReferenceGrant> {
    public static final String NAME = "composite-fallback-routes";

    static final String LABEL_NAME = "app.kubernetes.io/name";
    static final String LABEL_MANAGED_BY_OPERATOR = "app.kubernetes.io/managed-by-operator";
    static final String LABEL_PROCESSED_BY_OPERATOR = "app.kubernetes.io/processed-by-operator";
    /** Gateway API resources are processed by the mesh control plane; same value as the mesh-config chart uses. */
    static final String PROCESSED_BY = "istiod";

    /** Gateway API limit of {@code ReferenceGrant.spec.from}. */
    static final int MAX_FROM_NAMESPACES = 16;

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
    protected Resource<ReferenceGrant> named(String namespace, String name) {
        return client.resources(ReferenceGrant.class).inNamespace(namespace).withName(name);
    }

    @Override
    protected Resource<ReferenceGrant> resourceOf(String namespace, ReferenceGrant item) {
        return client.resources(ReferenceGrant.class).inNamespace(namespace).resource(item);
    }

    @Override
    protected boolean adoptUnlabeled() {
        return false;
    }

    public boolean shouldBeManagedByCoreOperator(String namespace) {
        return shouldBeManagedByCoreOperator(NAME, namespace);
    }

    /**
     * Makes the grant in {@code namespace} allow HTTPRoutes from exactly {@code fromNamespaces}.
     * When the set is empty the grant is removed, since {@code spec.from} must not be empty.
     *
     * @throws NonRetryableK8sException if there are more source namespaces than Gateway API allows (nothing is sent
     *                                  to Kubernetes then) or Kubernetes rejects the request with a non-retryable 4xx
     */
    public void apply(String namespace, Set<String> fromNamespaces) {
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(fromNamespaces, "fromNamespaces");

        if (fromNamespaces.isEmpty()) {
            remove(namespace);
            return;
        }
        if (fromNamespaces.size() > MAX_FROM_NAMESPACES) {
            String message = "Cannot update ReferenceGrant %s/%s: %d source namespaces exceed the Gateway API limit of %d; grant left unchanged."
                    .formatted(namespace, NAME, fromNamespaces.size(), MAX_FROM_NAMESPACES);
            log.error(message);
            throw new NonRetryableK8sException(message);
        }
        failFastOnClientError(() -> createOrUpdate(buildGrant(namespace, fromNamespaces), null));
    }

    /**
     * Removes the grant from {@code namespace} if it exists and is owned by core-operator.
     * The delete carries the observed {@code resourceVersion}, so a grant that was changed (for example relabeled
     * or replaced) after the ownership check is not deleted: Kubernetes answers 409 and the retry checks ownership again.
     * A grant that is already gone is not an error (fabric8 returns an empty result for a 404).
     */
    private void remove(String namespace) {
        Objects.requireNonNull(namespace, "namespace");
        failFastOnClientError(() -> {
            ReferenceGrant existing = get(NAME, namespace);
            if (existing == null) {
                log.debug("ReferenceGrant '{}' in namespace '{}' does not exist, nothing to delete", NAME, namespace);
                return;
            }
            if (!shouldBeManagedByCoreOperator(existing)) {
                log.info("ReferenceGrant '{}' in namespace '{}' is not managed by '{}'. Skipping delete.",
                        NAME, namespace, MANAGED_BY_CORE_OPERATOR);
                return;
            }
            named(namespace, NAME)
                    .lockResourceVersion(existing.getMetadata().getResourceVersion())
                    .delete();
        });
    }

    /**
     * An absent grant is created create-only: if someone creates it concurrently, Kubernetes answers 409 (already
     * exists) and the retry re-reads it and checks ownership, so an unlabeled grant is never adopted.
     * An owned grant is updated with {@code forceConflicts}: the {@code managed-by} label is what says it is ours,
     * and without forcing, updates would conflict with the field manager that created it.
     */
    @Override
    protected void write(String namespace, ReferenceGrant desired, boolean exists) {
        if (!exists) {
            resourceOf(namespace, desired).create();
            return;
        }
        resourceOf(namespace, desired)
                .fieldManager(MANAGED_BY_CORE_OPERATOR)
                .forceConflicts()
                .serverSideApply();
    }

    /**
     * Maps a 4xx response other than 408, 409 and 429 to {@link NonRetryableK8sException}. Everything else
     * (conflicts, throttling, 5xx, I/O errors) is rethrown unchanged and is expected to be retried.
     */
    private static void failFastOnClientError(Runnable operation) {
        try {
            operation.run();
        } catch (KubernetesClientException e) {
            int code = e.getCode();
            if (code >= 400 && code < 500 && code != 408 && code != 409 && code != 429) {
                throw new NonRetryableK8sException("Kubernetes API rejected the request with status " + code, e);
            }
            throw e;
        }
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
