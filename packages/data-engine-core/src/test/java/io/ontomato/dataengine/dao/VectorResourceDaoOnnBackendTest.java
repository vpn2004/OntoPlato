package io.ontomato.dataengine.dao;

import io.ontomato.dataengine.bean.VectorResource;
import io.ontomato.dataengine.migration.VectorResourceIndexMigration;
import io.ontomato.dataengine.service.ai.EmbeddingService;
import io.ontomato.dataengine.service.vector.VectorRetrievalGate;
import io.ontomato.dataengine.vector.backend.VectorClassPaths;
import io.ontomato.dataengine.vector.backend.VectorMatch;
import io.ontomato.dataengine.vector.backend.VectorStoreBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class VectorResourceDaoOnnBackendTest {

    private JdbcTemplate jdbcTemplate;
    private EmbeddingService embeddingService;
    private VectorRetrievalGate retrievalGate;
    private VectorStoreBackend vectorBackend;
    private VectorResourceDao dao;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        jdbcTemplate = mock(JdbcTemplate.class);
        embeddingService = mock(EmbeddingService.class);
        retrievalGate = mock(VectorRetrievalGate.class);
        vectorBackend = mock(VectorStoreBackend.class);
        when(vectorBackend.isOnnCore()).thenReturn(true);
        when(retrievalGate.read(anyString(), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        when(retrievalGate.write(anyString(), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());

        dao = new VectorResourceDao();
        ReflectionTestUtils.setField(dao, "jdbcTemplate", jdbcTemplate);
        ReflectionTestUtils.setField(dao, "embeddingService", embeddingService);
        ReflectionTestUtils.setField(dao, "retrievalGate", retrievalGate);
        ReflectionTestUtils.setField(dao, "vectorBackend", vectorBackend);
        ReflectionTestUtils.setField(dao, "dirName", tempDir.toAbsolutePath().toString());
    }

    @Test
    void indexMigrationIsNoOpWhenOnnCoreEnabled() {
        VectorResourceIndexMigration migration = new VectorResourceIndexMigration();
        ReflectionTestUtils.setField(migration, "vectorResourceDao", dao);
        ReflectionTestUtils.setField(migration, "vectorBackend", vectorBackend);
        migration.run();
        verify(jdbcTemplate, never()).queryForList(anyString(), eq(String.class));
    }

    @Test
    void insertFailureInOnnCoreRollsBackWrittenDiskFile() throws Exception {
        VectorResource res = new VectorResource();
        res.setClassName("Order");
        res.setAttrName("notes");
        res.setObjectId("obj-1");
        res.setContent("important delivery note");

        when(jdbcTemplate.update(contains("vector_dims"), any(), any(), any(), any(), any(), any(), any(), eq(2)))
                .thenReturn(1);
        doThrow(new RuntimeException("onn-core unavailable"))
                .when(vectorBackend).upsertVector(eq("dom-1"), anyString(), eq(VectorClassPaths.VECTOR_RESOURCE_ATTR), anyString(), any());

        assertThrows(RuntimeException.class, () -> dao.insert(
                res,
                new ByteArrayInputStream("file-body".getBytes(StandardCharsets.UTF_8)),
                "txt",
                "dom-1",
                new float[]{1f, 2f}));

        // Verify no orphan file remains on disk
        Path indexDir = tempDir.resolve("vector-Order-notes-dom-1");
        if (Files.exists(indexDir)) {
            try (var stream = Files.list(indexDir)) {
                assertEquals(0, stream.count(), "Orphan file should be rolled back on ONN-Core failure");
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void findDelegatesToOnnCoreAndPreservesL2Order() {
        String indexName = "vector-Order-notes-dom-1";
        String classPath = VectorClassPaths.vectorTable(indexName);

        when(embeddingService.embedding(anyString(), eq("dom-1"))).thenReturn(new float[]{1f, 0f});
        when(vectorBackend.search(eq("dom-1"), eq(classPath), eq(VectorClassPaths.VECTOR_RESOURCE_ATTR),
                any(float[].class), eq(2), isNull()))
                .thenReturn(List.of(
                        new VectorMatch("id-1", classPath, "", 0.05),
                        new VectorMatch("id-2", classPath, "", 0.25)
                ));

        VectorResource r1 = new VectorResource();
        r1.setId("id-1");
        r1.setContent("first");
        VectorResource r2 = new VectorResource();
        r2.setId("id-2");
        r2.setContent("second");

        // Return reversed from PG to verify ONN-Core order wins
        when(jdbcTemplate.query(contains("WHERE id = ANY(?)"), any(PreparedStatementSetter.class), any(RowMapper.class)))
                .thenReturn(List.of(r2, r1));

        List<VectorResource> hits = dao.find("query text", 2, "Order", "notes", "dom-1");
        assertEquals(2, hits.size());
        assertEquals("id-1", hits.get(0).getId());
        assertEquals("id-2", hits.get(1).getId());
    }

    @Test
    void clearTableVectorsAndFillTableVectorSyncToOnnCore() {
        String indexName = "vector-Order-notes-dom-2";
        String classPath = VectorClassPaths.vectorTable(indexName);

        dao.clearTableVectors(indexName);
        verify(vectorBackend).clearVectors("dom-2", classPath, VectorClassPaths.VECTOR_RESOURCE_ATTR);
        verify(jdbcTemplate).execute(contains("SET vector_dims = NULL"));

        float[] vec = new float[]{0.5f, 0.5f, 0.5f};
        when(jdbcTemplate.update(contains("SET vector_dims = ?"), eq(3), eq("id-9"))).thenReturn(1);
        dao.fillTableVector(indexName, "id-9", vec);
        verify(vectorBackend).upsertVector("dom-2", classPath, VectorClassPaths.VECTOR_RESOURCE_ATTR, "id-9", vec);
    }
}
