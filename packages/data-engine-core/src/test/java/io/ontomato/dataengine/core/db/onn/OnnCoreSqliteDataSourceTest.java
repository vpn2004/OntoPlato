package io.ontomato.dataengine.core.db.onn;

import io.onncore.client.OnnClient;
import io.onncore.client.OnnSqlClient;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
}
