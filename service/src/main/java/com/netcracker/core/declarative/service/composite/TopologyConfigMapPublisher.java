package com.netcracker.core.declarative.service.composite;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.netcracker.core.declarative.client.k8s.ConfigMapClient;
import com.netcracker.core.declarative.resources.composite.Composite;
import com.netcracker.core.declarative.service.CloudProviderResolver;
import com.netcracker.core.declarative.service.composite.model.CompositeStructure;
import com.netcracker.core.declarative.service.composite.model.CompositeStructureConfigMapPayload;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Map;
import java.util.concurrent.CompletionStage;

import static com.netcracker.core.declarative.service.composite.TopologyConfigMap.DATA_KEY;
import static com.netcracker.core.declarative.service.composite.TopologyConfigMap.NAME;

/**
 * Writes the {@value TopologyConfigMap#NAME} ConfigMap from a {@link CompositeStructure}.
 * <p>
 * Stamps the resolved cloud provider onto the structure, serializes the payload, and persists it
 * via an in-order {@link SerialWriteQueue}: writes are serialized, so a retrying older write can never put an older
 * topology back, and every caller's future completes when its own snapshot was written.
 */
@ApplicationScoped
@Slf4j
public class TopologyConfigMapPublisher {

    private final ConfigMapClient configMapClient;
    private final String namespace;
    private final SerialWriteQueue<Snapshot> writes;
    private final ObjectMapper objectMapper;
    private final CloudProviderResolver cloudProviderResolver;

    @Inject
    public TopologyConfigMapPublisher(K8sResourceWriter writer,
                                      ConfigMapClient configMapClient,
                                      @ConfigProperty(name = "cloud.microservice.namespace") String namespace,
                                      ObjectMapper objectMapper,
                                      CloudProviderResolver cloudProviderResolver) {
        this.configMapClient = configMapClient;
        this.namespace = namespace;
        this.objectMapper = objectMapper;
        this.cloudProviderResolver = cloudProviderResolver;
        this.writes = SerialWriteQueue.inOrder(writer, "ConfigMap '" + NAME + "'", this::write);
    }

    /**
     * Stamps the cloud provider onto {@code structure}, serializes it, and writes it to the
     * {@value TopologyConfigMap#NAME} ConfigMap owned by {@code owner}.
     *
     * @param structure the composite structure (may be {@code null} when there is no topology)
     * @param owner     the Composite CR set as owner of the ConfigMap
     * @return a future that completes when the ConfigMap is written, or fails after all retries
     * @throws RuntimeException if the payload cannot be serialized
     */
    public CompletionStage<Void> publish(CompositeStructure structure, Composite owner) {
        CompositeStructureConfigMapPayload payload =
                new CompositeStructureConfigMapPayload(cloudProviderResolver.get().getValue(), structure);
        log.info("Publishing '{}' ConfigMap: {}", NAME, payload);

        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new RuntimeException("Failed to serialize topology payload for ConfigMap '" + NAME + "'", e);
        }

        Map<String, String> data = Map.of(DATA_KEY, json);
        return writes.submit(new Snapshot(data, owner))
                .thenRun(() -> log.info("Successfully published ConfigMap '{}'", NAME));
    }

    private void write(Snapshot snapshot) {
        configMapClient.createOrUpdate(NAME, namespace, snapshot.data(), snapshot.owner());
    }

    /** Desired content of the ConfigMap and the Composite CR that owns it. */
    private record Snapshot(Map<String, String> data, Composite owner) {
    }
}
