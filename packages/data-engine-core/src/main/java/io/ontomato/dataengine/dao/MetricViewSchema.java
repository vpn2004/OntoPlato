package io.ontomato.dataengine.dao;

import io.ontomato.dataengine.vector.backend.VectorStoreBackend;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Slf4j
@Component
class MetricViewSchema {
    static final String TABLE_NAME = "metric_view";

    private final JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private VectorStoreBackend vectorBackend;

    MetricViewSchema(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private boolean isOnnCoreBackend() {
        return vectorBackend != null && vectorBackend.isOnnCore();
    }

	@PostConstruct
	void initialize() {
		boolean onnCore = isOnnCoreBackend();
		if (!onnCore) {
			try {
				jdbcTemplate.execute("CREATE EXTENSION IF NOT EXISTS vector");
			} catch (Exception e) {
				log.warn(">>>Cannot create pgvector extension: {}", e.getMessage());
			}
		}
		jdbcTemplate.execute(
				"CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
						+ "id VARCHAR(64) PRIMARY KEY, "
						+ "name VARCHAR(255), "
						+ "origin VARCHAR(32), "
						+ "type VARCHAR(32) DEFAULT 'GENERAL', "
						+ "function_id VARCHAR(64), "
						+ "description TEXT, "
						+ "status VARCHAR(64), "
						+ "match_questions TEXT, "
						+ "class_names TEXT, "
						+ "domain_id VARCHAR(64), "
						+ "create_timestamp BIGINT, "
						+ "modify_timestamp BIGINT, "
						+ "origin_check_result TEXT, "
						+ "origin_question TEXT, "
						+ "created_by VARCHAR(64), "
						+ "coauthor_ids TEXT, "
						+ "reviewed_by VARCHAR(64), "
						+ "adopted BOOLEAN NOT NULL DEFAULT FALSE, "
						+ "workflow_source JSONB, "
						+ "brief TEXT, "
						+ (onnCore ? "vector_dims INTEGER" : "brief_vector vector")
						+ ")");
        if (onnCore) {
            jdbcTemplate.execute("ALTER TABLE " + TABLE_NAME + " ADD COLUMN IF NOT EXISTS vector_dims INTEGER");
            jdbcTemplate.execute("ALTER TABLE " + TABLE_NAME + " ADD COLUMN IF NOT EXISTS previously_published BOOLEAN NOT NULL DEFAULT FALSE");
        }
        jdbcTemplate.execute("ALTER TABLE " + TABLE_NAME + " ADD COLUMN IF NOT EXISTS created_by VARCHAR(64)");
        jdbcTemplate.execute("ALTER TABLE " + TABLE_NAME + " ADD COLUMN IF NOT EXISTS coauthor_ids TEXT");
        jdbcTemplate.execute("ALTER TABLE " + TABLE_NAME + " ADD COLUMN IF NOT EXISTS reviewed_by VARCHAR(64)");
        jdbcTemplate.execute("ALTER TABLE " + TABLE_NAME + " ADD COLUMN IF NOT EXISTS adopted BOOLEAN NOT NULL DEFAULT FALSE");
        jdbcTemplate.execute("""
            DO $$ BEGIN
              ALTER TABLE metric_view ADD COLUMN IF NOT EXISTS previously_published BOOLEAN;
              UPDATE metric_view SET previously_published = COALESCE(status IN ('PUBLISHED', 'UNUSED'), FALSE)
                  OR reviewed_by IS NOT NULL WHERE previously_published IS NULL;
              ALTER TABLE metric_view ALTER COLUMN previously_published SET DEFAULT FALSE;
              ALTER TABLE metric_view ALTER COLUMN previously_published SET NOT NULL;
            END $$;
            """);
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_" + TABLE_NAME + "_domain_id ON " + TABLE_NAME + "(domain_id)");
        jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS metric_view_binding ("
            + "id VARCHAR(64) PRIMARY KEY, metric_view_id VARCHAR(64) NOT NULL REFERENCES metric_view(id) ON DELETE CASCADE, "
            + "name TEXT, description TEXT, parameters JSONB NOT NULL CHECK(jsonb_typeof(parameters)='object'), "
            + "match_questions TEXT, brief TEXT, " + (onnCore ? "vector_dims INTEGER" : "brief_vector vector") + ")");
        if (onnCore) {
            jdbcTemplate.execute("ALTER TABLE metric_view_binding ADD COLUMN IF NOT EXISTS vector_dims INTEGER");
        }
        jdbcTemplate.execute("ALTER TABLE metric_view_binding ALTER COLUMN name TYPE TEXT");
        jdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_metric_view_binding_owner ON metric_view_binding(metric_view_id)");
	}
}
