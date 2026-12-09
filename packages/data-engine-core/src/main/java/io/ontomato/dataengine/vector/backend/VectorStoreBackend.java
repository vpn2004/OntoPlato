package io.ontomato.dataengine.vector.backend;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Storage abstraction for vector indexing and nearest-neighbor recall across data-engine DAOs.
 */
public interface VectorStoreBackend {

    /**
     * Returns {@code true} when backed by external ONN-Core instead of PostgreSQL pgvector.
     */
    boolean isOnnCore();

    void upsertVector(String domainId, String classPath, String vectorAttr, String id, float[] vector);

    void batchFillVectors(String domainId, String classPath, String vectorAttr, Map<String, float[]> idToVector);

    void deleteVector(String domainId, String classPath, String id);

    void deleteVectors(String domainId, String classPath, Collection<String> ids);

    void clearVectors(String domainId, String classPath, String vectorAttr);

    List<VectorMatch> search(
            String domainId,
            String classPath,
            String vectorAttr,
            float[] queryVector,
            int topK,
            Double maxDistance
    );

    List<VectorMatch> multiSearch(
            String domainId,
            float[] queryVector,
            int topK,
            Double maxDistance,
            List<MultiSearchTarget> targets
    );

    record MultiSearchTarget(
            String classPath,
            String vectorAttr,
            String sourceTag,
            double boost
    ) {
    }
}
