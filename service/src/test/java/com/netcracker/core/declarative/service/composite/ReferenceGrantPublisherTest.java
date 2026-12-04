package com.netcracker.core.declarative.service.composite;

import com.netcracker.core.declarative.client.k8s.ReferenceGrantClient;
import com.netcracker.core.declarative.resources.composite.Composite;
import com.netcracker.core.declarative.service.CompositeCRHolder;
import com.netcracker.core.declarative.service.composite.model.CompositeStructure;
import com.netcracker.core.declarative.service.composite.model.CompositeStructure.NamespaceRoles;
import io.fabric8.kubernetes.api.model.runtime.RawExtension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class ReferenceGrantPublisherTest {

    private static final String NAMESPACE = "baseline-ns";
    private static final Map<String, Object> BASELINE_SPEC = Map.of("originNamespace", NAMESPACE);
    private static final Map<String, Object> SATELLITE_SPEC =
            Map.of("originNamespace", "sat", "baseline", Map.of("originNamespace", NAMESPACE));

    private ReferenceGrantClient referenceGrantClient;
    private CompositeCRHolder holder;

    @BeforeEach
    void setUp() {
        referenceGrantClient = mock(ReferenceGrantClient.class);
        holder = new CompositeCRHolder();
    }

    private ReferenceGrantPublisher publisher(String meshType) {
        return publisher(meshType, new K8sResourceWriter());
    }

    private ReferenceGrantPublisher publisher(String meshType, K8sResourceWriter writer) {
        return new ReferenceGrantPublisher(writer, referenceGrantClient, holder, meshType, NAMESPACE);
    }

    private static Composite composite(Map<String, Object> spec) {
        Composite composite = new Composite();
        composite.setSpec(new RawExtension(spec));
        return composite;
    }

    private static CompositeStructure structure(NamespaceRoles baseline, NamespaceRoles... satellites) {
        return new CompositeStructure(baseline, List.of(satellites));
    }

    // === activation ===

    @Test
    void activeForIstioBaseline() {
        holder.set(composite(BASELINE_SPEC));

        assertThat(publisher("Istio").isActive()).isTrue();
        assertThat(publisher("istio").isActive()).isTrue();
    }

    @Test
    void inactiveForCoreMesh() {
        holder.set(composite(BASELINE_SPEC));

        assertThat(publisher("Core").isActive()).isFalse();
    }

    @Test
    void inactiveForSatellite() {
        holder.set(composite(SATELLITE_SPEC));

        assertThat(publisher("Istio").isActive()).isFalse();
    }

    @Test
    void inactiveWhenCompositeNotYetReconciled() {
        assertThat(publisher("Istio").isActive()).isFalse();
    }

    // === what is published ===

    @Test
    void publishAppliesOriginAndPeerOfSatellitesOnly() {
        Composite composite = composite(BASELINE_SPEC);

        publisher("Istio").publish(structure(new NamespaceRoles(null, NAMESPACE, null),
                new NamespaceRoles("sat-ctrl", "sat-origin", "sat-peer"),
                new NamespaceRoles(null, "sat2", null)), composite);

        verify(referenceGrantClient).apply(NAMESPACE, Set.of("sat-origin", "sat-peer", "sat2"));
    }

    @Test
    void publishWithoutSatellitesAppliesEmptySet() {
        Composite composite = composite(BASELINE_SPEC);

        publisher("Istio").publish(new CompositeStructure(new NamespaceRoles(null, NAMESPACE, null), null), composite);
        publisher("Istio").publish(null, composite);

        verify(referenceGrantClient, times(2)).apply(NAMESPACE, Set.of());
    }

    @Test
    void controllerNamespaceHoldsTheGrantWhenPresent() {
        Composite composite = composite(Map.of("originNamespace", "o", "controllerNamespace", NAMESPACE, "peerNamespace", "p"));

        publisher("Istio").publish(structure(new NamespaceRoles(NAMESPACE, "o", "p"),
                new NamespaceRoles(null, "sat", null)), composite);

        verify(referenceGrantClient).apply(NAMESPACE, Set.of("sat"));
    }

    @Test
    void originRemovesItsGrantWhenControllerAppears() {
        publisher("Istio").publish(structure(new NamespaceRoles("ctrl", NAMESPACE, "p"),
                new NamespaceRoles(null, "sat", null)), composite(BASELINE_SPEC));

        verify(referenceGrantClient).apply(NAMESPACE, Set.of());
        verify(referenceGrantClient, never()).apply(eq(NAMESPACE), eq(Set.of("sat")));
    }

    @Test
    void peerRemovesItsGrant() {
        publisher("Istio").publish(structure(new NamespaceRoles("ctrl", "o", NAMESPACE),
                new NamespaceRoles(null, "sat", null)), composite(BASELINE_SPEC));

        verify(referenceGrantClient).apply(NAMESPACE, Set.of());
    }

    @Test
    void fallsBackToCompositeCrWhenStructureHasNoBaseline() {
        Composite composite = composite(Map.of("originNamespace", "o", "controllerNamespace", "ctrl", "peerNamespace", "p"));

        publisher("Istio").publish(new CompositeStructure(null, List.of(new NamespaceRoles(null, "sat", null))), composite);

        verify(referenceGrantClient).apply(NAMESPACE, Set.of());
    }

    @Test
    void publishDoesNothingWhenCoreMesh() {
        publisher("Core").publish(structure(null, new NamespaceRoles(null, "sat", null)), composite(BASELINE_SPEC));

        verify(referenceGrantClient, never()).apply(any(), any());
    }

    @Test
    void publishDoesNothingForSatellite() {
        publisher("Istio").publish(structure(null, new NamespaceRoles(null, "sat", null)), composite(SATELLITE_SPEC));

        verify(referenceGrantClient, never()).apply(any(), any());
    }

    // === ordering: an older, retrying write must never overwrite a newer decision ===

    /** Fake cluster: the content of the grant (empty = no grant); the first call fails. */
    private AtomicReference<Set<String>> fakeCluster(AtomicInteger calls) {
        AtomicReference<Set<String>> grant = new AtomicReference<>(Set.of());
        doAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                throw new RuntimeException("503 service unavailable");
            }
            grant.set(inv.getArgument(1));
            return null;
        }).when(referenceGrantClient).apply(eq(NAMESPACE), any());
        return grant;
    }

    @Test
    void retryOfOlderSnapshotDoesNotRestoreRevokedSatellite() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Set<String>> grant = fakeCluster(calls);
        BackingOffWriter writer = new BackingOffWriter();
        ReferenceGrantPublisher publisher = publisher("Istio", writer);
        Composite composite = composite(BASELINE_SPEC);
        NamespaceRoles baseline = new NamespaceRoles(null, NAMESPACE, null);

        // snapshot A (satellites a, b): the write fails and is backing off
        CompletionStage<Void> first = publisher.publish(structure(baseline, new NamespaceRoles(null, "a", null), new NamespaceRoles(null, "b", null)), composite);
        await().untilAsserted(() -> assertThat(calls).hasValue(1));
        // snapshot B arrives meanwhile: satellite b is removed
        CompletionStage<Void> second = publisher.publish(structure(baseline, new NamespaceRoles(null, "a", null)), composite);
        writer.retryGate.countDown();
        // wait for BOTH writes: the older one must not finish after, and override, the newer decision
        first.toCompletableFuture().get(10, TimeUnit.SECONDS);
        second.toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertThat(grant.get()).containsExactly("a");
    }

    @Test
    void retryOfOlderRemovalDoesNotDeleteNewerGrant() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Set<String>> grant = fakeCluster(calls);
        BackingOffWriter writer = new BackingOffWriter();
        ReferenceGrantPublisher publisher = publisher("Istio", writer);
        Composite composite = composite(BASELINE_SPEC);

        // snapshot A: a controller exists, so this namespace removes its grant; the removal fails and is backing off
        CompletionStage<Void> first = publisher.publish(structure(new NamespaceRoles("ctrl", NAMESPACE, null), new NamespaceRoles(null, "a", null)), composite);
        await().untilAsserted(() -> assertThat(calls).hasValue(1));
        // snapshot B: the controller is gone, this namespace holds the grant again
        CompletionStage<Void> second = publisher.publish(
                structure(new NamespaceRoles(null, NAMESPACE, null), new NamespaceRoles(null, "a", null)), composite);
        writer.retryGate.countDown();
        // wait for BOTH writes: the older one must not finish after, and override, the newer decision
        first.toCompletableFuture().get(10, TimeUnit.SECONDS);
        second.toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertThat(grant.get()).containsExactly("a");
    }

    @Test
    void retryOfOlderSnapshotDoesNotRecreateGrantRemovedByNewerOne() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<Set<String>> grant = fakeCluster(calls);
        BackingOffWriter writer = new BackingOffWriter();
        ReferenceGrantPublisher publisher = publisher("Istio", writer);
        Composite composite = composite(BASELINE_SPEC);

        CompletionStage<Void> first = publisher.publish(structure(new NamespaceRoles(null, NAMESPACE, null), new NamespaceRoles(null, "a", null)), composite);
        await().untilAsserted(() -> assertThat(calls).hasValue(1));
        CompletionStage<Void> second = publisher.publish(
                structure(new NamespaceRoles("ctrl", NAMESPACE, null), new NamespaceRoles(null, "a", null)), composite);
        writer.retryGate.countDown();
        // wait for BOTH writes: the older one must not finish after, and override, the newer decision
        first.toCompletableFuture().get(10, TimeUnit.SECONDS);
        second.toCompletableFuture().get(10, TimeUnit.SECONDS);

        assertThat(grant.get()).isEmpty();
    }

    @Test
    void failedWriteDoesNotBlockLaterWrites() throws Exception {
        // a K8sResourceWriter that gives up, as after exhausted retries
        K8sResourceWriter failingOnce = new K8sResourceWriter() {
            private boolean first = true;

            @Override
            public synchronized CompletionStage<Void> submit(String description, Runnable operation) {
                if (first) {
                    first = false;
                    return CompletableFuture.failedFuture(new RuntimeException("gave up"));
                }
                operation.run();
                return CompletableFuture.completedFuture(null);
            }
        };
        ReferenceGrantPublisher publisher = publisher("Istio", failingOnce);
        Composite composite = composite(BASELINE_SPEC);
        NamespaceRoles baseline = new NamespaceRoles(null, NAMESPACE, null);

        CompletionStage<Void> first = publisher.publish(structure(baseline, new NamespaceRoles(null, "a", null)), composite);
        CompletionStage<Void> second = publisher.publish(structure(baseline, new NamespaceRoles(null, "b", null)), composite);

        assertThat(first.toCompletableFuture()).isCompletedExceptionally();
        second.toCompletableFuture().get(5, TimeUnit.SECONDS);
        verify(referenceGrantClient).apply(NAMESPACE, Set.of("b"));
    }
}
