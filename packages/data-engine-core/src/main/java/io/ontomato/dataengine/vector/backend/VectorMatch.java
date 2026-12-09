package io.ontomato.dataengine.vector.backend;

/**
 * Backend-agnostic vector nearest-neighbor hit.
 */
public record VectorMatch(
        String id,
        String classPath,
        String sourceTag,
        double distance
) {
}
