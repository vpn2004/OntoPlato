package io.ontomato.dataengine.migration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class RetireDanglingCapabilityGrantsMigrationTest {
    @Test
    void skipsWhenObjectPolicyGrantTableDoesNotExist() {
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, "object_policy_grant"))
                .thenReturn(false);

        var migration = new RetireDanglingCapabilityGrantsMigration(jdbc);
        assertEquals(RetireDanglingCapabilityGrantsMigration.ID, migration.id());
        migration.run();

        verify(jdbc, never()).update(anyString(), anyString());
    }

    @Test
    void retiresDanglingGrantsForEveryPresentCapabilityTable() {
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(eq("SELECT to_regclass(?) IS NOT NULL"), eq(Boolean.class), anyString()))
                .thenReturn(true);
        when(jdbc.update(anyString(), anyString())).thenReturn(1);

        new RetireDanglingCapabilityGrantsMigration(jdbc).run();

        verify(jdbc).update(contains("FROM action a"), eq("ACTION"));
        verify(jdbc).update(contains("FROM metric_view m"), eq("METRIC"));
        verify(jdbc).update(contains("OPERATION_READ"), eq("READ_FUNCTION"));
        verify(jdbc).update(contains("OPERATION_WRITE"), eq("WRITE_FUNCTION"));
        verify(jdbc).update(contains("FROM workflow w"), eq("WORKFLOW"));
        verify(jdbc).update(contains("FROM trigger_def t"), eq("TRIGGER"));
    }
}
