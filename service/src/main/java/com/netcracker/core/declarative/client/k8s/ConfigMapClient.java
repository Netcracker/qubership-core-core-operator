package com.netcracker.core.declarative.client.k8s;

import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.Resource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Map;
import java.util.Objects;

/**
 * Client for managing ConfigMaps owned by core-operator via server-side apply.
 * Respects ownership: skips updates for ConfigMaps managed by other controllers
 * (determined by {@code app.kubernetes.io/managed-by} label). See {@link OwnedResourceClient}.
 */
@ApplicationScoped
public class ConfigMapClient extends OwnedResourceClient<ConfigMap> {

    private final KubernetesClient client;

    @Inject
    public ConfigMapClient(KubernetesClient client) {
        this.client = client;
    }

    @Override
    protected Resource<ConfigMap> named(String namespace, String name) {
        return client.configMaps().inNamespace(namespace).withName(name);
    }

    @Override
    protected Resource<ConfigMap> resourceOf(String namespace, ConfigMap item) {
        return client.configMaps().inNamespace(namespace).resource(item);
    }

    /**
     * Creates or updates a ConfigMap if it is managed by core-operator (or does not exist yet).
     * Merges existing labels with core-operator ownership labels.
     */
    public void createOrUpdate(String name,
                               String namespace,
                               Map<String, String> data) {
        createOrUpdate(name, namespace, data, null);
    }

    /**
     * Creates or updates a ConfigMap if it is managed by core-operator (or does not exist yet).
     * Merges existing labels with core-operator ownership labels.
     */
    public void createOrUpdate(String name,
                               String namespace,
                               Map<String, String> data,
                               HasMetadata owner) {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(namespace, "namespace");
        Objects.requireNonNull(data, "data");

        ConfigMap configMap = new ConfigMapBuilder()
                .withNewMetadata()
                .withName(name)
                .withNamespace(namespace)
                .endMetadata()
                .withData(data)
                .build();

        createOrUpdate(configMap, owner);
    }
}
