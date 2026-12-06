package com.netcracker.core.declarative.client.k8s;

import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrant;
import io.fabric8.kubernetes.api.model.gatewayapi.v1.ReferenceGrantBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.ReplaceDeletable;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ReferenceGrantClientTest {

    private static final String NAMESPACE = "baseline-ns";
    private static final Set<String> SATELLITES = Set.of("sat");
    private static final String MANAGED_BY = "app.kubernetes.io/managed-by";

    private KubernetesClient client;
    private Resource<ReferenceGrant> named;
    private Resource<ReferenceGrant> applyResource;
    private ReplaceDeletable<ReferenceGrant> lockedForDelete;
    private final AtomicReference<ReferenceGrant> written = new AtomicReference<>();
    private ReferenceGrantClient grantClient;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        client = mock(KubernetesClient.class);
        MixedOperation mixed = mock(MixedOperation.class);
        NonNamespaceOperation namespaced = mock(NonNamespaceOperation.class);
        named = mock(Resource.class);
        applyResource = mock(Resource.class);
        lockedForDelete = mock(ReplaceDeletable.class);

        when(client.resources(ReferenceGrant.class)).thenReturn(mixed);
        when(mixed.inNamespace(NAMESPACE)).thenReturn(namespaced);
        when(namespaced.withName(ReferenceGrantClient.NAME)).thenReturn(named);
        when(namespaced.resource(Mockito.any(ReferenceGrant.class))).thenAnswer(inv -> {
            written.set(inv.getArgument(0));
            return applyResource;
        });
        when(applyResource.fieldManager(anyString())).thenReturn(applyResource);
        when(applyResource.forceConflicts()).thenReturn(applyResource);
        when(named.lockResourceVersion(anyString())).thenReturn(lockedForDelete);

        grantClient = new ReferenceGrantClient(client, "core-operator");
    }

    private static ReferenceGrant grantWith(Map<String, String> labels, String resourceVersion) {
        return new ReferenceGrantBuilder().withNewMetadata()
                .withLabels(labels).withResourceVersion(resourceVersion).endMetadata().build();
    }

    private static ReferenceGrant ownedGrant(String resourceVersion) {
        return grantWith(Map.of(MANAGED_BY, "core-operator"), resourceVersion);
    }

    private static KubernetesClientException failure(int code) {
        return new KubernetesClientException("status " + code, code, null);
    }

    // === create / update ===

    @Test
    void createsAbsentGrantCreateOnlyWithSortedFromAndAllTargets() {
        when(named.get()).thenReturn(null);

        grantClient.apply(NAMESPACE, Set.of("sat-b", "sat-a"));

        verify(applyResource).create();
        verify(applyResource, never()).serverSideApply();
        ReferenceGrant grant = written.get();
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
    void updatesOwnedGrantWithResourceVersionAndRequiredLabels() {
        Map<String, String> existingLabels = new HashMap<>();
        existingLabels.put("existing", "label");
        existingLabels.put(MANAGED_BY, "core-operator");
        when(named.get()).thenReturn(grantWith(existingLabels, "7"));

        grantClient.apply(NAMESPACE, Set.of("sat"));

        verify(applyResource).fieldManager("core-operator");
        verify(applyResource).forceConflicts();
        verify(applyResource).serverSideApply();
        verify(applyResource, never()).create();
        ReferenceGrant grant = written.get();
        assertThat(grant.getMetadata().getResourceVersion()).isEqualTo("7");
        assertThat(grant.getMetadata().getLabels())
                .containsEntry("existing", "label")
                .containsEntry("app.kubernetes.io/name", "core-operator")
                .containsEntry("app.kubernetes.io/part-of", "Cloud-Core")
                .containsEntry("app.kubernetes.io/managed-by", "core-operator")
                .containsEntry("app.kubernetes.io/managed-by-operator", "core-operator")
                .containsEntry("app.kubernetes.io/processed-by-operator", "istiod")
                .doesNotContainKey("deployment.netcracker.com/sessionId");
    }

    @Test
    void doesNotTakeOverGrantWithoutManagedByLabel() {
        when(named.get()).thenReturn(grantWith(null, "3"));

        grantClient.apply(NAMESPACE, Set.of("sat"));
        grantClient.apply(NAMESPACE, Set.of());

        assertThat(written.get()).isNull();
        verify(applyResource, never()).create();
        verify(applyResource, never()).serverSideApply();
        verify(named, never()).lockResourceVersion(anyString());
        assertThat(grantClient.shouldBeManagedByCoreOperator(NAMESPACE)).isFalse();
    }

    @Test
    void doesNotTouchGrantManagedByAnotherOperator() {
        when(named.get()).thenReturn(grantWith(Map.of(MANAGED_BY, "other-operator"), "3"));

        grantClient.apply(NAMESPACE, Set.of("sat"));
        grantClient.apply(NAMESPACE, Set.of());

        assertThat(written.get()).isNull();
        verify(named, never()).lockResourceVersion(anyString());
    }

    @Test
    void grantCreatedConcurrentlyIsNotAdoptedOnRetry() {
        // first attempt: absent -> create fails with "already exists"
        when(named.get()).thenReturn(null);
        KubernetesClientException alreadyExists = failure(409);
        when(applyResource.create()).thenThrow(alreadyExists);

        assertThatThrownBy(() -> grantClient.apply(NAMESPACE, SATELLITES)).isSameAs(alreadyExists);

        // retry: the concurrent creator's grant has no managed-by label -> skipped
        when(named.get()).thenReturn(grantWith(null, "1"));
        grantClient.apply(NAMESPACE, Set.of("sat"));

        verify(applyResource, never()).serverSideApply();
    }

    // === remove ===

    @Test
    void removeDeletesOwnedGrantWithObservedResourceVersion() {
        when(named.get()).thenReturn(ownedGrant("42"));

        grantClient.apply(NAMESPACE, Set.of());

        verify(named).lockResourceVersion("42");
        verify(lockedForDelete).delete();
    }

    @Test
    void emptySatelliteSetRemovesGrant() {
        when(named.get()).thenReturn(ownedGrant("5"));

        grantClient.apply(NAMESPACE, Set.of());

        verify(named).lockResourceVersion("5");
        verify(lockedForDelete).delete();
        assertThat(written.get()).isNull();
    }

    @Test
    void removeDoesNothingWhenGrantAbsent() {
        when(named.get()).thenReturn(null);

        grantClient.apply(NAMESPACE, Set.of());

        verify(named, never()).lockResourceVersion(anyString());
    }

    @Test
    void removeRethrowsPreconditionConflictSoItIsRetried() {
        when(named.get()).thenReturn(ownedGrant("5"));
        KubernetesClientException conflict = failure(409);
        when(lockedForDelete.delete()).thenThrow(conflict);

        assertThatThrownBy(() -> grantClient.apply(NAMESPACE, Set.of())).isSameAs(conflict);
    }

    // === Gateway API limit ===

    @Test
    void failsWithoutCallingKubernetesWhenMoreThanSixteenSourceNamespaces() {
        Set<String> tooMany = namespaces(17);

        assertThatThrownBy(() -> grantClient.apply(NAMESPACE, tooMany))
                .isInstanceOf(NonRetryableK8sException.class)
                .hasMessage("Cannot update ReferenceGrant baseline-ns/composite-fallback-routes: "
                        + "17 source namespaces exceed the Gateway API limit of 16; grant left unchanged.");

        verifyNoInteractions(client);
    }

    @Test
    void sixteenSourceNamespacesAreAllowed() {
        when(named.get()).thenReturn(null);

        grantClient.apply(NAMESPACE, namespaces(16));

        assertThat(written.get().getSpec().getFrom()).hasSize(16);
    }

    private static Set<String> namespaces(int count) {
        return new HashSet<>(IntStream.rangeClosed(1, count).mapToObj(i -> "sat-" + i).toList());
    }

    // === failure classification: the whole operation, read included ===

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404, 422})
    void clientErrorsAreNotRetriedOnRead(int code) {
        when(named.get()).thenThrow(failure(code));

        assertThatThrownBy(() -> grantClient.apply(NAMESPACE, SATELLITES))
                .isInstanceOf(NonRetryableK8sException.class);
        assertThatThrownBy(() -> grantClient.apply(NAMESPACE, Set.of()))
                .isInstanceOf(NonRetryableK8sException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 403, 404, 422})
    void clientErrorsAreNotRetriedOnCreate(int code) {
        when(named.get()).thenReturn(null);
        when(applyResource.create()).thenThrow(failure(code));

        assertThatThrownBy(() -> grantClient.apply(NAMESPACE, SATELLITES))
                .isInstanceOf(NonRetryableK8sException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 403, 404, 422})
    void clientErrorsAreNotRetriedOnUpdate(int code) {
        when(named.get()).thenReturn(ownedGrant("1"));
        when(applyResource.serverSideApply()).thenThrow(failure(code));

        assertThatThrownBy(() -> grantClient.apply(NAMESPACE, SATELLITES))
                .isInstanceOf(NonRetryableK8sException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 403, 422})
    void clientErrorsAreNotRetriedOnDelete(int code) {
        when(named.get()).thenReturn(ownedGrant("1"));
        when(lockedForDelete.delete()).thenThrow(failure(code));

        assertThatThrownBy(() -> grantClient.apply(NAMESPACE, Set.of()))
                .isInstanceOf(NonRetryableK8sException.class);
    }

    @ParameterizedTest
    @ValueSource(ints = {408, 409, 429, 500, 503})
    void conflictsThrottlingAndServerErrorsAreRetriedOnEveryStep(int code) {
        KubernetesClientException failure = failure(code);

        when(named.get()).thenThrow(failure);
        assertThatThrownBy(() -> grantClient.apply(NAMESPACE, SATELLITES)).isSameAs(failure);
        assertThatThrownBy(() -> grantClient.apply(NAMESPACE, Set.of())).isSameAs(failure);

        Mockito.reset(named);
        when(named.get()).thenReturn(null);
        when(applyResource.create()).thenThrow(failure);
        assertThatThrownBy(() -> grantClient.apply(NAMESPACE, SATELLITES)).isSameAs(failure);

        when(named.get()).thenReturn(ownedGrant("1"));
        when(applyResource.serverSideApply()).thenThrow(failure);
        assertThatThrownBy(() -> grantClient.apply(NAMESPACE, SATELLITES)).isSameAs(failure);
    }

    @Test
    void shouldBeManagedByCoreOperatorReflectsLabels() {
        when(named.get()).thenReturn(null);
        assertThat(grantClient.shouldBeManagedByCoreOperator(NAMESPACE)).isTrue();

        when(named.get()).thenReturn(ownedGrant("1"));
        assertThat(grantClient.shouldBeManagedByCoreOperator(NAMESPACE)).isTrue();

        when(named.get()).thenReturn(grantWith(Map.of(MANAGED_BY, "other"), "1"));
        assertThat(grantClient.shouldBeManagedByCoreOperator(NAMESPACE)).isFalse();
    }
}
