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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReferenceGrantPublisherTest {

    private static final String NAMESPACE = "baseline-ns";

    private ReferenceGrantClient referenceGrantClient;
    private CompositeCRHolder holder;

    @BeforeEach
    void setUp() {
        referenceGrantClient = mock(ReferenceGrantClient.class);
        holder = new CompositeCRHolder();
    }

    private ReferenceGrantPublisher publisher(String meshType) {
        return new ReferenceGrantPublisher(new K8sResourceWriter(), referenceGrantClient, holder, meshType, NAMESPACE);
    }

    private static Composite composite(Map<String, Object> spec) {
        Composite composite = new Composite();
        composite.setSpec(new RawExtension(spec));
        return composite;
    }

    private static final Map<String, Object> BASELINE_SPEC = Map.of("originNamespace", NAMESPACE);
    private static final Map<String, Object> SATELLITE_SPEC =
            Map.of("originNamespace", "sat", "baseline", Map.of("originNamespace", NAMESPACE));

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

    @Test
    void publishAppliesOriginAndPeerOfSatellitesOnly() {
        holder.set(composite(BASELINE_SPEC));
        CompositeStructure structure = new CompositeStructure(
                new NamespaceRoles(null, NAMESPACE, null),
                List.of(new NamespaceRoles("sat-ctrl", "sat-origin", "sat-peer"),
                        new NamespaceRoles(null, "sat2", null)));

        publisher("Istio").publish(structure);

        verify(referenceGrantClient).apply(NAMESPACE, Set.of("sat-origin", "sat-peer", "sat2"));
    }

    @Test
    void publishWithoutSatellitesAppliesEmptySet() {
        holder.set(composite(BASELINE_SPEC));

        publisher("Istio").publish(new CompositeStructure(new NamespaceRoles(null, NAMESPACE, null), null));
        publisher("Istio").publish(null);

        verify(referenceGrantClient, org.mockito.Mockito.times(2)).apply(NAMESPACE, Set.of());
    }

    @Test
    void controllerNamespaceHoldsTheGrantWhenPresent() {
        holder.set(composite(Map.of("originNamespace", "o", "controllerNamespace", NAMESPACE, "peerNamespace", "p")));
        CompositeStructure structure = new CompositeStructure(
                new NamespaceRoles(NAMESPACE, "o", "p"), List.of(new NamespaceRoles(null, "sat", null)));

        publisher("Istio").publish(structure);

        verify(referenceGrantClient).apply(NAMESPACE, Set.of("sat"));
        verify(referenceGrantClient, never()).remove(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void originRemovesItsGrantWhenControllerAppears() {
        holder.set(composite(BASELINE_SPEC));
        CompositeStructure structure = new CompositeStructure(
                new NamespaceRoles("ctrl", NAMESPACE, "p"), List.of(new NamespaceRoles(null, "sat", null)));

        publisher("Istio").publish(structure);

        verify(referenceGrantClient).remove(NAMESPACE);
        verify(referenceGrantClient, never()).apply(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void peerRemovesItsGrant() {
        holder.set(composite(BASELINE_SPEC));
        CompositeStructure structure = new CompositeStructure(
                new NamespaceRoles("ctrl", "o", NAMESPACE), List.of(new NamespaceRoles(null, "sat", null)));

        publisher("Istio").publish(structure);

        verify(referenceGrantClient).remove(NAMESPACE);
    }

    @Test
    void fallsBackToCompositeCrWhenStructureHasNoBaseline() {
        holder.set(composite(Map.of("originNamespace", "o", "controllerNamespace", "ctrl", "peerNamespace", "p")));

        publisher("Istio").publish(new CompositeStructure(null, List.of(new NamespaceRoles(null, "sat", null))));

        verify(referenceGrantClient).remove(NAMESPACE);
    }

    @Test
    void publishDoesNothingWhenInactive() {
        holder.set(composite(BASELINE_SPEC));

        publisher("Core").publish(new CompositeStructure(null, List.of(new NamespaceRoles(null, "sat", null))));

        verify(referenceGrantClient, never()).apply(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }
}
