package io.ontomato.dataengine.dao;

import java.util.List;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson2.JSON;

import io.ontomato.dataengine.vector.backend.VectorStoreBackend;
import jakarta.annotation.PostConstruct;

/**
 * One row per domain, apart from business_config: every config save rewrites that whole record,
 * which would otherwise drop the progress of a round saved in between.
 */
@Component("vectorRebuildStateDao")
public class VectorRebuildStateDao {

    private static final String TABLE_NAME = "vector_rebuild_state";

    private static final String COLUMNS = "domain_id, model_ref, dimensions, status, cleared, error";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private VectorStoreBackend vectorBackend;

    private boolean isOnnCoreBackend() {
        return (vectorBackend != null && vectorBackend.isOnnCore())
                || (jdbcTemplate.getDataSource() instanceof io.ontomato.dataengine.core.db.onn.OnnCoreSqliteDataSource);
    }

    @PostConstruct
    public void initIndex() {
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
                + "domain_id VARCHAR(64) PRIMARY KEY, "
                + "base_url TEXT, "
                + "model_name TEXT, "
                + "dimensions INTEGER, "
                + "status VARCHAR(16) NOT NULL, "
                + "cleared BOOLEAN NOT NULL, "
                + "error TEXT"
                + ")");
        jdbcTemplate.execute("ALTER TABLE " + TABLE_NAME + " ADD COLUMN IF NOT EXISTS model_ref TEXT");
    }

    public VectorRebuildState find(String domainId) {
        List<VectorRebuildState> rows = jdbcTemplate.query(
                "SELECT " + COLUMNS + " FROM " + TABLE_NAME + " WHERE domain_id = ?",
                (rs, rowNum) -> {
                    VectorRebuildState state = new VectorRebuildState();
                    state.setModelId(rs.getString("model_ref"));
                    state.setDimensions(rs.getObject("dimensions", Integer.class));
                    state.setStatus(VectorRebuildState.Status.valueOf(rs.getString("status")));
                    state.setCleared(rs.getBoolean("cleared"));
                    String error = rs.getString("error");
                    state.setError(error == null ? null : JSON.parseObject(error, VectorRebuildState.Failure.class));
                    return state;
                }, domainId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public void save(String domainId, VectorRebuildState state) {
        jdbcTemplate.update("INSERT INTO " + TABLE_NAME + " (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (domain_id) DO UPDATE SET model_ref = EXCLUDED.model_ref, dimensions = EXCLUDED.dimensions, "
                + "status = EXCLUDED.status, cleared = EXCLUDED.cleared, error = EXCLUDED.error",
                domainId, state.getModelId(), state.getDimensions(), state.getStatus().name(),
                state.isCleared(), state.getError() == null ? null : JSON.toJSONString(state.getError()));
    }

    /** Remove stale generation state only after the final searchable vector source row is gone. */
    public void deleteIfEmpty(String domainId) {
        boolean onn = isOnnCoreBackend();
        String kVecCol = onn ? "vector_dims" : "knowledge_vector";
        String bVecCol = onn ? "vector_dims" : "brief_vector";
        jdbcTemplate.update("DELETE FROM " + TABLE_NAME + " WHERE domain_id = ? AND NOT EXISTS (" +
                "SELECT 1 FROM knowledgeindex WHERE domain_id = ? AND (" + kVecCol + " IS NOT NULL OR knowledge_text IS NOT NULL) " +
                "UNION ALL SELECT 1 FROM metric_view WHERE domain_id = ? AND (" + bVecCol + " IS NOT NULL OR brief IS NOT NULL) " +
                "UNION ALL SELECT 1 FROM action WHERE domain_id = ? AND (" + bVecCol + " IS NOT NULL OR brief IS NOT NULL))",
                domainId, domainId, domainId, domainId);
    }

}
