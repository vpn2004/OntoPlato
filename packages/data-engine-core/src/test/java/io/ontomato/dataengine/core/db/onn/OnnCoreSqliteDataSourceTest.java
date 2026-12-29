package io.ontomato.dataengine.core.db.onn;

import io.onncore.client.OnnClient;
import io.onncore.client.OnnSqlClient;
import io.ontomato.dataengine.core.db.jdbc.JdbcProps;
import io.ontomato.dataengine.dataAdapter.DataAdapterConnection;
import io.ontomato.dataengine.episteme.EpistemeSchema;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OnnCoreSqliteDataSourceTest {

    @Test
    void preparedStatementBatchUpdateExecutesEachRowAndReturnsCounts() {
        OnnClient client = mock(OnnClient.class);
        OnnSqlClient sqlClient = mock(OnnSqlClient.class);
        when(client.sql("test_db")).thenReturn(sqlClient);
        when(sqlClient.exec(anyString(), any(Object[].class))).thenReturn(new OnnSqlClient.SqlExecResult(1, 0));

        OnnCoreSqliteDataSource ds = new OnnCoreSqliteDataSource(client, "test_db", false);
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        int[] counts = jdbc.batchUpdate(
                "INSERT INTO product_reference (domain_id, source_id, target_id) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                List.of(
                        new Object[] { "d1", "p1", "t1" },
                        new Object[] { "d1", "p1", "t2" }
                ));

        assertArrayEquals(new int[] { 1, 1 }, counts);
        verify(sqlClient, times(2)).exec(anyString(), any(Object[].class));
    }

    @Test
    void statementBatchUpdateExecutesStatementsAndReturnsCounts() {
        OnnClient client = mock(OnnClient.class);
        OnnSqlClient sqlClient = mock(OnnSqlClient.class);
        when(client.sql("test_db")).thenReturn(sqlClient);
        when(sqlClient.exec(anyString(), any(Object[].class))).thenReturn(new OnnSqlClient.SqlExecResult(1, 0));

        OnnCoreSqliteDataSource ds = new OnnCoreSqliteDataSource(client, "test_db", false);
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        int[] counts = jdbc.batchUpdate(
                "DELETE FROM product_reference WHERE source_id = 'a'",
                "DELETE FROM product_reference WHERE source_id = 'b'");

        assertArrayEquals(new int[] { 1, 1 }, counts);
        verify(sqlClient, times(2)).exec(anyString(), any(Object[].class));
    }

    @Test
    void driverManagerConnectsWithCurrentSchemaForEpistemeZeroPgRouting() throws Exception {
        OnnClient client = mock(OnnClient.class);
        OnnSqlClient sqlClient = mock(OnnSqlClient.class);
        when(client.sql("test_episteme_db")).thenReturn(sqlClient);
        java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("id", "sp-1");
        row.put("title", "默认知识空间");
        when(sqlClient.queryForList(anyString(), any(Object[].class)))
                .thenReturn(List.of(row));

        try (OnnCoreSqliteDataSource ds = new OnnCoreSqliteDataSource(client, "test_episteme_db", false)) {
            JdbcProps props = new JdbcProps();
            props.setBackend("onn-core");
            props.setOnnDbName("test_episteme_db");

            DataAdapterConnection connCfg = EpistemeSchema.connection(props, "episteme_79bf45276d0802e10e841450");
            assertTrue(connCfg.get("url").startsWith("jdbc:onn-sqlite:test_episteme_db?currentSchema=episteme_79bf45276d0802e10e841450"));

            try (Connection conn = DriverManager.getConnection(connCfg.get("url"), connCfg.get("user"), connCfg.get("password"));
                 PreparedStatement ps = conn.prepareStatement("SELECT \"v0\".\"id\", \"v0\".\"title\" FROM \"episteme_space\" AS \"v0\"");
                 ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("sp-1", rs.getObject(1));
                assertEquals("默认知识空间", rs.getObject(2));
                assertFalse(rs.next());
            }

            verify(sqlClient).queryForList(
                    argThat(sql -> sql.contains("\"episteme_79bf45276d0802e10e841450__episteme_space\"")),
                    any(Object[].class));
        }
    }
}
