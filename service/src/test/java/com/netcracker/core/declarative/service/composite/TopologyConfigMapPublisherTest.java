package com.netcracker.core.declarative.service.composite;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netcracker.core.declarative.client.k8s.ConfigMapClient;
import com.netcracker.core.declarative.resources.composite.Composite;
import com.netcracker.core.declarative.service.CloudProviderDetector;
import com.netcracker.core.declarative.service.CloudProviderResolver;
import com.netcracker.core.declarative.service.composite.model.CloudProvider;
import com.netcracker.core.declarative.service.composite.model.CompositeStructure;
import com.netcracker.core.declarative.service.composite.model.CompositeStructure.NamespaceRoles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.netcracker.core.declarative.service.composite.TopologyConfigMap.DATA_KEY;
import static com.netcracker.core.declarative.service.composite.TopologyConfigMap.NAME;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class TopologyConfigMapPublisherTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private static final String NAMESPACE = "baseline-ns";
    private ConfigMapClient configMapClient;
    private CloudProviderDetector cloudProviderDetector;

    @BeforeEach
    void setUp() {
        configMapClient = mock(ConfigMapClient.class);

        cloudProviderDetector = mock(CloudProviderDetector.class);
        when(cloudProviderDetector.getCloudProvider()).thenReturn(CloudProvider.ON_PREM);
    }

    private TopologyConfigMapPublisher newPublisher(Optional<String> cloudProvider) {
        CloudProviderResolver resolver = new CloudProviderResolver(cloudProvider, cloudProviderDetector);
        return new TopologyConfigMapPublisher(new K8sResourceWriter(), configMapClient, NAMESPACE, objectMapper, resolver);
    }

    @Test
    void stampsProviderAndSerializesStructure() throws JsonProcessingException {
        TopologyConfigMapPublisher publisher = newPublisher(Optional.of("EKS"));
        CompositeStructure structure = new CompositeStructure(
                new NamespaceRoles("ctrl", "origin", "peer"),
                List.of(new NamespaceRoles(null, "sat-origin", null)));
        Composite owner = mock(Composite.class);

        publisher.publish(structure, owner);

        JsonNode root = capturePayload(owner);
        assertEquals("EKS", root.get("cloudProvider").asText());
        assertEquals("origin", root.get("composite").get("baseline").get("origin").asText());
        assertEquals("sat-origin", root.get("composite").get("satellites").get(0).get("origin").asText());
    }

    @Test
    void nullStructureProducesProviderOnlyPayload() throws JsonProcessingException {
        TopologyConfigMapPublisher publisher = newPublisher(Optional.of("OnPrem"));
        Composite owner = mock(Composite.class);

        publisher.publish(null, owner);

        JsonNode root = capturePayload(owner);
        assertEquals("OnPrem", root.get("cloudProvider").asText());
        assertFalse(root.has("composite"));
    }

    @Test
    void cloudProviderFallsBackToDetector() throws JsonProcessingException {
        TopologyConfigMapPublisher publisher = newPublisher(Optional.empty());
        Composite owner = mock(Composite.class);

        publisher.publish(new CompositeStructure(new NamespaceRoles(null, "o", null), null), owner);

        assertEquals(CloudProvider.ON_PREM.getValue(), capturePayload(owner).get("cloudProvider").asText());
    }

    @Test
    void passesCompositeAsOwner() {
        TopologyConfigMapPublisher publisher = newPublisher(Optional.of("EKS"));
        Composite owner = mock(Composite.class);

        publisher.publish(new CompositeStructure(new NamespaceRoles(null, "o", null), null), owner);

        verify(configMapClient).createOrUpdate(eq(NAME), eq(NAMESPACE), any(), eq(owner));
    }

    @SuppressWarnings("unchecked")
    private JsonNode capturePayload(Composite owner) throws JsonProcessingException {
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(configMapClient).createOrUpdate(eq(NAME), eq(NAMESPACE), captor.capture(), eq(owner));
        String json = captor.getValue().get(DATA_KEY);
        assertNotNull(json);
        return objectMapper.readTree(json);
    }

    @Test
    void retryOfOlderSnapshotDoesNotRestoreOlderTopology() throws Exception {
        // the first write attempt fails and backs off; the cluster keeps what was written last
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Map<String, String>> stored = new AtomicReference<>();
        doAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                throw new RuntimeException("503 service unavailable");
            }
            stored.set(inv.getArgument(2));
            return null;
        }).when(configMapClient).createOrUpdate(eq(NAME), eq(NAMESPACE), any(), any());
        BackingOffWriter writer = new BackingOffWriter();
        CloudProviderResolver resolver = new CloudProviderResolver(Optional.of("OnPrem"), cloudProviderDetector);
        TopologyConfigMapPublisher publisher =
                new TopologyConfigMapPublisher(writer, configMapClient, NAMESPACE, objectMapper, resolver);
        Composite owner = mock(Composite.class);

        // snapshot A has satellites a and b; its write fails and is backing off
        CompletionStage<Void> first = publisher.publish(new CompositeStructure(
                new NamespaceRoles(null, "o", null),
                List.of(new NamespaceRoles(null, "a", null), new NamespaceRoles(null, "b", null))), owner);
        await().untilAsserted(() -> assertEquals(1, calls.get()));
        // snapshot B arrives meanwhile: satellite b is removed
        CompletionStage<Void> second = publisher.publish(new CompositeStructure(
                new NamespaceRoles(null, "o", null),
                List.of(new NamespaceRoles(null, "a", null))), owner);
        writer.retryGate.countDown();
        first.toCompletableFuture().get(10, TimeUnit.SECONDS);
        second.toCompletableFuture().get(10, TimeUnit.SECONDS);

        JsonNode satellites = objectMapper.readTree(stored.get().get(DATA_KEY)).get("composite").get("satellites");
        assertEquals(1, satellites.size());
        assertEquals("a", satellites.get(0).get("origin").asText());
    }

    @Test
    void everySnapshotIsWrittenWithItsOwnPayloadAndOwnerInOrder() {
        // the reconciler waits for ITS snapshot before updating Consul, so a later submission must not replace it
        HeldWriter writer = new HeldWriter();
        CloudProviderResolver resolver = new CloudProviderResolver(Optional.of("OnPrem"), cloudProviderDetector);
        TopologyConfigMapPublisher publisher =
                new TopologyConfigMapPublisher(writer, configMapClient, NAMESPACE, objectMapper, resolver);
        Composite crOwner = mock(Composite.class);
        Composite watchOwner = mock(Composite.class);

        CompletionStage<Void> crWrite = publisher.publish(new CompositeStructure(
                new NamespaceRoles(null, "after-update", null), null), crOwner);
        CompletionStage<Void> watchWrite = publisher.publish(new CompositeStructure(
                new NamespaceRoles(null, "before-update", null), null), watchOwner);
        writer.releaseNext();

        assertTrue(crWrite.toCompletableFuture().isDone());
        assertFalse(watchWrite.toCompletableFuture().isDone());
        writer.releaseAll();

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> data = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<io.fabric8.kubernetes.api.model.HasMetadata> owners =
                ArgumentCaptor.forClass(io.fabric8.kubernetes.api.model.HasMetadata.class);
        verify(configMapClient, times(2)).createOrUpdate(eq(NAME), eq(NAMESPACE), data.capture(), owners.capture());
        assertTrue(data.getAllValues().get(0).get(DATA_KEY).contains("after-update"));
        assertTrue(data.getAllValues().get(1).get(DATA_KEY).contains("before-update"));
        assertSame(crOwner, owners.getAllValues().get(0));
        assertSame(watchOwner, owners.getAllValues().get(1));
    }
}
