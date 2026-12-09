package io.ontomato.dataengine.dao;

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

import java.sql.Timestamp;
import java.util.Date;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KnowledgeDaoOnnBackendTest {

    private JdbcTemplate jdbcTemplate;
    private EmbeddingService embeddingService;
    private VectorRetrievalGate retrievalGate;
    private VectorStoreBackend vectorBackend;
    private KnowledgeDao dao;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        embeddingService = mock(EmbeddingService.class);
        retrievalGate = mock(VectorRetrievalGate.class);
        vectorBackend = mock(VectorStoreBackend.class);
        when(vectorBackend.isOnnCore()).thenReturn(true);
        when(retrievalGate.read(anyString(), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        when(retrievalGate.write(anyString(), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());

        dao = new KnowledgeDao();
        ReflectionTestUtils.setField(dao, "jdbcTemplate", jdbcTemplate);
        ReflectionTestUtils.setField(dao, "embeddingService", embeddingService);
        ReflectionTestUtils.setField(dao, "retrievalGate", retrievalGate);
        ReflectionTestUtils.setField(dao, "vectorBackend", vectorBackend);
    }

    @Test
    void initIndexSkipsPgVectorExtensionWhenOnnCoreEnabled() {
        dao.initIndex();
        verify(jdbcTemplate, never()).execute(contains("CREATE EXTENSION"));
        verify(jdbcTemplate, atLeastOnce()).execute(contains("vector_dims INTEGER"));
    }

    @Test
    void insertKnowledgeWritesMetadataAndUpsertsOnnVector() {
        float[] vec = new float[]{0.5f, 0.25f};
        when(embeddingService.embedding("hello knowledge", "dom-1")).thenReturn(vec);
        when(jdbcTemplate.update(contains("vector_dims"), any(), any(), any(), any(), any(), any(), any(), any(), eq(2)))
                .thenReturn(1);

        dao.insertKnowledge("k-1", "dom-1", "Title", "hello knowledge", List.of("tag1"), 0, 1, new Date());

        verify(vectorBackend).upsertVector("dom-1", VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR, "k-1", vec);
    }

    @Test
    void insertDomainConfigParsesVectorTextAndUpsertsToOnnCore() {
        when(jdbcTemplate.update(contains("vector_dims"), any(), any(), any(), any(), any(), any(), any(), any(), eq(2)))
                .thenReturn(1);

        dao.insertDomainConfig("k-2", "dom-1", "Title", "Text", List.of(), 0, 1,
                new Timestamp(System.currentTimeMillis()), "[1.0, -2.0]");

        verify(vectorBackend).upsertVector(eq("dom-1"), eq(VectorClassPaths.KNOWLEDGE),
                eq(VectorClassPaths.KNOWLEDGE_ATTR), eq("k-2"), argThat(v -> v.length == 2 && v[0] == 1.0f && v[1] == -2.0f));
    }

    @Test
    @SuppressWarnings("unchecked")
    void findKnowledgePreservesOnnCoreOrderAndFiltersPublishedRowsViaPg() {
        when(embeddingService.embedding("q", "dom-1")).thenReturn(new float[]{1f, 0f});
        when(vectorBackend.search(eq("dom-1"), eq(VectorClassPaths.KNOWLEDGE), eq(VectorClassPaths.KNOWLEDGE_ATTR),
                any(float[].class), anyInt(), isNull()))
                .thenReturn(List.of(
                        new VectorMatch("k-draft", VectorClassPaths.KNOWLEDGE, "", 0.05),
                        new VectorMatch("k-best", VectorClassPaths.KNOWLEDGE, "", 0.10),
                        new VectorMatch("k-second", VectorClassPaths.KNOWLEDGE, "", 0.30)
                ));

        KnowledgeEntity best = new KnowledgeEntity();
        best.setKnowledgeID("k-best");
        best.setKnowledgeTitle("Best");
        KnowledgeEntity second = new KnowledgeEntity();
        second.setKnowledgeID("k-second");
        second.setKnowledgeTitle("Second");

        // Return in reverse order from PG to verify OnnCore L2 distance order is preserved.
        when(jdbcTemplate.query(contains("status = 1"), any(PreparedStatementSetter.class), any(RowMapper.class)))
                .thenReturn(List.of(second, best));

        List<KnowledgeEntity> result = dao.findKnowledge("q", 2, "dom-1");
        assertEquals(2, result.size());
        assertEquals("k-best", result.get(0).getKnowledgeID());
        assertEquals("k-second", result.get(1).getKnowledgeID());
    }

    @Test
    void deleteKnowledgeAndClearDomainVectorsSyncToOnnCore() {
        when(jdbcTemplate.update(contains("DELETE FROM knowledgeindex"), eq("k-1"), eq("dom-1"))).thenReturn(1);
        dao.deleteKnowledge("k-1", "dom-1");
        verify(vectorBackend).deleteVector("dom-1", VectorClassPaths.KNOWLEDGE, "k-1");

        dao.clearDomainVectors("dom-1");
        verify(vectorBackend).clearVectors("dom-1", VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR);
        verify(jdbcTemplate).update(contains("SET vector_dims = NULL"), eq("dom-1"));
    }

    @Test
    void fillDomainVectorUpdatesPendingRowAndUpsertsToReturnedDomain() {
        float[] vec = new float[]{0.1f, 0.2f, 0.3f};
        when(jdbcTemplate.queryForList(contains("RETURNING domain_id"), eq(String.class), eq(3), eq("k-9")))
                .thenReturn(List.of("dom-9"));

        dao.fillDomainVector("k-9", vec);
        verify(vectorBackend).upsertVector("dom-9", VectorClassPaths.KNOWLEDGE, VectorClassPaths.KNOWLEDGE_ATTR, "k-9", vec);
    }
}
