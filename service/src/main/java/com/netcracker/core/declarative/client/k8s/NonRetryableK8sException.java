package com.netcracker.core.declarative.client.k8s;

/**
 * Thrown when a Kubernetes API call failed in a way that retrying cannot fix
 * (for example a 4xx response other than 408, 409 and 429, or an input that can never be valid). Retry policies must abort on it.
 */
public class NonRetryableK8sException extends RuntimeException {

    public NonRetryableK8sException(String message) {
        super(message);
    }

    public NonRetryableK8sException(String message, Throwable cause) {
        super(message, cause);
    }
}
