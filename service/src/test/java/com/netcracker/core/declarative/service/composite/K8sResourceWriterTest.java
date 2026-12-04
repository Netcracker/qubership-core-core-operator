package com.netcracker.core.declarative.service.composite;

import com.netcracker.core.declarative.client.k8s.NonRetryableK8sException;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class K8sResourceWriterTest {

    private final K8sResourceWriter writer = new K8sResourceWriter();

    @Test
    void submitShouldRunOperation() {
        AtomicInteger calls = new AtomicInteger();

        CompletionStage<Void> result = writer.submit("thing", calls::incrementAndGet);

        assertThat(result).isNotNull();
        assertThat(calls).hasValue(1);
    }

    @Test
    void submitShouldRethrowOperationFailure() {
        assertThatThrownBy(() -> writer.submit("thing", () -> {
            throw new NonRetryableK8sException("forbidden", new RuntimeException());
        })).isInstanceOf(NonRetryableK8sException.class);
    }

    @Test
    void submitShouldThrowOnNullDescription() {
        assertThatThrownBy(() -> writer.submit(null, () -> {}))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("description");
    }

    @Test
    void submitShouldThrowOnNullOperation() {
        assertThatThrownBy(() -> writer.submit("thing", null))
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("operation");
    }
}
