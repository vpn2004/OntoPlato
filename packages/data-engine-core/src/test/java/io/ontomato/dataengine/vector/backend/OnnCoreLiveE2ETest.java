package io.ontomato.dataengine.vector.backend;

import io.onncore.client.OnnClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Live gRPC E2E integration test exercising {@link OnnCoreVectorStoreBackend} against a running
 * ONN-Core v16.0.1 server. Opt-in via {@code ONTOMATO_ONN_LIVE_TEST=true}.
 */
@EnabledIfEnvironmentVariable(named = "ONTOMATO_ONN_LIVE_TEST", matches = "true")
class OnnCoreLiveE2ETest {

    private static OnnCoreVectorStoreBackend backend;
    private static String domainA;
    private static String domainB;

    @BeforeAll
    static void setUp() {
        String target = System.getenv().getOrDefault("ONN_CORE_GRPC_TARGET", "127.0.0.1:19090");
        String token = System.getenv().getOrDefault("ONN_CORE_GATEWAY_TOKEN", "");
        OnnClient.Builder builder = OnnClient.builder(target).plaintext(true).defaultTimeoutSeconds(15);
        if (!token.isBlank()) {
            builder.gatewayToken(token);
        }
        OnnClient client = builder.build();
        assertEquals("ready", client.readyz().getStatus(), "ONN-Core /readyz must report ready");
        backend = new OnnCoreVectorStoreBackend(client);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        domainA = "e2e-dom-a-" + suffix;
        domainB = "e2e-dom-b-" + suffix;
    }

    @AfterAll
    static void tearDown() {
        if (backend != null) {
            backend.close();
        }
    }

    @Test
    void multiDomainIsolationAndCrudLifecycleWithL2Ranking() {
        // Upsert knowledge vectors in two isolated domains with identical IDs
        backend.upsertVector(domainA, VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR, "k-1", new float[]{1f, 0f, 0f, 0f});
        backend.upsertVector(domainA, VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR, "k-2", new float[]{0f, 1f, 0f, 0f});
        backend.upsertVector(domainB, VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR, "k-1", new float[]{0f, 0f, 1f, 0f});

        List<VectorMatch> hitsA = backend.search(domainA, VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR,
                new float[]{0.95f, 0.05f, 0f, 0f}, 2, null);
        assertEquals(2, hitsA.size());
        assertEquals("k-1", hitsA.get(0).id());
        assertEquals("k-2", hitsA.get(1).id());
        assertTrue(hitsA.get(0).distance() < hitsA.get(1).distance());

        // Domain B must remain isolated and return only its own vector
        List<VectorMatch> hitsB = backend.search(domainB, VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR,
                new float[]{0f, 0f, 1f, 0f}, 5, null);
        assertEquals(1, hitsB.size());
        assertEquals("k-1", hitsB.get(0).id());
        assertEquals(0.0, hitsB.get(0).distance(), 1e-4);

        // Update k-1 in domainA so k-2 becomes nearest, then delete k-1
        backend.upsertVector(domainA, VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR, "k-1", new float[]{0f, 0f, 0f, 10f});
        List<VectorMatch> afterUpdate = backend.search(domainA, VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR,
                new float[]{0f, 1f, 0f, 0f}, 2, null);
        assertEquals("k-2", afterUpdate.get(0).id());

        backend.deleteVector(domainA, VectorClassPaths.KNOWLEDGE, "k-1");
        List<VectorMatch> afterDelete = backend.search(domainA, VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR,
                new float[]{0f, 0f, 0f, 10f}, 5, null);
        assertEquals(1, afterDelete.size());
        assertEquals("k-2", afterDelete.get(0).id());
    }

    @Test
    void multiSearchAcrossMetricViewAndBindingWithMaxDistance() {
        backend.upsertVector(domainA, VectorClassPaths.METRIC_VIEW, VectorClassPaths.METRIC_ATTR, "m-1", new float[]{1f, 0f, 0f, 0f});
        backend.upsertVector(domainA, VectorClassPaths.METRIC_VIEW_BINDING, VectorClassPaths.METRIC_ATTR, "b-1", new float[]{0.9f, 0.1f, 0f, 0f});
        backend.upsertVector(domainA, VectorClassPaths.METRIC_VIEW_BINDING, VectorClassPaths.METRIC_ATTR, "b-far", new float[]{0f, 0f, 0f, 5f});

        List<VectorMatch> hits = backend.multiSearch(
                domainA,
                new float[]{1f, 0f, 0f, 0f},
                5,
                1.0,
                List.of(
                        new VectorStoreBackend.MultiSearchTarget(VectorClassPaths.METRIC_VIEW, VectorClassPaths.METRIC_ATTR, "metric", 1.0),
                        new VectorStoreBackend.MultiSearchTarget(VectorClassPaths.METRIC_VIEW_BINDING, VectorClassPaths.METRIC_ATTR, "binding", 1.0)
                ));

        assertEquals(2, hits.size());
        assertEquals("m-1", hits.get(0).id());
        assertEquals("metric", hits.get(0).sourceTag());
        assertEquals("b-1", hits.get(1).id());
        assertEquals("binding", hits.get(1).sourceTag());
    }

    @Test
    void clearAndBatchFillRebuildsAcrossDimensionChange() {
        String tblPath = VectorClassPaths.vectorTable("vector-Order-notes-" + domainA);
        backend.upsertVector(domainA, tblPath, VectorClassPaths.VECTOR_RESOURCE_ATTR, "r-1", new float[]{1f, 0f, 0f, 0f});
        backend.upsertVector(domainA, tblPath, VectorClassPaths.VECTOR_RESOURCE_ATTR, "r-2", new float[]{0f, 1f, 0f, 0f});

        // Simulate embedding model switch from 4-dim to 8-dim
        backend.clearVectors(domainA, tblPath, VectorClassPaths.VECTOR_RESOURCE_ATTR);
        backend.batchFillVectors(domainA, tblPath, VectorClassPaths.VECTOR_RESOURCE_ATTR, Map.of(
                "r-1", new float[]{0f, 1f, 0f, 0f, 0f, 0f, 0f, 0f},
                "r-2", new float[]{1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f}
        ));

        List<VectorMatch> hits = backend.search(domainA, tblPath, VectorClassPaths.VECTOR_RESOURCE_ATTR,
                new float[]{1f, 0f, 0f, 0f, 0f, 0f, 0f, 0f}, 2, null);
        assertEquals(2, hits.size());
        assertEquals("r-2", hits.get(0).id());
        assertEquals(0.0, hits.get(0).distance(), 1e-4);
    }
}
