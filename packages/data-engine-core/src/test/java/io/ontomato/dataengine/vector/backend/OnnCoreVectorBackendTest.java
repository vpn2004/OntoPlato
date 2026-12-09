package io.ontomato.dataengine.vector.backend;

import io.onncore.client.DistanceMetric;
import io.onncore.client.OnnClient;
import io.onncore.client.OnnDomainClient;
import io.onncore.client.OnnOntologyClient;
import io.onncore.client.OnnVectorClient;
import io.onncore.client.VectorHit;
import io.onncore.client.proto.v1.MultiVectorTargetPb;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OnnCoreVectorBackendTest {

    @Test
    void rejectsUnknownBackendOrBlankTargetFailClosed() {
        VectorBackendProperties unknown = new VectorBackendProperties();
        unknown.setBackend("unknown");
        assertThrows(IllegalArgumentException.class, unknown::validate);

        VectorBackendProperties blankTarget = new VectorBackendProperties();
        blankTarget.setBackend("onn-core");
        blankTarget.getOnnCore().setTarget("   ");
        assertThrows(IllegalArgumentException.class, blankTarget::validate);

        VectorBackendProperties invalidTimeout = new VectorBackendProperties();
        invalidTimeout.setBackend("onn-core");
        invalidTimeout.getOnnCore().setRequestTimeoutSeconds(0);
        assertThrows(IllegalArgumentException.class, invalidTimeout::validate);
    }

    @Test
    void defaultsToOnnCoreBackendAndValidates() {
        VectorBackendProperties props = new VectorBackendProperties();
        assertTrue(props.isOnnCore());
        assertFalse(props.isPgVector());
        assertDoesNotThrow(props::validate);

        props.setBackend("pgvector");
        assertTrue(props.isPgVector());
        assertFalse(props.isOnnCore());
        assertDoesNotThrow(props::validate);
    }

    @Test
    void normalizesRegularAndSandboxClassPathsWithoutCollision() {
        String regular = VectorClassPaths.vectorResource("/org/Employee", "bio_text");
        String sandbox = VectorClassPaths.vectorSandbox("vector-_org_Employee-bio_text-d1_ab12cd34_v01");

        assertTrue(regular.startsWith("/_sys/vec_res/"));
        assertTrue(sandbox.startsWith("/_sys/vec_sbx/"));
        assertNotEquals(regular, sandbox);
        assertFalse(regular.contains("//"));
        assertFalse(sandbox.contains("//"));
        assertEquals("dom-2", VectorClassPaths.extractDomainFromVectorTable("vector-Order-notes-dom-2"));
        assertEquals("550e8400-e29b-41d4-a716-446655440000",
                VectorClassPaths.extractDomainFromVectorTable("vector-_org_Emp-bio-550e8400-e29b-41d4-a716-446655440000_ab12cd34_v01"));
    }

    @Test
    void parsesVectorTextAndSafelyReturnsNullOnBlankOrMalformedInput() {
        float[] parsed = VectorClassPaths.parseVectorText("[0.1, -0.25, 3.0]");
        assertNotNull(parsed);
        assertEquals(3, parsed.length);
        assertEquals(0.1f, parsed[0], 1e-6f);
        assertEquals(-0.25f, parsed[1], 1e-6f);
        assertEquals(3.0f, parsed[2], 1e-6f);

        assertNull(VectorClassPaths.parseVectorText(null));
        assertNull(VectorClassPaths.parseVectorText(""));
        assertNull(VectorClassPaths.parseVectorText("[]"));
        assertNull(VectorClassPaths.parseVectorText("not-a-vector"));
    }

    @Test
    void searchesWithL2MetricAndEnsuresDomainSchemaOnce() {
        OnnClient client = mock(OnnClient.class);
        OnnDomainClient domainClient = mock(OnnDomainClient.class);
        OnnOntologyClient ontologyClient = mock(OnnOntologyClient.class);
        OnnVectorClient vectorClient = mock(OnnVectorClient.class);

        when(client.forDomain("domain-a")).thenReturn(domainClient);
        when(domainClient.ontology()).thenReturn(ontologyClient);
        when(domainClient.vector()).thenReturn(vectorClient);
        when(vectorClient.search(
                eq(VectorClassPaths.KNOWLEDGE),
                eq(VectorClassPaths.KNOWLEDGE_ATTR),
                any(float[].class),
                eq(5),
                eq(DistanceMetric.L2),
                isNull(),
                isNull(),
                isNull()
        )).thenReturn(List.of(
                new VectorHit("k1", VectorClassPaths.KNOWLEDGE, "", 0.12, 0.89, "l2", "", "", "domain-a"),
                new VectorHit("k2", VectorClassPaths.KNOWLEDGE, "", 0.45, 0.68, "l2", "", "", "domain-a")
        ));

        OnnCoreVectorStoreBackend backend = new OnnCoreVectorStoreBackend(client);
        backend.upsertVector("domain-a", VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR, "k1", new float[]{1f, 0f});
        backend.upsertVector("domain-a", VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR, "k2", new float[]{0f, 1f});

        verify(client, times(1)).createNamespace(eq("domain-a"), anyString());
        verify(ontologyClient, times(1)).upsertClassJson(contains("\"vectorMetric\":\"l2\""));
        verify(ontologyClient, times(2)).upsertInstance(eq(VectorClassPaths.KNOWLEDGE), anyString(), isNull(), anyMap());

        List<VectorMatch> hits = backend.search("domain-a", VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR, new float[]{1f, 0f}, 5, null);
        assertEquals(2, hits.size());
        assertEquals("k1", hits.get(0).id());
        assertEquals(0.12, hits.get(0).distance(), 1e-6);
        assertEquals("k2", hits.get(1).id());
    }

    @Test
    void delegatesMultiSearchWithL2MetricAndTargets() {
        OnnClient client = mock(OnnClient.class);
        OnnDomainClient domainClient = mock(OnnDomainClient.class);
        OnnVectorClient vectorClient = mock(OnnVectorClient.class);

        when(client.forDomain("domain-a")).thenReturn(domainClient);
        when(domainClient.vector()).thenReturn(vectorClient);
        when(vectorClient.multiSearch(any(float[].class), eq(10), eq(DistanceMetric.L2), eq(1.5), anyList()))
                .thenReturn(List.of(
                        new VectorHit("m1", VectorClassPaths.METRIC_VIEW, "metric", 0.2, 0.83, "l2", "", "", "domain-a"),
                        new VectorHit("b1", VectorClassPaths.METRIC_VIEW_BINDING, "binding", 0.3, 0.76, "l2", "", "", "domain-a")
                ));

        OnnCoreVectorStoreBackend backend = new OnnCoreVectorStoreBackend(client);
        List<VectorMatch> hits = backend.multiSearch(
                "domain-a",
                new float[]{1f, 2f},
                10,
                1.5,
                List.of(
                        new VectorStoreBackend.MultiSearchTarget(VectorClassPaths.METRIC_VIEW, VectorClassPaths.METRIC_ATTR, "metric", 1.0),
                        new VectorStoreBackend.MultiSearchTarget(VectorClassPaths.METRIC_VIEW_BINDING, VectorClassPaths.METRIC_ATTR, "binding", 1.0)
                ));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<MultiVectorTargetPb>> captor = ArgumentCaptor.forClass(List.class);
        verify(vectorClient).multiSearch(any(float[].class), eq(10), eq(DistanceMetric.L2), eq(1.5), captor.capture());
        assertEquals(2, captor.getValue().size());
        assertEquals("metric", captor.getValue().get(0).getSourceTag());
        assertEquals("binding", captor.getValue().get(1).getSourceTag());
        assertEquals(2, hits.size());
        assertEquals("m1", hits.get(0).id());
        assertEquals("binding", hits.get(1).sourceTag());
    }
}
