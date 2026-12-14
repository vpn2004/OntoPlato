package io.ontomato.dataengine.dao;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONReader;
import com.alibaba.fastjson2.JSONWriter.Feature;
import io.ontomato.dataengine.config.BusinessConfig;
import io.ontomato.dataengine.dataAdapter.ConnectionSecretCodec;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component("businessConfigDao")
public class BusinessConfigDao {

	@Autowired
	private JdbcTemplate jdbcTemplate;

	/** Optional in tests that construct the DAO directly; Spring injects it in the app. */
	@Autowired(required = false)
	private ConnectionSecretCodec connectionSecretCodec;

	static final String TABLE_NAME = "business_config";


	@PostConstruct
	public void initIndex() {
		jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
				+ "id VARCHAR(64) PRIMARY KEY, "
				+ "content TEXT"
				+ ")");
		log.info(">>>businessConfig table initialization complete");
	}

	/**
	 * Save business configuration while preserving externally owned fields: pending legacy embedding
	 * data and Episteme's storage metadata block. Caller-supplied {@code episteme} values are never
	 * accepted here; only {@link #saveEpisteme} writes that block.
	 */
	public void save(BusinessConfig businessConfig, String domainId) {
		String incoming = storedContent(businessConfig);
		if (jdbcTemplate.getDataSource() instanceof io.ontomato.dataengine.core.db.onn.OnnCoreSqliteDataSource) {
			// SQLite `||` concatenates strings instead of merging JSON objects; preserve externally owned keys in Java.
			String merged = incoming;
			java.util.List<String> existingRows = jdbcTemplate.queryForList(
					"SELECT content FROM " + TABLE_NAME + " WHERE id = ?", String.class, domainId);
			if (!existingRows.isEmpty() && existingRows.get(0) != null) {
				try {
					JSONObject existing = JSON.parseObject(existingRows.get(0));
					JSONObject next = JSON.parseObject(incoming);
					if (existing != null && next != null) {
						for (String key : new String[]{"embeddingModelProperties", "embeddingVectorSource", "episteme"}) {
							if (existing.get(key) != null) {
								next.put(key, existing.get(key));
							}
						}
						merged = JSON.toJSONString(next, Feature.WriteMapNullValue);
					}
				} catch (RuntimeException ignored) {
					// If stored content is not a valid JSON object, replace it with incoming (matching PG ELSE branch).
				}
			}
			jdbcTemplate.update(
					"INSERT INTO " + TABLE_NAME + " (id, content) VALUES (?, ?) "
							+ "ON CONFLICT (id) DO UPDATE SET content = EXCLUDED.content",
					domainId, merged);
			return;
		}
		String stored = TABLE_NAME + ".content::jsonb";
		jdbcTemplate.update(
				"INSERT INTO " + TABLE_NAME + " (id, content) VALUES (?, ?) "
						+ "ON CONFLICT (id) DO UPDATE SET content = CASE WHEN jsonb_typeof(" + stored + ") = 'object' "
						+ "THEN (EXCLUDED.content::jsonb || jsonb_strip_nulls(jsonb_build_object("
						+ "'embeddingModelProperties', " + stored + " -> 'embeddingModelProperties', "
						+ "'embeddingVectorSource', " + stored + " -> 'embeddingVectorSource', "
						+ "'episteme', " + stored + " -> 'episteme')))::text "
						+ "ELSE EXCLUDED.content END",
				domainId, incoming);
	}

	/** Persist only Episteme's managed storage block without touching other domain configuration. */
	public void saveEpisteme(BusinessConfig.EpistemeStorage episteme, String domainId) {
		String epistemeJson = JSON.toJSONString(episteme, Feature.WriteMapNullValue);
		if (jdbcTemplate.getDataSource() instanceof io.ontomato.dataengine.core.db.onn.OnnCoreSqliteDataSource) {
			java.util.List<String> existingRows = jdbcTemplate.queryForList(
					"SELECT content FROM " + TABLE_NAME + " WHERE id = ?", String.class, domainId);
			if (existingRows.isEmpty()) {
				throw new IllegalStateException("Business configuration is not initialized for domain " + domainId);
			}
			JSONObject next = null;
			if (existingRows.get(0) != null) {
				try {
					next = JSON.parseObject(existingRows.get(0));
				} catch (RuntimeException ignored) {
					next = null;
				}
			}
			if (next == null) {
				next = new JSONObject();
			}
			next.put("episteme", JSON.parse(epistemeJson));
			jdbcTemplate.update(
					"UPDATE " + TABLE_NAME + " SET content = ? WHERE id = ?",
					JSON.toJSONString(next, Feature.WriteMapNullValue), domainId);
			return;
		}
		int updated = jdbcTemplate.update(
				"UPDATE " + TABLE_NAME
						+ " SET content = (CASE WHEN jsonb_typeof(content::jsonb) = 'object' THEN content::jsonb ELSE '{}'::jsonb END"
						+ " || jsonb_build_object('episteme', ?::jsonb))::text WHERE id = ?",
				epistemeJson, domainId);
		if (updated == 0) {
			throw new IllegalStateException("Business configuration is not initialized for domain " + domainId);
		}
	}

	public void initialize(BusinessConfig businessConfig, String domainId) {
		jdbcTemplate.update(
				"INSERT INTO " + TABLE_NAME + " (id, content) VALUES (?, ?) ON CONFLICT (id) DO NOTHING",
				domainId, storedContent(businessConfig));
	}

	private String storedContent(BusinessConfig businessConfig) {
		JSONObject serialized = JSON.parseObject(JSON.toJSONString(businessConfig, Feature.WriteMapNullValue));
		serialized.remove("episteme");
		String content = JSON.toJSONString(serialized, Feature.WriteMapNullValue);
		return connectionSecretCodec == null ? content : connectionSecretCodec.encryptJson(content).json();
	}

	public BusinessConfig query(String domainId) {
		String content;
		try {
			content = jdbcTemplate.queryForObject(
					"SELECT content FROM " + TABLE_NAME + " WHERE id = ?",
					String.class, domainId);
		} catch (org.springframework.dao.EmptyResultDataAccessException e) {
			return null;
		}
		BusinessConfig businessConfig = JSON.parseObject(
				content, BusinessConfig.class, JSONReader.Feature.DisableReferenceDetect);
		if (businessConfig != null && connectionSecretCodec != null) {
			connectionSecretCodec.decryptInPlace(businessConfig);
		}
		return businessConfig;
	}

}
