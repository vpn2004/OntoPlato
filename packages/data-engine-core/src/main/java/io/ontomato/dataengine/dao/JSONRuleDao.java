package io.ontomato.dataengine.dao;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter.Feature;

import io.ontomato.dataengine.service.OntologyModelService;
import io.ontomato.dataengine.util.DslUtil;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component("jsonRuleDao")
public class JSONRuleDao {

	@Autowired
	private JdbcTemplate jdbcTemplate;

	private static final String TABLE_NAME = "json_rule";

	@PostConstruct
	public void initIndex() {
		jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " ("
				+ "id VARCHAR(64) PRIMARY KEY, "
				+ "content TEXT"
				+ ")");
		removeRetiredPermissionFieldMarks();
		log.info(">>>jsonRule table initialization complete");
	}

	/**
	 * Parameterized row permissions no longer require fields to be marked in advance, so the retired
	 * {@code permissionField} attribute key is stripped from stored rules once at startup. Rows without the key
	 * are not touched, so later startups do nothing; each row is rewritten whole, so an interrupted run leaves
	 * only rows that the next startup finishes.
	 */
	void removeRetiredPermissionFieldMarks() {
		List<Map<String, Object>> rows = jdbcTemplate.queryForList(
				"SELECT id, content FROM " + TABLE_NAME + " WHERE content LIKE ?", "%\"permissionField\"%");
		for (Map<String, Object> row : rows) {
			JSONObject jsonRule = JSONObject.parseObject((String) row.get("content"));
			if (!removePermissionFieldMarks(jsonRule)) continue;
			jdbcTemplate.update("UPDATE " + TABLE_NAME + " SET content = ? WHERE id = ?",
					JSON.toJSONString(jsonRule, Feature.WriteMapNullValue), row.get("id"));
			log.info("jsonRule retired permissionField marks removed (domainId={})", row.get("id"));
		}
	}

	static boolean removePermissionFieldMarks(JSONObject jsonRule) {
		boolean changed = false;
		List<?> classDefs = jsonRule.getJSONArray("classDef");
		if (classDefs == null) return false;
		for (Object classDef : classDefs) {
			if (!(classDef instanceof JSONObject definition)) continue;
			List<?> attrs = definition.getJSONArray("attrs");
			if (attrs == null) continue;
			for (Object attr : attrs) {
				if (attr instanceof JSONObject attrDef && attrDef.containsKey("permissionField")) {
					attrDef.remove("permissionField");
					changed = true;
				}
			}
		}
		return changed;
	}

	public void save(Map<String, Object> jsonRule, String domainId) {
		jdbcTemplate.update(
				"INSERT INTO " + TABLE_NAME + " (id, content) VALUES (?, ?) "
						+ "ON CONFLICT (id) DO UPDATE SET content = EXCLUDED.content",
				domainId, JSON.toJSONString(jsonRule, Feature.WriteMapNullValue));
	}

	public void initialize(Map<String, Object> jsonRule, String domainId) {
		jdbcTemplate.update(
				"INSERT INTO " + TABLE_NAME + " (id, content) VALUES (?, ?) ON CONFLICT (id) DO NOTHING",
				domainId, JSON.toJSONString(jsonRule, Feature.WriteMapNullValue));
	}

	public Map<String, Integer> countMetadata(String domainId) {
		return countMetadata(domainId, null, true);
	}

	public Map<String, Integer> countModelMetadata(String domainId, List<String> classScope) {
		return countMetadata(domainId, classScope, false);
	}

	private Map<String, Integer> countMetadata(String domainId, List<String> classScope, boolean namedOnly) {
		List<String> contents = jdbcTemplate.queryForList(
				"SELECT content FROM json_rule WHERE id = ? AND content IS NOT NULL", String.class, domainId);
		if (contents.isEmpty() || contents.get(0) == null) {
			return null;
		}
		JSONObject root = JSON.parseObject(contents.get(0));
		if (root == null) {
			return Map.of("objectTypes", 0, "attributes", 0, "relationships", 0);
		}
		Set<String> scope = classScope == null ? null : new HashSet<>(classScope);
		int objectTypes = 0;
		int attributes = 0;
		JSONArray classDef = root.getJSONArray("classDef");
		if (classDef != null) {
			for (int i = 0; i < classDef.size(); i++) {
				JSONObject item = classDef.getJSONObject(i);
				if (item == null) continue;
				Object cnObj = item.get("className");
				String cn = cnObj instanceof String s ? s : null;
				if (namedOnly && (cn == null || cn.isBlank())) continue;
				if (scope != null && (cn == null || !scope.contains(cn))) continue;
				objectTypes++;
				JSONArray attrs = item.getJSONArray("attrs");
				if (attrs != null) {
					for (int j = 0; j < attrs.size(); j++) {
						JSONObject attr = attrs.getJSONObject(j);
						if (attr == null) continue;
						Object nameObj = attr.get("name");
						String attrName = nameObj instanceof String s ? s : null;
						if (namedOnly && (attrName == null || attrName.isBlank())) continue;
						attributes++;
					}
				}
			}
		}
		int relationships = 0;
		JSONObject relRule = root.getJSONObject("relationship_rule");
		if (relRule != null) {
			for (Map.Entry<String, Object> entry : relRule.entrySet()) {
				Object val = entry.getValue();
				JSONObject rel = val instanceof JSONObject jo ? jo : null;
				if (namedOnly) {
					if (rel == null) continue;
					Object relNameObj = rel.get("relationship");
					boolean keyNamed = entry.getKey() != null && !entry.getKey().isBlank();
					boolean relNamed = relNameObj instanceof String s && !s.isBlank();
					if (!keyNamed && !relNamed) continue;
				}
				if (scope != null) {
					String fromClass = rel == null ? null : rel.getString("fromclass");
					String toClass = rel == null ? null : rel.getString("toclass");
					if (fromClass == null || toClass == null || !scope.contains(fromClass) || !scope.contains(toClass)) continue;
				}
				relationships++;
			}
		}
		return Map.of("objectTypes", objectTypes, "attributes", attributes, "relationships", relationships);
	}

	public Map<String, Object> query(String domainId) {
		String content;
		try {
			content = jdbcTemplate.queryForObject(
					"SELECT content FROM " + TABLE_NAME + " WHERE id = ?",
					String.class, domainId);
		} catch (org.springframework.dao.EmptyResultDataAccessException e) {
			return null;
		}
		Map<String, Object> jsonRule = JSONObject.parseObject(content);
		if (jsonRule != null) OntologyModelService.normalizeRuleAttributeTypes(jsonRule, false);
		return jsonRule;
	}

	/**
	 * The domain's ontomap as data adapters receive it ({@link DslUtil#adapterView}): the one entry through which
	 * code that hands class definitions to an adapter reads a domain's model.
	 */
	public Map<String, Object> adapterView(String domainId) {
		Map<String, Object> jsonRule = query(domainId);
		if (jsonRule == null) {
			throw new IllegalStateException("Ontology rule is not initialized for domain " + domainId);
		}
		return DslUtil.adapterView(jsonRule);
	}
}
