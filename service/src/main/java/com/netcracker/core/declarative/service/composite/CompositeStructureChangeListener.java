package com.netcracker.core.declarative.service.composite;

import com.netcracker.core.declarative.resources.composite.Composite;
import com.netcracker.core.declarative.service.CompositeCRHolder;
import com.netcracker.core.declarative.service.composite.consul.CompositeStructureUpdateEvent;
import com.netcracker.core.declarative.service.composite.model.CompositeStructure;
import com.netcracker.core.declarative.service.composite.model.transformation.CompositeStructureTransformer;

import static com.netcracker.core.declarative.service.composite.TopologyConfigMap.NAME;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/**
 * Handles {@link CompositeStructureUpdateEvent} by transforming Consul data into a
 * {@link CompositeStructure} and publishing it to the {@code topology} ConfigMap
 * and to the baseline {@code ReferenceGrant}.
 */
@ApplicationScoped
@Slf4j
public class CompositeStructureChangeListener {

    private final CompositeStructureTransformer compositeStructureTransformer;
    private final CompositeCRHolder compositeCRHolder;
    private final TopologyConfigMapPublisher topologyConfigMapPublisher;
    private final ReferenceGrantPublisher referenceGrantPublisher;

    @Inject
    public CompositeStructureChangeListener(CompositeStructureTransformer compositeStructureTransformer,
                                            CompositeCRHolder compositeCRHolder,
                                            TopologyConfigMapPublisher topologyConfigMapPublisher,
                                            ReferenceGrantPublisher referenceGrantPublisher) {
        this.compositeStructureTransformer = compositeStructureTransformer;
        this.compositeCRHolder = compositeCRHolder;
        this.topologyConfigMapPublisher = topologyConfigMapPublisher;
        this.referenceGrantPublisher = referenceGrantPublisher;
    }

    void onStructureUpdated(@Observes CompositeStructureUpdateEvent event) {
        log.info("Received composite structure update from Consul with {} entries", event.getValues().size());
        try {
            CompositeStructure structure = compositeStructureTransformer.transform(event.getValues());

            Composite composite = compositeCRHolder.get();
            if (composite == null) {
                log.warn("Composite CR not available yet, skipping ConfigMap update. " +
                        "ConfigMap will be updated on next Consul change after CR reconciliation.");
                return;
            }

            // the two publications are independent: a failure of one, including a synchronous one,
            // must not skip the other
            publishSafely("ConfigMap '" + NAME + "'", () -> topologyConfigMapPublisher.publish(structure, composite));
            publishSafely("ReferenceGrant", () -> referenceGrantPublisher.publish(structure, composite));
        } catch (Exception e) {
            log.error("Failed to process composite structure update from Consul", e);
        }
    }

    private static void publishSafely(String what, Supplier<CompletionStage<Void>> publication) {
        try {
            publication.get().exceptionally(ex -> {
                log.error("Failed to publish {} after all retries", what, ex);
                return null;
            });
        } catch (Exception e) {
            log.error("Failed to publish {}", what, e);
        }
    }
}
