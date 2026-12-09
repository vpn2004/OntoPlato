package io.ontomato.dataengine.vector.backend;

import io.onncore.client.OnnClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring wiring for the active data-engine vector storage backend.
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(VectorBackendProperties.class)
public class VectorBackendConfig {

    @Bean
    public VectorStoreBackend vectorStoreBackend(VectorBackendProperties properties) {
        properties.validate();
        if (properties.isOnnCore()) {
            VectorBackendProperties.OnnCoreProperties cfg = properties.getOnnCore();
            OnnClient.Builder builder = OnnClient.builder(cfg.getTarget().trim())
                    .plaintext(cfg.isPlaintext())
                    .defaultTimeoutSeconds(cfg.getRequestTimeoutSeconds());
            if (cfg.getGatewayToken() != null && !cfg.getGatewayToken().isBlank()) {
                builder.gatewayToken(cfg.getGatewayToken().trim());
            }
            log.info(">>>Vector backend initialized: onn-core (target={})", cfg.getTarget().trim());
            return new OnnCoreVectorStoreBackend(builder.build());
        }
        log.info(">>>Vector backend initialized: pgvector");
        return new PgVectorStoreBackend();
    }
}
