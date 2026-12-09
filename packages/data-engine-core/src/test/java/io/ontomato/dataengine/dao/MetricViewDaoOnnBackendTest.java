package io.ontomato.dataengine.dao;

import io.ontomato.dataengine.service.MetricRecall;
import io.ontomato.dataengine.service.ai.EmbeddingService;
import io.ontomato.dataengine.service.vector.VectorRetrievalGate;
import io.ontomato.dataengine.vector.backend.VectorClassPaths;
import io.ontomato.dataengine.vector.backend.VectorMatch;
import io.ontomato.dataengine.vector.backend.VectorStoreBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MetricViewDaoOnnBackendTest {

    private JdbcTemplate jdbcTemplate;
    private EmbeddingService embeddingService;
    private VectorRetrievalGate retrievalGate;
    private VectorStoreBackend vectorBackend;
    private MetricViewDao dao;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        embeddingService = mock(EmbeddingService.class);
        retrievalGate = mock(VectorRetrievalGate.class);
        vectorBackend = mock(VectorStoreBackend.class);
        when(vectorBackend.isOnnCore()).thenReturn(true);
        when(retrievalGate.read(anyString(), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        when(retrievalGate.write(anyString(), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());

        dao = new MetricViewDao();
        ReflectionTestUtils.setField(dao, "jdbcTemplate", jdbcTemplate);
        ReflectionTestUtils.setField(dao, "embeddingService", embeddingService);
        ReflectionTestUtils.setField(dao, "retrievalGate", retrievalGate);
        ReflectionTestUtils.setField(dao, "vectorBackend", vectorBackend);
    }

    @Test
    void schemaSkipsPgVectorExtensionWhenOnnCoreEnabled() {
        MetricViewSchema schema = new MetricViewSchema(jdbcTemplate);
        ReflectionTestUtils.setField(schema, "vectorBackend", vectorBackend);
        schema.initialize();

        verify(jdbcTemplate, never()).execute(contains("CREATE EXTENSION"));
        verify(jdbcTemplate, atLeast(2)).execute(contains("vector_dims INTEGER"));
    }

    @Test
    void deleteCascadesBindingVectorsInOnnCore() {
        when(jdbcTemplate.queryForList(contains("SELECT id FROM metric_view_binding"), eq(String.class), eq("m-1")))
                .thenReturn(List.of("b-1", "b-2"));
        when(jdbcTemplate.update(contains("DELETE FROM metric_view"), eq("m-1"), eq("dom-1"))).thenReturn(1);

        dao.delete("m-1", "dom-1");

        verify(vectorBackend).deleteVectors("dom-1", VectorClassPaths.METRIC_VIEW_BINDING, List.of("b-1", "b-2"));
        verify(vectorBackend).deleteVector("dom-1", VectorClassPaths.METRIC_VIEW, "m-1");
    }

    @Test
    @SuppressWarnings("unchecked")
    void recallMergesMetricAndBindingMatchesWithDeterministicOrderingAndMaxDistanceCutoff() {
        when(embeddingService.embedding("revenue by region", "dom-1")).thenReturn(new float[]{1f, 0f});
        when(vectorBackend.multiSearch(eq("dom-1"), any(float[].class), anyInt(), eq(1.0), anyList()))
                .thenReturn(List.of(
                        new VectorMatch("b-1", VectorClassPaths.METRIC_VIEW_BINDING, "binding", 0.2),
                        new VectorMatch("m-1", VectorClassPaths.METRIC_VIEW, "metric", 0.2),
                        new VectorMatch("m-too-far", VectorClassPaths.METRIC_VIEW, "metric", 1.5),
                        new VectorMatch("m-unpublished", VectorClassPaths.METRIC_VIEW, "metric", 0.05)
                ));

        // PG validates published + READ function for metrics
        when(jdbcTemplate.query(contains("FROM metric_view m"), any(PreparedStatementSetter.class), any(RowMapper.class)))
                .thenReturn(List.of("m-1"));
        // PG validates published + READ function for bindings and resolves (binding_id -> metric_view_id)
        when(jdbcTemplate.query(contains("FROM metric_view_binding b"), any(PreparedStatementSetter.class), any(RowMapper.class)))
                .thenReturn(List.<Object[]>of(new Object[]{"b-1", "m-1"}));

        List<MetricRecall> results = dao.recall("revenue by region", "dom-1", 1.0, 10);
        assertEquals(2, results.size());
        // Same distance 0.2 & same metricId m-1 => bindingId NULLS FIRST
        assertEquals("m-1", results.get(0).metricId());
        assertNull(results.get(0).bindingId());
        assertEquals(0.2, results.get(0).distance(), 1e-6);

        assertEquals("m-1", results.get(1).metricId());
        assertEquals("b-1", results.get(1).bindingId());
        assertEquals(0.2, results.get(1).distance(), 1e-6);
    }

    @Test
    void clearDomainVectorsClearsBothMetricAndBindingCollections() {
        dao.clearDomainVectors("dom-1");
        verify(vectorBackend).clearVectors("dom-1", VectorClassPaths.METRIC_VIEW, VectorClassPaths.METRIC_ATTR);
        verify(vectorBackend).clearVectors("dom-1", VectorClassPaths.METRIC_VIEW_BINDING, VectorClassPaths.METRIC_ATTR);
        verify(jdbcTemplate).update(contains("UPDATE metric_view SET vector_dims=NULL"), eq("dom-1"));
        verify(jdbcTemplate).update(contains("UPDATE metric_view_binding SET vector_dims=NULL"), eq("dom-1"));
    }
}
