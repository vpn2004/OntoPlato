package io.ontomato.dataengine.vector.backend;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Marker backend indicating DAOs should execute their legacy PostgreSQL pgvector SQL paths.
 */
public class PgVectorStoreBackend implements VectorStoreBackend {

    @Override
    public boolean isOnnCore() {
        return false;
    }

    @Override
    public void upsertVector(String domainId, String classPath, String vectorAttr, String id, float[] vector) {
        throw new UnsupportedOperationException("PgVectorStoreBackend is handled directly by DAO SQL");
    }

    @Override
    public void batchFillVectors(String domainId, String classPath, String vectorAttr, Map<String, float[]> idToVector) {
        throw new UnsupportedOperationException("PgVectorStoreBackend is handled directly by DAO SQL");
    }

    @Override
    public void deleteVector(String domainId, String classPath, String id) {
        throw new UnsupportedOperationException("PgVectorStoreBackend is handled directly by DAO SQL");
    }

    @Override
    public void deleteVectors(String domainId, String classPath, Collection<String> ids) {
        throw new UnsupportedOperationException("PgVectorStoreBackend is handled directly by DAO SQL");
    }

    @Override
    public void clearVectors(String domainId, String classPath, String vectorAttr) {
        throw new UnsupportedOperationException("PgVectorStoreBackend is handled directly by DAO SQL");
    }

    @Override
    public List<VectorMatch> search(String domainId, String classPath, String vectorAttr, float[] queryVector, int topK, Double maxDistance) {
        throw new UnsupportedOperationException("PgVectorStoreBackend is handled directly by DAO SQL");
    }

    @Override
    public List<VectorMatch> multiSearch(String domainId, float[] queryVector, int topK, Double maxDistance, List<MultiSearchTarget> targets) {
        throw new UnsupportedOperationException("PgVectorStoreBackend is handled directly by DAO SQL");
    }
}
