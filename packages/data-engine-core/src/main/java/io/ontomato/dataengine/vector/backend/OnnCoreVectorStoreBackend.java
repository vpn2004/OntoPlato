package io.ontomato.dataengine.vector.backend;

import io.grpc.Status;
import io.onncore.client.DistanceMetric;
import io.onncore.client.OnnClient;
import io.onncore.client.OnnDomainClient;
import io.onncore.client.OnnException;
import io.onncore.client.VectorHit;
import io.onncore.client.proto.v1.MultiVectorTargetPb;
import lombok.extern.slf4j.Slf4j;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ONN-Core v16.0+ gRPC vector backend using per-domain physical isolation and L2 distance search.
 */
@Slf4j
public class OnnCoreVectorStoreBackend implements VectorStoreBackend, AutoCloseable {

    private final OnnClient client;
    private final Set<String> ensuredDomains = ConcurrentHashMap.newKeySet();
    private final Set<String> ensuredClasses = ConcurrentHashMap.newKeySet();

    public OnnCoreVectorStoreBackend(OnnClient client) {
        if (client == null) {
            throw new IllegalArgumentException("OnnClient must not be null");
        }
        this.client = client;
    }

    @Override
    public boolean isOnnCore() {
        return true;
    }

    @Override
    public void upsertVector(String domainId, String classPath, String vectorAttr, String id, float[] vector) {
        if (vector == null || vector.length == 0) {
            return;
        }
        String resolvedDomain = resolveDomain(domainId);
        ensureDomainAndClass(resolvedDomain, classPath, vectorAttr);
        client.forDomain(resolvedDomain)
                .ontology()
                .upsertInstance(classPath, id, null, Map.of(vectorAttr, vector));
    }

    @Override
    public void batchFillVectors(String domainId, String classPath, String vectorAttr, Map<String, float[]> idToVector) {
        if (idToVector == null || idToVector.isEmpty()) {
            return;
        }
        String resolvedDomain = resolveDomain(domainId);
        ensureDomainAndClass(resolvedDomain, classPath, vectorAttr);
        client.forDomain(resolvedDomain)
                .vector()
                .batchFillVectors(classPath, vectorAttr, DistanceMetric.L2, idToVector);
    }

    @Override
    public void deleteVector(String domainId, String classPath, String id) {
        if (id == null || id.isBlank()) {
            return;
        }
        String resolvedDomain = resolveDomain(domainId);
        try {
            client.forDomain(resolvedDomain)
                    .ontology()
                    .deleteInstance(classPath, id, false);
        } catch (OnnException e) {
            if (isNotFound(e)) {
                return;
            }
            throw e;
        }
    }

    @Override
    public void deleteVectors(String domainId, String classPath, Collection<String> ids) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        for (String id : ids) {
            deleteVector(domainId, classPath, id);
        }
    }

    @Override
    public void clearVectors(String domainId, String classPath, String vectorAttr) {
        String resolvedDomain = resolveDomain(domainId);
        try {
            client.forDomain(resolvedDomain)
                    .vector()
                    .clearVectors(classPath, vectorAttr);
        } catch (OnnException e) {
            if (isNotFound(e)) {
                return;
            }
            throw e;
        }
    }

    @Override
    public List<VectorMatch> search(
            String domainId,
            String classPath,
            String vectorAttr,
            float[] queryVector,
            int topK,
            Double maxDistance
    ) {
        if (queryVector == null || queryVector.length == 0 || topK <= 0) {
            return List.of();
        }
        String resolvedDomain = resolveDomain(domainId);
        try {
            List<VectorHit> hits = client.forDomain(resolvedDomain)
                    .vector()
                    .search(classPath, vectorAttr, queryVector, topK, DistanceMetric.L2, maxDistance, null, null);
            return hits.stream().map(OnnCoreVectorStoreBackend::toMatch).toList();
        } catch (OnnException e) {
            if (isNotFound(e)) {
                return List.of();
            }
            throw e;
        }
    }

    @Override
    public List<VectorMatch> multiSearch(
            String domainId,
            float[] queryVector,
            int topK,
            Double maxDistance,
            List<MultiSearchTarget> targets
    ) {
        if (queryVector == null || queryVector.length == 0 || topK <= 0 || targets == null || targets.isEmpty()) {
            return List.of();
        }
        String resolvedDomain = resolveDomain(domainId);
        List<MultiVectorTargetPb> pbTargets = targets.stream()
                .map(t -> MultiVectorTargetPb.newBuilder()
                        .setClassPath(t.classPath())
                        .setVectorAttr(t.vectorAttr())
                        .setSourceTag(t.sourceTag() == null ? "" : t.sourceTag())
                        .setBoost(t.boost() <= 0 ? 1.0 : t.boost())
                        .build())
                .toList();
        try {
            List<VectorHit> hits = client.forDomain(resolvedDomain)
                    .vector()
                    .multiSearch(queryVector, topK, DistanceMetric.L2, maxDistance, pbTargets);
            return hits.stream().map(OnnCoreVectorStoreBackend::toMatch).toList();
        } catch (OnnException e) {
            if (isNotFound(e)) {
                return List.of();
            }
            throw e;
        }
    }

    private void ensureDomainAndClass(String domainId, String classPath, String vectorAttr) {
        if (!"default".equals(domainId) && ensuredDomains.add(domainId)) {
            try {
                client.createNamespace(domainId, "OntoPlato domain " + domainId);
            } catch (OnnException e) {
                if (!isAlreadyExists(e)) {
                    ensuredDomains.remove(domainId);
                    throw e;
                }
            }
        }
        String classKey = domainId + "|" + classPath + "|" + vectorAttr;
        if (ensuredClasses.add(classKey)) {
            String classJson = buildVectorClassJson(classPath, vectorAttr);
            try {
                OnnDomainClient domainClient = client.forDomain(domainId);
                domainClient.ontology().upsertClassJson(classJson);
            } catch (OnnException e) {
                if (!isAlreadyExists(e)) {
                    ensuredClasses.remove(classKey);
                    throw e;
                }
            }
        }
    }

    private static String buildVectorClassJson(String classPath, String vectorAttr) {
        String name = classPath.replaceAll("^/+", "").replace('/', '_');
        return "{\"path\":\"" + escapeJson(classPath) + "\","
                + "\"name\":\"" + escapeJson(name) + "\","
                + "\"attributes\":[{\"name\":\"" + escapeJson(vectorAttr)
                + "\",\"type\":\"vector\",\"indexed\":true,\"vectorMetric\":\"l2\"}]}";
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String resolveDomain(String domainId) {
        return (domainId == null || domainId.isBlank()) ? "default" : domainId.trim();
    }

    private static VectorMatch toMatch(VectorHit hit) {
        return new VectorMatch(hit.id(), hit.classPath(), hit.sourceTag(), hit.distance());
    }

    private static boolean isNotFound(OnnException e) {
        return e.getStatusCode() == Status.Code.NOT_FOUND;
    }

    private static boolean isAlreadyExists(OnnException e) {
        return e.getStatusCode() == Status.Code.ALREADY_EXISTS;
    }

    @Override
    public void close() {
        client.close();
    }
}
