package io.ontomato.dataengine.dao;

import io.ontomato.dataengine.bean.action.Action;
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

class ActionDaoOnnBackendTest {

    private JdbcTemplate jdbcTemplate;
    private EmbeddingService embeddingService;
    private VectorRetrievalGate retrievalGate;
    private VectorStoreBackend vectorBackend;
    private ActionDao dao;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        embeddingService = mock(EmbeddingService.class);
        retrievalGate = mock(VectorRetrievalGate.class);
        vectorBackend = mock(VectorStoreBackend.class);
        when(vectorBackend.isOnnCore()).thenReturn(true);
        when(retrievalGate.read(anyString(), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        when(retrievalGate.write(anyString(), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());

        dao = new ActionDao();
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
    @SuppressWarnings("unchecked")
    void findAppliesMinScoreThresholdAndPreservesL2Order() {
        when(embeddingService.embedding("approve order", "dom-1")).thenReturn(new float[]{1f, 0f});
        when(vectorBackend.search(eq("dom-1"), eq(VectorClassPaths.ACTION), eq(VectorClassPaths.ACTION_ATTR),
                any(float[].class), anyInt(), isNull()))
                .thenReturn(List.of(
                        new VectorMatch("act-close", VectorClassPaths.ACTION, "", 0.1),  // score ~ 0.909
                        new VectorMatch("act-far", VectorClassPaths.ACTION, "", 9.0)     // score = 0.1
                ));

        Action close = new Action();
        close.setId("act-close");
        Action far = new Action();
        far.setId("act-far");
        when(jdbcTemplate.query(contains("status = ?"), any(PreparedStatementSetter.class), any(RowMapper.class)))
                .thenReturn(List.<Object[]>of(new Object[]{far, "fn-2"}, new Object[]{close, "fn-1"}));

        List<Object[]> hits = dao.find("approve order", "Order", 10, 0.5, "dom-1");
        assertEquals(1, hits.size());
        assertEquals("act-close", ((Action) hits.get(0)[0]).getId());
        assertEquals("fn-1", hits.get(0)[1]);
    }

    @Test
    void deleteAndClearDomainSyncToOnnCore() {
        when(jdbcTemplate.queryForList(contains("DELETE FROM action"), eq(String.class), eq("act-1")))
                .thenReturn(List.of("dom-1"));

        dao.delete("act-1");
        verify(vectorBackend).deleteVector("dom-1", VectorClassPaths.ACTION, "act-1");

        dao.clearDomainVectors("dom-1");
        verify(vectorBackend).clearVectors("dom-1", VectorClassPaths.ACTION, VectorClassPaths.ACTION_ATTR);
        verify(jdbcTemplate).update(contains("SET vector_dims = NULL"), eq("dom-1"));
    }

    @Test
    void indexDraftOnlyIndexesPendingMatchingBrief() {
        float[] vec = new float[]{0.3f, 0.4f};
        when(jdbcTemplate.queryForList(contains("vector_dims IS NULL"), eq(String.class), eq("act-d"), anyString()))
                .thenReturn(List.of("act-d"));
        when(embeddingService.embedding(anyString(), eq("dom-1"))).thenReturn(vec);
        when(jdbcTemplate.update(contains("SET vector_dims = ?"), eq(2), eq("act-d"), anyString()))
                .thenReturn(1);

        dao.indexDraft("act-d", "dom-1", "Draft", "Desc");
        verify(vectorBackend).upsertVector("dom-1", VectorClassPaths.ACTION, VectorClassPaths.ACTION_ATTR, "act-d", vec);
    }

    @Test
    void fillDomainVectorUpdatesPendingRowAndUpsertsToOnnCore() {
        float[] vec = new float[]{0.2f, 0.8f};
        when(jdbcTemplate.queryForList(contains("RETURNING domain_id"), eq(String.class), eq("brief\n"), eq(2), eq("act-9")))
                .thenReturn(List.of("dom-9"));

        dao.fillDomainVector("act-9", "brief\n", vec);
        verify(vectorBackend).upsertVector("dom-9", VectorClassPaths.ACTION, VectorClassPaths.ACTION_ATTR, "act-9", vec);
    }
}
