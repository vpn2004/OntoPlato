package io.ontomato.dataengine.vector.backend;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Locale;

/**
 * Configuration properties for selecting and connecting the data-engine vector storage backend.
 */
@Data
@ConfigurationProperties(prefix = "ontomato.data-engine.vector")
public class VectorBackendProperties {

    public static final String BACKEND_ONN_CORE = "onn-core";
    public static final String BACKEND_PGVECTOR = "pgvector";

    /**
     * Active vector backend: {@code onn-core} (default) or {@code pgvector}.
     */
    private String backend = BACKEND_ONN_CORE;

    private OnnCoreProperties onnCore = new OnnCoreProperties();

    public boolean isOnnCore() {
        return BACKEND_ONN_CORE.equals(normalizedBackend());
    }

    public boolean isPgVector() {
        return BACKEND_PGVECTOR.equals(normalizedBackend());
    }

    public String normalizedBackend() {
        return backend == null ? "" : backend.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Fail-closed startup validation for vector backend settings.
     */
    public void validate() {
        String mode = normalizedBackend();
        if (!BACKEND_ONN_CORE.equals(mode) && !BACKEND_PGVECTOR.equals(mode)) {
            throw new IllegalArgumentException(
                    "Unsupported ontomato.data-engine.vector.backend='" + backend
                            + "' (expected 'onn-core' or 'pgvector')");
        }
        if (BACKEND_ONN_CORE.equals(mode)) {
            if (onnCore == null || onnCore.getTarget() == null || onnCore.getTarget().isBlank()) {
                throw new IllegalArgumentException(
                        "ontomato.data-engine.vector.onn-core.target must not be blank when backend is 'onn-core'");
            }
            String trimmed = onnCore.getTarget().trim();
            if (trimmed.contains("@") || trimmed.chars().anyMatch(Character::isWhitespace)) {
                throw new IllegalArgumentException(
                        "Invalid ontomato.data-engine.vector.onn-core.target: must not contain credentials or whitespace");
            }
            if (onnCore.getRequestTimeoutSeconds() <= 0) {
                throw new IllegalArgumentException(
                        "ontomato.data-engine.vector.onn-core.request-timeout-seconds must be > 0");
            }
            if (onnCore.getEfSearchMin() < 0) {
                throw new IllegalArgumentException(
                        "ontomato.data-engine.vector.onn-core.ef-search-min must be >= 0");
            }
        }
    }

    @Data
    public static class OnnCoreProperties {
        private String target = "127.0.0.1:19090";
        private String gatewayToken = "";
        private boolean plaintext = true;
        private long requestTimeoutSeconds = 30;
        private int efSearchMin = 40;
    }
}
