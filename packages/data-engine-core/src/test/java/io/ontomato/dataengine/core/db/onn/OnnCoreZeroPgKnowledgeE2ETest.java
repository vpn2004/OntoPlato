package io.ontomato.dataengine.core.db.onn;

import io.onncore.client.OnnClient;
import io.ontomato.dataengine.dao.KnowledgeDao;
import io.ontomato.dataengine.dao.KnowledgeEntity;
import io.ontomato.dataengine.service.ai.EmbeddingService;
import io.ontomato.dataengine.service.vector.VectorRetrievalGate;
import io.ontomato.dataengine.vector.backend.OnnCoreVectorStoreBackend;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Zero-PostgreSQL live E2E test: runs {@link KnowledgeDao} end-to-end with BOTH relational metadata
 * (via {@link OnnCoreSqliteDataSource}) and L2 vector search (via {@link OnnCoreVectorStoreBackend})
 * served exclusively by a single ONN-Core v16.0.1 gRPC process.
 */
@EnabledIfEnvironmentVariable(named = "ONTOMATO_ONN_LIVE_TEST", matches = "true")
class OnnCoreZeroPgKnowledgeE2ETest {

    private static OnnClient client;
    private static OnnCoreSqliteDataSource dataSource;
    private static OnnCoreVectorStoreBackend vectorBackend;

    @BeforeAll
    static void setUp() {
        String target = System.getenv().getOrDefault("ONN_CORE_GRPC_TARGET", "127.0.0.1:19090");
        String token = System.getenv().getOrDefault("ONN_CORE_GATEWAY_TOKEN", "");
        OnnClient.Builder builder = OnnClient.builder(target).plaintext(true).defaultTimeoutSeconds(15);
        if (!token.isBlank()) {
            builder.gatewayToken(token);
        }
        client = builder.build();
        assertEquals("ready", client.readyz().getStatus());
        String dbName = "datarag_zeropg_" + UUID.randomUUID().toString().substring(0, 8);
        dataSource = new OnnCoreSqliteDataSource(client, dbName, false);
        vectorBackend = new OnnCoreVectorStoreBackend(client);
    }

    @AfterAll
    static void tearDown() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    void knowledgeDaoRunsCompletelyWithoutPostgres() {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        EmbeddingService embeddingService = mock(EmbeddingService.class);
        VectorRetrievalGate gate = mock(VectorRetrievalGate.class);
        when(gate.read(anyString(), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        when(gate.write(anyString(), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());

        String domainId = "zeropg-dom-" + UUID.randomUUID().toString().substring(0, 6);
        when(embeddingService.embedding("sales policy", domainId)).thenReturn(new float[] { 1f, 0f, 0f, 0f });
        when(embeddingService.embedding("draft secret", domainId)).thenReturn(new float[] { 0.99f, 0.01f, 0f, 0f });
        when(embeddingService.embedding("shipping guide", domainId)).thenReturn(new float[] { 0f, 1f, 0f, 0f });
        when(embeddingService.embedding("query sales", domainId)).thenReturn(new float[] { 1f, 0f, 0f, 0f });

        KnowledgeDao dao = new KnowledgeDao();
        ReflectionTestUtils.setField(dao, "jdbcTemplate", jdbcTemplate);
        ReflectionTestUtils.setField(dao, "embeddingService", embeddingService);
        ReflectionTestUtils.setField(dao, "retrievalGate", gate);
        ReflectionTestUtils.setField(dao, "vectorBackend", vectorBackend);

        // 1. Initialize table in ONN-Core embedded SQLite (zero Postgres!)
        dao.initIndex();

        // 2. Insert published & draft rows
        dao.insertKnowledge("k-sales", domainId, "Sales Policy", "sales policy", List.of("sales"), 0, 1, new Date());
        dao.insertKnowledge("k-draft", domainId, "Draft Secret", "draft secret", List.of("draft"), 0, 0, new Date());
        dao.insertKnowledge("k-ship", domainId, "Shipping Guide", "shipping guide", List.of("ops"), 0, 1, new Date());

        assertEquals(3, dao.countDomainRows(domainId));
        assertEquals(0, dao.countDomainPending(domainId));

        // 3. Vector recall must exclude draft (status=0) and rank k-sales before k-ship
        List<KnowledgeEntity> hits = dao.findKnowledge("query sales", 5, domainId);
        assertEquals(2, hits.size());
        assertEquals("k-sales", hits.get(0).getKnowledgeID());
        assertEquals("k-ship", hits.get(1).getKnowledgeID());

        // 4. Clear + pending + refill rebuild cycle
        dao.clearDomainVectors(domainId);
        assertEquals(3, dao.countDomainPending(domainId));
        dao.fillDomainVector("k-sales", new float[] { 1f, 0f, 0f, 0f });
        assertEquals(2, dao.countDomainPending(domainId));

        // 5. Delete syncs both SQLite and ONN-Core vector store
        dao.deleteKnowledge("k-sales", domainId);
        assertEquals(2, dao.countDomainRows(domainId));
    }
}
