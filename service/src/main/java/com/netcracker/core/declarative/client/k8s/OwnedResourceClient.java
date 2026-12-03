package com.netcracker.core.declarative.client.k8s;

import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Base client for Kubernetes resources owned by core-operator and written via server-side apply.
 * <p>
 * Ownership is determined by the {@code app.kubernetes.io/managed-by} label: a resource is owned by
 * core-operator when it does not exist or the label equals {@code core-operator}. A resource without the
 * label is owned too unless {@link #adoptUnlabeled()} says otherwise.
 * Every write re-reads the resource, re-checks ownership and sends the read {@code resourceVersion}
 * (optimistic locking): if another writer changes the resource in between, Kubernetes answers 409
 * and the caller's retry re-reads the fresh state and re-checks ownership.
 */
@Slf4j
public abstract class OwnedResourceClient<T extends HasMetadata> {
    public static final String LABEL_PART_OF = "app.kubernetes.io/part-of";
    public static final String LABEL_MANAGED_BY = "app.kubernetes.io/managed-by";
    public static final String MANAGED_BY_CORE_OPERATOR = "core-operator";
    public static final String PART_OF_CLOUD_CORE = "Cloud-Core";

    /**
     * @return namespaced operation for the managed kind
     */
    protected abstract NonNamespaceOperation<T, ?, Resource<T>> operation(String namespace);

    /**
     * Whether an existing resource without the {@code managed-by} label is taken over by core-operator.
     * Resources that must never be taken over from their creator return {@code false}.
     */
    protected boolean adoptUnlabeled() {
        return true;
    }

    /**
     * Creates or updates {@code desired} if it is owned by core-operator. Existing labels are kept
     * and merged with the labels of {@code desired} and the core-operator ownership labels.
     *
     * @param desired resource to apply; name and namespace are taken from its metadata
     * @param owner   optional controller owner reference
     */
    public void createOrUpdate(T desired, HasMetadata owner) {
        Objects.requireNonNull(desired, "desired");
        ObjectMeta meta = Objects.requireNonNull(desired.getMetadata(), "desired.metadata");
        String name = Objects.requireNonNull(meta.getName(), "name");
        String namespace = Objects.requireNonNull(meta.getNamespace(), "namespace");

        log.debug("Start creating or updating {} '{}' in namespace '{}'", desired.getKind(), name, namespace);

        T existing = get(name, namespace);
        if (!shouldBeManagedByCoreOperator(existing)) {
            log.info("{} '{}' in namespace '{}' is not managed by '{}'. Skipping update.",
                    desired.getKind(), name, namespace, MANAGED_BY_CORE_OPERATOR);
            return;
        }

        meta.setLabels(resolveLabels(existing, meta.getLabels()));
        // Include resourceVersion for optimistic locking: if another writer changes the resource between
        // our ownership check and the apply, Kubernetes rejects with 409, the caller retries,
        // re-reads the fresh state and re-checks the label before proceeding.
        meta.setResourceVersion(existing != null ? existing.getMetadata().getResourceVersion() : null);
        if (owner != null) {
            meta.setOwnerReferences(List.of(controllerReference(owner)));
        }

        execute(() -> {
            operation(namespace)
                    .resource(desired)
                    .fieldManager(MANAGED_BY_CORE_OPERATOR)
                    .serverSideApply();
        });
    }

    /**
     * Deletes the resource if it exists and is owned by core-operator.
     */
    public void deleteIfOwned(String name, String namespace) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(namespace, "namespace");

        T existing = get(name, namespace);
        if (existing == null) {
            log.debug("Resource '{}' in namespace '{}' does not exist, nothing to delete", name, namespace);
            return;
        }
        if (!shouldBeManagedByCoreOperator(existing)) {
            log.info("{} '{}' in namespace '{}' is not managed by '{}'. Skipping delete.",
                    existing.getKind(), name, namespace, MANAGED_BY_CORE_OPERATOR);
            return;
        }
        execute(() -> operation(namespace).withName(name).delete());
    }

    /**
     * Returns {@code true} if the resource does not exist, is explicitly managed by core-operator,
     * or has no {@code managed-by} label and {@link #adoptUnlabeled()} is {@code true}.
     */
    public boolean shouldBeManagedByCoreOperator(String name, String namespace) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(namespace, "namespace");
        return shouldBeManagedByCoreOperator(get(name, namespace));
    }

    boolean shouldBeManagedByCoreOperator(T existing) {
        if (existing == null) {
            return true;
        }
        return Optional.of(existing)
                .map(HasMetadata::getMetadata)
                .map(ObjectMeta::getLabels)
                .map(labels -> labels.get(LABEL_MANAGED_BY))
                .map(MANAGED_BY_CORE_OPERATOR::equals)
                .orElseGet(this::adoptUnlabeled);
    }

    private T get(String name, String namespace) {
        return operation(namespace).withName(name).get();
    }

    private Map<String, String> resolveLabels(T existing, Map<String, String> desiredLabels) {
        Map<String, String> merged = new HashMap<>();
        if (existing != null
                && existing.getMetadata() != null
                && existing.getMetadata().getLabels() != null) {
            merged.putAll(existing.getMetadata().getLabels());
        }
        if (desiredLabels != null) {
            merged.putAll(desiredLabels);
        }
        merged.put(LABEL_PART_OF, PART_OF_CLOUD_CORE);
        merged.put(LABEL_MANAGED_BY, MANAGED_BY_CORE_OPERATOR);
        return merged;
    }

    private static OwnerReference controllerReference(HasMetadata owner) {
        return new OwnerReferenceBuilder()
                .withApiVersion(owner.getApiVersion())
                .withKind(owner.getKind())
                .withName(owner.getMetadata().getName())
                .withUid(owner.getMetadata().getUid())
                .withController(true)
                .withBlockOwnerDeletion(false)
                .build();
    }

    /**
     * Runs a Kubernetes call. A 4xx response (except 408, 409, 429) is mapped to
     * {@link NonRetryableK8sException}; 409 is the optimistic-locking conflict and 5xx / IO failures
     * are transient, so those are rethrown unchanged and are expected to be retried by the caller.
     */
    private static void execute(Runnable call) {
        try {
            call.run();
        } catch (KubernetesClientException e) {
            int code = e.getCode();
            if (code >= 400 && code < 500 && code != 408 && code != 409 && code != 429) {
                throw new NonRetryableK8sException("Kubernetes API rejected the request with status " + code, e);
            }
            throw e;
        }
    }
}
