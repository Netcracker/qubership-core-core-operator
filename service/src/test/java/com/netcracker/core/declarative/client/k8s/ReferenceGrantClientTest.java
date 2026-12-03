package com.netcracker.core.declarative.client.k8s;

import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrant;
import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrantBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReferenceGrantClientTest {

    private static final String NAMESPACE = "baseline-ns";

    private KubernetesClient client;
    private NonNamespaceOperation<ReferenceGrant, ?, Resource<ReferenceGrant>> namespaced;
    private Resource<ReferenceGrant> named;
    private Resource<ReferenceGrant> applyResource;
    private final AtomicReference<ReferenceGrant> applied = new AtomicReference<>();
    private ReferenceGrantClient grantClient;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        client = mock(KubernetesClient.class);
        MixedOperation mixed = mock(MixedOperation.class);
        namespaced = mock(NonNamespaceOperation.class);
        named = mock(Resource.class);
        applyResource = mock(Resource.class);

        when(client.resources(ReferenceGrant.class)).thenReturn(mixed);
        when(mixed.inNamespace(NAMESPACE)).thenReturn(namespaced);
        when(namespaced.withName(ReferenceGrantClient.NAME)).thenReturn(named);
        when(namespaced.resource(Mockito.any(ReferenceGrant.class))).thenAnswer(inv -> {
            applied.set(inv.getArgument(0));
            return applyResource;
        });
        when(applyResource.fieldManager(anyString())).thenReturn(applyResource);

        grantClient = new ReferenceGrantClient(client, "core-operator");
    }

    @Test
    void createsGrantWithSortedFromAndAllTargets() {
        when(named.get()).thenReturn(null);

        grantClient.apply(NAMESPACE, Set.of("sat-b", "sat-a"));

        ReferenceGrant grant = applied.get();
        assertThat(grant.getMetadata().getName()).isEqualTo("composite-fallback-routes");
        assertThat(grant.getMetadata().getNamespace()).isEqualTo(NAMESPACE);
        assertThat(grant.getMetadata().getResourceVersion()).isNull();
        assertThat(grant.getSpec().getFrom()).extracting("namespace").containsExactly("sat-a", "sat-b");
        assertThat(grant.getSpec().getFrom()).allSatisfy(f -> {
            assertThat(f.getGroup()).isEqualTo("gateway.networking.k8s.io");
            assertThat(f.getKind()).isEqualTo("HTTPRoute");
        });
        assertThat(grant.getSpec().getTo()).extracting("name").containsExactly(
                "public-gateway-service", "private-gateway-service", "internal-fallback-gateway-istio");
        assertThat(grant.getSpec().getTo()).allSatisfy(t -> {
            assertThat(t.getGroup()).isEmpty();
            assertThat(t.getKind()).isEqualTo("Service");
        });
    }

    @Test
    void setsRequiredLabelsAndKeepsExistingOnes() {
        ReferenceGrant existing = new ReferenceGrantBuilder().withNewMetadata()
                .withLabels(Map.of("existing", "label")).withResourceVersion("7").endMetadata().build();
        when(named.get()).thenReturn(existing);

        grantClient.apply(NAMESPACE, Set.of("sat"));

        Map<String, String> labels = applied.get().getMetadata().getLabels();
        assertThat(labels)
                .containsEntry("existing", "label")
                .containsEntry("app.kubernetes.io/name", "core-operator")
                .containsEntry("app.kubernetes.io/part-of", "Cloud-Core")
                .containsEntry("app.kubernetes.io/managed-by", "core-operator")
                .containsEntry("app.kubernetes.io/managed-by-operator", "core-operator")
                .containsEntry("app.kubernetes.io/processed-by-operator", "istiod")
                .doesNotContainKey("deployment.netcracker.com/sessionId");
        assertThat(applied.get().getMetadata().getResourceVersion()).isEqualTo("7");
    }

    @Test
    void doesNotTakeOverGrantWithoutManagedByLabel() {
        ReferenceGrant foreignCreated = new ReferenceGrantBuilder().withNewMetadata().withResourceVersion("3").endMetadata().build();
        when(named.get()).thenReturn(foreignCreated);

        grantClient.apply(NAMESPACE, Set.of("sat"));
        grantClient.apply(NAMESPACE, Set.of());

        assertThat(applied.get()).isNull();
        verify(named, never()).delete();
        assertThat(grantClient.shouldBeManagedByCoreOperator(NAMESPACE)).isFalse();
    }

    @Test
    void skipsGrantManagedByAnotherOperator() {
        ReferenceGrant foreign = new ReferenceGrantBuilder().withNewMetadata()
                .withLabels(Map.of("app.kubernetes.io/managed-by", "other-operator")).endMetadata().build();
        when(named.get()).thenReturn(foreign);

        grantClient.apply(NAMESPACE, Set.of("sat"));
        grantClient.apply(NAMESPACE, Set.of());

        assertThat(applied.get()).isNull();
        verify(named, never()).delete();
    }

    @Test
    void deletesOwnedGrantWhenNoSatellites() {
        ReferenceGrant owned = new ReferenceGrantBuilder().withNewMetadata()
                .withLabels(Map.of("app.kubernetes.io/managed-by", "core-operator")).endMetadata().build();
        when(named.get()).thenReturn(owned);

        grantClient.apply(NAMESPACE, Set.of());

        verify(named).delete();
        assertThat(applied.get()).isNull();
    }

    @Test
    void doesNothingWhenNoSatellitesAndGrantAbsent() {
        when(named.get()).thenReturn(null);

        grantClient.apply(NAMESPACE, Set.of());

        verify(named, never()).delete();
        assertThat(applied.get()).isNull();
    }

    @Test
    void clientErrorsOtherThanConflictAreNonRetryable() {
        when(named.get()).thenReturn(null);
        for (int code : new int[]{400, 403, 404, 422}) {
            when(applyResource.serverSideApply()).thenThrow(new KubernetesClientException("err", code, null));
            assertThatThrownBy(() -> grantClient.apply(NAMESPACE, Set.of("sat")))
                    .as("status %d", code)
                    .isInstanceOf(NonRetryableK8sException.class);
        }
    }

    @Test
    void conflictAndServerErrorsAreRetryable() {
        when(named.get()).thenReturn(null);
        for (int code : new int[]{408, 409, 429, 500, 503}) {
            KubernetesClientException failure = new KubernetesClientException("err", code, null);
            when(applyResource.serverSideApply()).thenThrow(failure);
            assertThatThrownBy(() -> grantClient.apply(NAMESPACE, Set.of("sat")))
                    .as("status %d", code)
                    .isSameAs(failure);
        }
    }

    @Test
    void shouldBeManagedByCoreOperatorReflectsLabels() {
        when(named.get()).thenReturn(null);
        assertThat(grantClient.shouldBeManagedByCoreOperator(NAMESPACE)).isTrue();

        when(named.get()).thenReturn(new ReferenceGrantBuilder().withNewMetadata()
                .withLabels(Map.of("app.kubernetes.io/managed-by", "other")).endMetadata().build());
        assertThat(grantClient.shouldBeManagedByCoreOperator(NAMESPACE)).isFalse();
    }
}
