package io.ontomato.dataengine.dao;

import static io.ontomato.dataengine.dao.MetricViewSchema.TABLE_NAME;

import static io.ontomato.dataengine.service.OntologyNeighborFacts.ID_PADDING;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.SqlArrayValue;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter.Feature;
import com.pgvector.PGvector;
import io.ontomato.dataengine.bean.function.Function;
import io.ontomato.dataengine.bean.function.Parameter;
import io.ontomato.dataengine.bean.metricView.MetricView;
import io.ontomato.dataengine.bean.metricView.MetricViewBinding;
import io.ontomato.dataengine.bean.metricView.OriginCheckResult;
import io.ontomato.dataengine.service.MetricRecall;
import io.ontomato.dataengine.service.MetricViewService.DomainConfigBinding;
import io.ontomato.dataengine.service.OwnerFieldRefusal;
import io.ontomato.dataengine.service.ai.EmbeddingService;
import io.ontomato.dataengine.service.vector.VectorRetrievalGate;
import io.ontomato.dataengine.util.AutoKMeansClusteringUtil;
import io.ontomato.dataengine.vector.backend.VectorClassPaths;
import io.ontomato.dataengine.vector.backend.VectorMatch;
import io.ontomato.dataengine.vector.backend.VectorStoreBackend;

import org.springframework.context.annotation.DependsOn;
import lombok.extern.slf4j.Slf4j;

@Slf4j
@Component("metricViewDao")
@DependsOn("metricViewSchema")
public class MetricViewDao extends BaseDao {

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired
	private EmbeddingService embeddingService;

	@Autowired
	private VectorRetrievalGate retrievalGate;

	@Autowired(required = false)
	private VectorStoreBackend vectorBackend;

	private static final String COLUMNS = "id, name, origin, type, function_id, description, status, match_questions, class_names, domain_id, create_timestamp, modify_timestamp, origin_check_result, origin_question, created_by, coauthor_ids, reviewed_by, adopted, workflow_source, previously_published";

	private boolean isOnnCoreBackend() {
		return vectorBackend != null && vectorBackend.isOnnCore();
	}

	public MetricView save(MetricView metricView) {
		if (metricView.getId() == null) {
			metricView.setId(UUID.randomUUID().toString());
		}
		Long now = System.currentTimeMillis();
		if (metricView.getCreateTimestamp() == null) {
			metricView.setCreateTimestamp(now);
		}
		metricView.setModifyTimestamp(now);
		String domainId = metricView.getFunction().getDomainId();
		String brief = buildBrief(metricView.getName(), metricView.getDescription(), metricView.getMatchQuestions());
		retrievalGate.write(domainId, () -> {
			float[] vec = embeddingService.embedding(brief, domainId);
			if (isOnnCoreBackend()) {
				writeMetricMeta(metricView, brief, vec.length);
				vectorBackend.upsertVector(domainId, VectorClassPaths.METRIC_VIEW, VectorClassPaths.METRIC_ATTR, metricView.getId(), vec);
			} else {
				writeMetric(metricView, brief, new PGvector(vec));
			}
			saveBindings(metricView);
			return null;
		});
		return metricView;
	}

	public MetricView insertDomainConfig(MetricView metric, String brief, String vector,
			List<DomainConfigBinding> bindings) {
		if (isOnnCoreBackend()) {
			float[] parsedMetric = VectorClassPaths.parseVectorText(vector);
			writeMetricMeta(metric, brief, parsedMetric != null ? parsedMetric.length : null);
			if (parsedMetric != null) {
				vectorBackend.upsertVector(metric.getDomainId(), VectorClassPaths.METRIC_VIEW,
						VectorClassPaths.METRIC_ATTR, metric.getId(), parsedMetric);
			}
		} else {
			writeMetric(metric, brief, vector);
		}
		for (int i = 0; i < bindings.size(); i++) {
			DomainConfigBinding entry = bindings.get(i);
			String field = "/bindings/" + i;
			try {
				if (isOnnCoreBackend()) {
					float[] parsedBinding = VectorClassPaths.parseVectorText(entry.vector());
					writeBindingMeta(metric.getId(), entry.binding(), entry.brief(),
							parsedBinding != null ? parsedBinding.length : null, field + "/id");
					if (parsedBinding != null) {
						vectorBackend.upsertVector(metric.getDomainId(), VectorClassPaths.METRIC_VIEW_BINDING,
								VectorClassPaths.METRIC_ATTR, entry.binding().getId(), parsedBinding);
					}
				} else {
					writeBinding(metric.getId(), entry.binding(), entry.brief(), entry.vector(), field + "/id");
				}
			} catch (DataIntegrityViolationException refusal) {
				throw new OwnerFieldRefusal("METRIC_VIEW_BINDING_INVALID", field, "invalid_object",
						refusal.getMostSpecificCause().getMessage());
			}
		}
		return metric;
	}

	private void writeMetricMeta(MetricView metricView, String brief, Integer vectorDims) {
		Function function = metricView.getFunction();
		String classNamesStr = buildClassNamesStr(function);
		int changed = jdbcTemplate.update(
				"INSERT INTO " + TABLE_NAME + " (" + COLUMNS + ", brief, vector_dims) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?) "
						+ "ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, origin = EXCLUDED.origin, type = EXCLUDED.type, "
						+ "function_id = EXCLUDED.function_id, description = EXCLUDED.description, status = EXCLUDED.status, "
						+ "match_questions = EXCLUDED.match_questions, class_names = EXCLUDED.class_names, "
						+ "domain_id = EXCLUDED.domain_id, create_timestamp = EXCLUDED.create_timestamp, "
						+ "reviewed_by = COALESCE(EXCLUDED.reviewed_by, metric_view.reviewed_by), adopted = EXCLUDED.adopted, previously_published = metric_view.previously_published OR EXCLUDED.previously_published, "
						+ "modify_timestamp = EXCLUDED.modify_timestamp, origin_check_result = EXCLUDED.origin_check_result, "
						+ "workflow_source = EXCLUDED.workflow_source, origin_question = EXCLUDED.origin_question, brief = EXCLUDED.brief, vector_dims = EXCLUDED.vector_dims WHERE metric_view.domain_id = EXCLUDED.domain_id",
				metricView.getId(), metricView.getName(), metricView.getOrigin(), "GENERAL",
				function.getId(), metricView.getDescription(), metricView.getStatus(),
				JSON.toJSONString(metricView.getMatchQuestions(), Feature.WriteMapNullValue),
				classNamesStr, metricView.getDomainId(), metricView.getCreateTimestamp(), metricView.getModifyTimestamp(),
				metricView.getOriginCheckResult() == null ? null : JSON.toJSONString(metricView.getOriginCheckResult(), Feature.WriteMapNullValue),
				metricView.getOriginQuestion(), metricView.getCreatedBy(), metricView.getReviewedBy(), metricView.isAdopted(), metricView.getWorkflowSource() == null ? null : JSON.toJSONString(metricView.getWorkflowSource()),
				metricView.isPreviouslyPublished() || MetricView.STATUS_PUBLISHED.equals(metricView.getStatus()), brief, vectorDims);
		if (changed != 1) throw new IllegalArgumentException("MetricView not found");
	}

	private void writeMetric(MetricView metricView, String brief, Object vector) {
		Function function = metricView.getFunction();
		String classNamesStr = buildClassNamesStr(function);
		int changed = jdbcTemplate.update(
				"INSERT INTO " + TABLE_NAME + " (" + COLUMNS + ", brief, brief_vector) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?::vector) "
						+ "ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, origin = EXCLUDED.origin, type = EXCLUDED.type, "
						+ "function_id = EXCLUDED.function_id, description = EXCLUDED.description, status = EXCLUDED.status, "
						+ "match_questions = EXCLUDED.match_questions, class_names = EXCLUDED.class_names, "
						+ "domain_id = EXCLUDED.domain_id, create_timestamp = EXCLUDED.create_timestamp, "
						// created_by is deliberately absent: it records the first save and must survive later ones.
						// reviewed_by keeps the stored value when this save carries no subject (background work).
						+ "coauthor_ids = COALESCE(EXCLUDED.coauthor_ids, metric_view.coauthor_ids), "
						+ "reviewed_by = COALESCE(EXCLUDED.reviewed_by, metric_view.reviewed_by), adopted = EXCLUDED.adopted, previously_published = metric_view.previously_published OR EXCLUDED.previously_published, "
						+ "modify_timestamp = EXCLUDED.modify_timestamp, origin_check_result = EXCLUDED.origin_check_result, "
						+ "workflow_source = EXCLUDED.workflow_source, origin_question = EXCLUDED.origin_question, brief = EXCLUDED.brief, brief_vector = EXCLUDED.brief_vector WHERE metric_view.domain_id = EXCLUDED.domain_id",
				metricView.getId(), metricView.getName(), metricView.getOrigin(), "GENERAL",
				function.getId(), metricView.getDescription(), metricView.getStatus(),
				JSON.toJSONString(metricView.getMatchQuestions(), Feature.WriteMapNullValue),
				classNamesStr, metricView.getDomainId(), metricView.getCreateTimestamp(), metricView.getModifyTimestamp(),
				metricView.getOriginCheckResult() == null ? null : JSON.toJSONString(metricView.getOriginCheckResult(), Feature.WriteMapNullValue),
				metricView.getOriginQuestion(), metricView.getCreatedBy(),
				metricView.getCoauthorIds() == null ? null : JSON.toJSONString(metricView.getCoauthorIds()),
				metricView.getReviewedBy(), metricView.isAdopted(), metricView.getWorkflowSource() == null ? null : JSON.toJSONString(metricView.getWorkflowSource()),
				metricView.isPreviouslyPublished() || MetricView.STATUS_PUBLISHED.equals(metricView.getStatus()), brief, vector);
		if (changed != 1) throw new IllegalArgumentException("MetricView not found");
	}

	private String buildClassNamesStr(Function function) {
		Set<String> classNames = new HashSet<String>();
		if (function != null) {
			List<Parameter> parameters = function.getParameters();
			if (parameters != null) {
				for (Parameter parameter : parameters) {
					if (parameter.getClassNames() != null && parameter.getClassNames().size() > 0) {
						classNames.addAll(parameter.getClassNames());
					}
				}
			}
			if (function.getReturnDef() != null && function.getReturnDef().getClassNames() != null) {
				classNames.addAll(function.getReturnDef().getClassNames());
			}
		}
		StringBuilder sb = new StringBuilder(",");
		for (String className : classNames) {
			sb.append(className).append(",");
		}
		return sb.toString();
	}

	/** The single source of the embedded text, shared by the write path and the vector rebuild. */
	private static String buildBrief(String name, String description, Collection<String> matchQuestions) {
		StringBuilder brief = new StringBuilder();
		brief.append(name).append("\n");
		if (description != null) {
			brief.append(description).append("\n");
		}
		if (matchQuestions != null) {
			for (String q : matchQuestions) {
				brief.append(q).append("\n");
			}
		}
		return brief.toString();
	}

	public void updateCoauthors(String id, String domainId, List<String> coauthorIds) {
		jdbcTemplate.update(
				"UPDATE " + TABLE_NAME + " SET coauthor_ids = ?, modify_timestamp = ? WHERE id = ? AND domain_id = ? AND type = 'GENERAL'",
				JSON.toJSONString(coauthorIds == null ? List.of() : coauthorIds), System.currentTimeMillis(), id, domainId);
	}

	public void delete(String id, String domainId) {
		List<String> bindingIds = isOnnCoreBackend()
				? jdbcTemplate.queryForList("SELECT id FROM metric_view_binding WHERE metric_view_id = ?", String.class, id)
				: List.of();
		int deleted = jdbcTemplate.update("DELETE FROM " + TABLE_NAME + " WHERE id = ? AND domain_id = ? AND type = 'GENERAL'", id, domainId);
		if (isOnnCoreBackend() && deleted > 0) {
			if (!bindingIds.isEmpty()) {
				vectorBackend.deleteVectors(domainId, VectorClassPaths.METRIC_VIEW_BINDING, bindingIds);
			}
			vectorBackend.deleteVector(domainId, VectorClassPaths.METRIC_VIEW, id);
		}
	}

	public int countDomainRows(String domainId) {
		return jdbcTemplate.queryForObject(
				"SELECT (SELECT COUNT(*) FROM metric_view WHERE domain_id=?) + (SELECT COUNT(*) FROM metric_view_binding b JOIN metric_view m ON m.id=b.metric_view_id WHERE m.domain_id=?)", Integer.class, domainId, domainId);
	}

	public int countDomainPending(String domainId) {
		String col = isOnnCoreBackend() ? "vector_dims" : "brief_vector";
		return jdbcTemplate.queryForObject(
				"SELECT (SELECT COUNT(*) FROM metric_view WHERE domain_id=? AND " + col + " IS NULL) + (SELECT COUNT(*) FROM metric_view_binding b JOIN metric_view m ON m.id=b.metric_view_id WHERE m.domain_id=? AND b." + col + " IS NULL)",
                Integer.class, domainId, domainId);
	}

    public List<VectorRebuildItem> listDomainPending(String domainId) {
        String col = isOnnCoreBackend() ? "vector_dims" : "brief_vector";
        return jdbcTemplate.query("SELECT 'metric:' || id AS id,name,description,match_questions FROM metric_view WHERE domain_id=? AND " + col + " IS NULL "
            + "UNION ALL SELECT 'binding:' || b.id,b.name,b.description,b.match_questions FROM metric_view_binding b JOIN metric_view m ON m.id=b.metric_view_id "
            + "WHERE m.domain_id=? AND b." + col + " IS NULL",
            (rs,n) -> new VectorRebuildItem(rs.getString("id"), buildBrief(rs.getString("name"), rs.getString("description"), parseMatchQuestions(rs.getString("match_questions")))), domainId, domainId);
    }

    public void clearDomainVectors(String domainId) {
        if (isOnnCoreBackend()) {
            vectorBackend.clearVectors(domainId, VectorClassPaths.METRIC_VIEW, VectorClassPaths.METRIC_ATTR);
            vectorBackend.clearVectors(domainId, VectorClassPaths.METRIC_VIEW_BINDING, VectorClassPaths.METRIC_ATTR);
            jdbcTemplate.update("UPDATE metric_view SET vector_dims=NULL WHERE domain_id=?", domainId);
            jdbcTemplate.update("UPDATE metric_view_binding SET vector_dims=NULL WHERE metric_view_id IN (SELECT id FROM metric_view WHERE domain_id=?)", domainId);
            return;
        }
        jdbcTemplate.update("UPDATE metric_view SET brief_vector=NULL WHERE domain_id=?", domainId);
        jdbcTemplate.update("UPDATE metric_view_binding SET brief_vector=NULL WHERE metric_view_id IN (SELECT id FROM metric_view WHERE domain_id=?)", domainId);
    }

    public void fillDomainVector(String id, String brief, float[] vector) {
        boolean binding = id.startsWith("binding:");
        String table = binding ? "metric_view_binding" : "metric_view";
        String key = id.substring(binding ? 8 : 7);
        if (isOnnCoreBackend()) {
            if (binding) {
                List<String> domains = jdbcTemplate.queryForList(
                        "UPDATE metric_view_binding b SET brief=?, vector_dims=? FROM metric_view m "
                                + "WHERE b.metric_view_id = m.id AND b.id=? AND b.vector_dims IS NULL RETURNING m.domain_id",
                        String.class, brief, vector.length, key);
                if (!domains.isEmpty()) {
                    vectorBackend.upsertVector(domains.get(0), VectorClassPaths.METRIC_VIEW_BINDING,
                            VectorClassPaths.METRIC_ATTR, key, vector);
                }
            } else {
                List<String> domains = jdbcTemplate.queryForList(
                        "UPDATE metric_view SET brief=?, vector_dims=? WHERE id=? AND vector_dims IS NULL RETURNING domain_id",
                        String.class, brief, vector.length, key);
                if (!domains.isEmpty()) {
                    vectorBackend.upsertVector(domains.get(0), VectorClassPaths.METRIC_VIEW,
                            VectorClassPaths.METRIC_ATTR, key, vector);
                }
            }
            return;
        }
        jdbcTemplate.update("UPDATE " + table + " SET brief=?,brief_vector=?::vector WHERE id=? AND brief_vector IS NULL", brief, new PGvector(vector), key);
    }

	private static List<String> parseMatchQuestions(String matchQuestionsJson) {
		if (matchQuestionsJson == null) {
			return new ArrayList<>();
		}
		List<String> matchQuestions = JSONArray.parseArray(matchQuestionsJson, String.class);
		return matchQuestions == null ? new ArrayList<>() : matchQuestions;
	}

	public Object[] queryById(String id, String domainId) {
        java.util.Objects.requireNonNull(domainId, "Current domain is required");
		MetricView metricView = null;
		String functionId = null;
		try {
			List<Object[]> list = jdbcTemplate.query(
					"SELECT " + COLUMNS + " FROM " + TABLE_NAME + " WHERE id = ? AND domain_id = ? AND type = 'GENERAL'",
					(rs, rowNum) -> mapRowWithFunctionId(rs), id, domainId);
			if (!list.isEmpty()) {
				Object[] row = list.get(0);
				metricView = (MetricView) row[0];
				functionId = (String) row[1];
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		}
		if (metricView == null) {
			return null;
		} else {
			metricView.setBindings(bindings(metricView.getId()));
            return new Object[] { metricView, functionId };
		}
	}

	public List<Object[]> queryList(String status, String functionId, String className, String domainId) {
		List<Object[]> oList = new ArrayList<Object[]>();
		try {
			Filter filter = filter(status, functionId, className, domainId);
			oList = jdbcTemplate.query(
					"SELECT " + COLUMNS + " FROM " + TABLE_NAME + " WHERE " + filter.sql + " ORDER BY modify_timestamp DESC",
					(rs, rowNum) -> mapRowWithFunctionId(rs), filter.params.toArray());
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		}
		for (Object[] row : oList) {
            MetricView metric = (MetricView) row[0];
            metric.setBindings(bindings(metric.getId()));
        }
        return oList;
	}

	/** Find adopted pending-review metrics owned by the exact same creator and domain whose read Function matches codeHash. */
	public List<Object[]> findAdoptedCandidatesByCreatorAndCodeHash(String domainId, String createdBy, String codeHash) {
		if (domainId == null || createdBy == null || codeHash == null) {
			return List.of();
		}
		String selectCols = java.util.Arrays.stream(COLUMNS.split(", "))
				.map(col -> "m." + col)
				.collect(java.util.stream.Collectors.joining(", "));
		List<Object[]> list = jdbcTemplate.query(
				"SELECT " + selectCols + " FROM " + TABLE_NAME + " m "
						+ "JOIN \"function\" f ON f.id = m.function_id AND f.domain_id = m.domain_id "
						+ "WHERE m.domain_id = ? AND m.type = 'GENERAL' AND m.status = ? AND m.adopted = true "
						+ "AND m.created_by = ? AND f.operation = ? AND f.code_hash = ? "
						+ "ORDER BY m.modify_timestamp DESC",
				(rs, rowNum) -> mapRowWithFunctionId(rs),
				domainId, MetricView.STATUS_PENDING_REVIEW, createdBy, Function.OPERATION_READ, codeHash);
		for (Object[] row : list) {
			MetricView metric = (MetricView) row[0];
			metric.setBindings(bindings(metric.getId()));
		}
		return list;
	}

	public List<MetricView> provenanceCandidates(String domainId, Set<String> memberIds) {
		var ids = memberIds.toArray();
		return jdbcTemplate.query("SELECT id, name, status, created_by, coauthor_ids, reviewed_by FROM " + TABLE_NAME
				+ " WHERE domain_id = ? AND type = 'GENERAL' AND (BTRIM(created_by, ?) = ANY (?) OR BTRIM(reviewed_by, ?) = ANY (?))"
				+ " ORDER BY modify_timestamp DESC", (row, index) -> {
					var definition = definitionFacts(row, domainId);
					definition.setReviewedBy(row.getString("reviewed_by"));
					return definition;
				}, domainId, ID_PADDING, new SqlArrayValue("varchar", ids), ID_PADDING, new SqlArrayValue("varchar", ids));
	}

	public List<FunctionDependency<MetricView>> functionDependencies(String domainId, String centerId, boolean sourceCenter) {
		String center = sourceCenter ? "id" : "function_id";
		return jdbcTemplate.query(
				"SELECT id, name, status, created_by, coauthor_ids, function_id FROM " + TABLE_NAME
						+ " WHERE domain_id = ? AND type = 'GENERAL' AND " + center + " = ? ORDER BY modify_timestamp DESC",
				(row, index) -> new FunctionDependency<>(definitionFacts(row, domainId), row.getString("function_id")),
				domainId, centerId);
	}

	private static MetricView definitionFacts(ResultSet row, String domainId) throws SQLException {
		var metric = new MetricView();
		metric.setId(row.getString("id"));
		metric.setName(row.getString("name"));
		metric.setStatus(row.getString("status"));
		metric.setDomainId(domainId);
		metric.setCreatedBy(row.getString("created_by"));
		metric.setCoauthorIds(JSON.parseArray(row.getString("coauthor_ids"), String.class));
		return metric;
	}

	public List<MetricView> definitionDirectoryEntries(String domainId, Set<String> ids) {
		if (ids.isEmpty()) return List.of();
		return jdbcTemplate.query("SELECT id, name, status, created_by, coauthor_ids FROM " + TABLE_NAME
				+ " WHERE domain_id = ? AND type = 'GENERAL' AND id = ANY (?)",
				(row, index) -> definitionFacts(row, domainId), domainId, new SqlArrayValue("varchar", ids.toArray()));
	}

	/** The number of metric views the list filters select, without hydrating bindings or display fields. */
	public List<MetricView> countCandidates(String status, String functionId, String className, String origin, String domainId) {
		Filter filter = filter(status, functionId, className, domainId);
		String sql = filter.sql;
		List<Object> params = new ArrayList<>(filter.params);
		if (origin != null && !"".equals(origin.trim())) {
			sql += " AND origin = ?";
			params.add(origin.trim());
		}
		return jdbcTemplate.query(
                "SELECT id, status, created_by, coauthor_ids FROM " + TABLE_NAME + " WHERE " + sql, (rs, row) -> {
                    MetricView metric = new MetricView();
                    metric.setId(rs.getString("id"));
                    metric.setStatus(rs.getString("status"));
                    metric.setCreatedBy(rs.getString("created_by"));
                    metric.setCoauthorIds(JSON.parseArray(rs.getString("coauthor_ids"), String.class));
                    metric.setDomainId(domainId);
                    return metric;
                }, params.toArray());
	}

	private record Filter(String sql, List<Object> params) {}

	private static Filter filter(String status, String functionId, String className, String domainId) {
		StringBuilder whereSql = new StringBuilder("type = 'GENERAL'");
		List<Object> params = new ArrayList<>();
		if (status != null && !"".equals(status.trim())) {
			whereSql.append(" AND status = ?");
			params.add(status.trim());
		}
		if (functionId != null && !"".equals(functionId.trim())) {
			whereSql.append(" AND function_id = ?");
			params.add(functionId.trim());
		}
		if (className != null && !"".equals(className.trim())) {
			whereSql.append(" AND class_names LIKE ?");
			params.add("%," + className.trim() + ",%");
		}
		if (domainId != null && !"".equals(domainId.trim())) {
			whereSql.append(" AND domain_id = ?");
			params.add(domainId.trim());
		}
		return new Filter(whereSql.toString(), params);
	}


    /** Model-free published read lookup. Database failures remain failures. */
    public List<Object[]> queryForRetrieval(String domainId,String query,String cursor,List<String> classes,int limit,boolean pending) {
        StringBuilder sql=new StringBuilder("SELECT "+java.util.Arrays.stream(COLUMNS.split(", ")).map(c->"m."+c).collect(java.util.stream.Collectors.joining(","))+" FROM metric_view m JOIN function f ON f.id=m.function_id AND f.domain_id=m.domain_id WHERE m.type='GENERAL' AND m.domain_id=? AND m.status=? AND f.operation=?");
        List<Object> args=new ArrayList<>(List.of(domainId,MetricView.STATUS_PUBLISHED,Function.OPERATION_READ));
        if (pending) sql.append(" AND m.workflow_source->>'purpose'='pending' AND EXISTS (SELECT 1 FROM workflow w WHERE w.domain_id=m.domain_id AND w.id=m.workflow_source->>'workflowId' AND w.status='ACTIVE' AND w.version=(m.workflow_source->>'version')::integer)");
        if(cursor!=null){sql.append(" AND m.id>?");args.add(cursor);}
        if(query!=null&&!query.isBlank()) {
            sql.append(" AND (strpos(lower(m.name),?)>0 OR strpos(lower(coalesce(m.description,'')),?)>0 OR strpos(lower(coalesce(m.match_questions,'')),?)>0 OR strpos(?,lower(m.name))>0)");
            String normalized=query.toLowerCase(java.util.Locale.ROOT);args.add(normalized);args.add(normalized);args.add(normalized);args.add(normalized);
        }
        if(classes!=null&&!classes.isEmpty()) {
            sql.append(" AND (");
            for(int i=0;i<classes.size();i++){if(i>0)sql.append(" OR ");sql.append("strpos(m.class_names,?)>0");args.add(","+classes.get(i)+",");}
            sql.append(")");
        }
        sql.append(" ORDER BY m.id LIMIT ?");args.add(limit);
        List<Object[]> rows = jdbcTemplate.query(sql.toString(),(rs,n)->mapRowWithFunctionId(rs),args.toArray());
        for (Object[] row : rows) {
            MetricView metric = (MetricView) row[0];
            metric.setBindings(bindings(metric.getId()));
        }
        return rows;
    }

	public List<Object[]> find(String question, String className, int maxResult, double minScore, String domainId) {
		return retrievalGate.read(domainId, () -> search(question, className, maxResult, minScore, domainId));
	}

	/**
	 * Materialize the domain- and dimension-scoped rows before computing vector distance so the
	 * planner can never evaluate {@code <->} against vectors stored for another domain.
	 */
	static String findSql(boolean filterClassName) {
		return "WITH scoped AS MATERIALIZED ("
				+ "SELECT " + COLUMNS + ", brief_vector FROM " + TABLE_NAME
				+ " WHERE type = 'GENERAL' AND status = ?"
				+ (filterClassName ? " AND class_names LIKE ?" : "")
				+ " AND domain_id = ? AND brief_vector IS NOT NULL AND vector_dims(brief_vector) = ?"
				+ ") "
				+ "SELECT " + COLUMNS + ", brief_vector <-> ?::vector AS distance FROM scoped"
				+ " ORDER BY distance LIMIT ?";
	}

	/** Runs inside the read boundary: the query vector and the rows belong to one generation. */
	private List<Object[]> search(String question, String className, int maxResult, double minScore, String domainId) {
		List<Object[]> oList = new ArrayList<Object[]>();
		if (domainId == null || domainId.trim().isEmpty()) {
			return oList;
		}
		try {
			float[] findVector = embeddingService.embedding(question, domainId);
			boolean filterClassName = className != null && !"".equals(className.trim());
			List<Object[]> rows;

			if (isOnnCoreBackend()) {
				rows = searchMetricsViaOnnCore(findVector, filterClassName ? className.trim() : null, maxResult, domainId.trim());
			} else {
				PGvector pgVector = new PGvector(findVector);
				List<Object> queryParams = new ArrayList<>();
				queryParams.add(MetricView.STATUS_PUBLISHED);
				if (filterClassName) {
					queryParams.add("%," + className.trim() + ",%");
				}
				queryParams.add(domainId.trim());
				queryParams.add(findVector.length);
				queryParams.add(pgVector);
				queryParams.add(maxResult);

				rows = jdbcTemplate.query(findSql(filterClassName),
						(rs, rowNum) -> {
							Object[] row = mapRowWithFunctionId(rs);
							return new Object[] { row[0], row[1], rs.getDouble("distance") };
						}, queryParams.toArray());
			}

			if (rows != null && !rows.isEmpty()) {
				double dMinScore = 0;
				if (minScore > 0) {
					dMinScore = minScore;
				} else {
					List<Double> listScores = new ArrayList<>();
					for (Object[] row : rows) {
						listScores.add(distanceToScore((Double) row[2]));
					}
					log.info("listScores:" + JSON.toJSONString(listScores));
					AutoKMeansClusteringUtil autoKMeansClusteringUtil = new AutoKMeansClusteringUtil(listScores);
					autoKMeansClusteringUtil.runAutoKMeans();
					dMinScore = autoKMeansClusteringUtil.getHighClustersMinX();
					log.info("dMinScore:" + dMinScore);
				}

				for (Object[] row : rows) {
					double dScore = distanceToScore((Double) row[2]);
					if (dScore >= dMinScore) {
						oList.add(new Object[] { row[0], row[1] });
					}
				}
			}
		} catch (Exception e) {
			log.error(e.getMessage(), e);
		}
        for (Object[] row : oList) {
            MetricView metric = (MetricView) row[0];
            metric.setBindings(bindings(metric.getId()));
        }
		return oList;
	}

    /** Includes unconverted legacy rows so deferred data is never orphan-cleaned. */
    public Set<String> referencedFunctionIds() {
        return new HashSet<>(jdbcTemplate.queryForList("SELECT function_id FROM metric_view", String.class));
    }

    /** Returns true when any metric_view row (including unconverted legacy rows) still references the given function. */
    public boolean referencesFunction(String functionId) {
        if (functionId == null || functionId.isBlank()) return false;
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM " + TABLE_NAME + " WHERE function_id = ?)",
                Boolean.class, functionId));
    }

    public boolean exists(String id) {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM metric_view WHERE id=?", Integer.class, id) > 0;
    }

    public void lock(String id, String domainId) {
        jdbcTemplate.queryForList("SELECT id FROM metric_view WHERE id=? AND domain_id=? FOR UPDATE", String.class, id, domainId);
    }

    public List<MetricViewBinding> bindings(String metricId) {
        return jdbcTemplate.query("SELECT id,name,description,parameters,match_questions FROM metric_view_binding WHERE metric_view_id=? ORDER BY id",
            (rs,n) -> bindingRow(rs), metricId);
    }

    private MetricViewBinding bindingRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        MetricViewBinding binding = new MetricViewBinding();
        binding.setId(rs.getString("id"));
        binding.setName(rs.getString("name"));
        binding.setDescription(rs.getString("description"));
        binding.setParameters(JSON.parseObject(rs.getString("parameters")));
        binding.setMatchQuestions(new HashSet<>(parseMatchQuestions(rs.getString("match_questions"))));
        return binding;
    }

    private void saveBindings(MetricView metric) {
        Set<String> retained = new HashSet<>();
        for (MetricViewBinding binding : metric.getBindings()) {
            if (binding.getId() == null) binding.setId(UUID.randomUUID().toString());
            retained.add(binding.getId());
            String brief = buildBrief(binding.getName(), binding.getDescription(), binding.getMatchQuestions());
            float[] vec = embeddingService.embedding(brief, metric.getDomainId());
            if (isOnnCoreBackend()) {
                writeBindingMeta(metric.getId(), binding, brief, vec.length, null);
                vectorBackend.upsertVector(metric.getDomainId(), VectorClassPaths.METRIC_VIEW_BINDING,
                        VectorClassPaths.METRIC_ATTR, binding.getId(), vec);
            } else {
                writeBinding(metric.getId(), binding, brief, new PGvector(vec), null);
            }
        }
        for (String id : jdbcTemplate.queryForList("SELECT id FROM metric_view_binding WHERE metric_view_id=?", String.class, metric.getId())) {
            if (!retained.contains(id)) {
                jdbcTemplate.update("DELETE FROM metric_view_binding WHERE id=? AND metric_view_id=?", id, metric.getId());
                if (isOnnCoreBackend()) {
                    vectorBackend.deleteVector(metric.getDomainId(), VectorClassPaths.METRIC_VIEW_BINDING, id);
                }
            }
        }
    }

    private void writeBindingMeta(String metricId, MetricViewBinding binding, String brief, Integer vectorDims, String collisionField) {
        int changed = jdbcTemplate.update("INSERT INTO metric_view_binding(id,metric_view_id,name,description,parameters,match_questions,brief,vector_dims) "
            + "VALUES(?,?,?,?,?::jsonb,?,?,?) ON CONFLICT(id) DO UPDATE SET name=EXCLUDED.name,description=EXCLUDED.description,"
            + "parameters=EXCLUDED.parameters,match_questions=EXCLUDED.match_questions,brief=EXCLUDED.brief,vector_dims=EXCLUDED.vector_dims "
            + "WHERE metric_view_binding.metric_view_id=EXCLUDED.metric_view_id", binding.getId(), metricId, binding.getName(), binding.getDescription(),
            JSON.toJSONString(binding.getParameters(), Feature.WriteMapNullValue), JSON.toJSONString(binding.getMatchQuestions()), brief, vectorDims);
        if (changed != 1) {
            String message = "Binding belongs to another metric";
            if (collisionField != null)
                throw new OwnerFieldRefusal("METRIC_VIEW_BINDING_NOT_FOUND", collisionField, "target_unavailable", message);
            throw new IllegalArgumentException(message);
        }
    }

    private void writeBinding(String metricId, MetricViewBinding binding, String brief, Object vector, String collisionField) {
        int changed = jdbcTemplate.update("INSERT INTO metric_view_binding(id,metric_view_id,name,description,parameters,match_questions,brief,brief_vector) "
            + "VALUES(?,?,?,?,?::jsonb,?,?,?::vector) ON CONFLICT(id) DO UPDATE SET name=EXCLUDED.name,description=EXCLUDED.description,"
            + "parameters=EXCLUDED.parameters,match_questions=EXCLUDED.match_questions,brief=EXCLUDED.brief,brief_vector=EXCLUDED.brief_vector "
            + "WHERE metric_view_binding.metric_view_id=EXCLUDED.metric_view_id", binding.getId(), metricId, binding.getName(), binding.getDescription(),
            JSON.toJSONString(binding.getParameters(), Feature.WriteMapNullValue), JSON.toJSONString(binding.getMatchQuestions()), brief, vector);
        if (changed != 1) {
            String message = "Binding belongs to another metric";
            if (collisionField != null)
                throw new OwnerFieldRefusal("METRIC_VIEW_BINDING_NOT_FOUND", collisionField, "target_unavailable", message);
            throw new IllegalArgumentException(message);
        }
    }

    /**
     * Materialize published metric and binding briefs of the target domain and dimension before
     * evaluating {@code <->} or pushing down {@code distance <= ?}, so rows from domains using a
     * different embedding width never reach the vector distance operator.
     */
    static String recallSql() {
        return "WITH scoped AS MATERIALIZED ("
            + "SELECT m.id AS metric_id, NULL::varchar AS binding_id, m.brief_vector AS candidate_vector"
            + " FROM metric_view m"
            + " JOIN function f ON f.id = m.function_id AND f.domain_id = m.domain_id"
            + " WHERE m.type = 'GENERAL' AND m.status = ? AND f.operation = ? AND m.domain_id = ?"
            + " AND m.brief_vector IS NOT NULL AND vector_dims(m.brief_vector) = ?"
            + " UNION ALL "
            + "SELECT b.metric_view_id AS metric_id, b.id AS binding_id, b.brief_vector AS candidate_vector"
            + " FROM metric_view_binding b"
            + " JOIN metric_view m ON m.id = b.metric_view_id"
            + " JOIN function f ON f.id = m.function_id AND f.domain_id = m.domain_id"
            + " WHERE m.type = 'GENERAL' AND m.status = ? AND f.operation = ? AND m.domain_id = ?"
            + " AND b.brief_vector IS NOT NULL AND vector_dims(b.brief_vector) = ?"
            + ") "
            + "SELECT metric_id, binding_id, distance FROM ("
            + "SELECT metric_id, binding_id, candidate_vector <-> ?::vector AS distance FROM scoped"
            + ") hits WHERE distance <= ? ORDER BY distance, metric_id, binding_id NULLS FIRST LIMIT ?";
    }

    /**
     * One embedding of the question against both published briefs. Raw L2 distance is the whole ranking: a preset hit
     * and a metric hit compete on the same scale, so the nearest one names the preset a recall item carries. The cutoff,
     * the order and the row limit stay in SQL, so a growing catalogue never travels back to Java whole.
     */
    public List<MetricRecall> recall(String question, String domainId, double maxDistance, int maxRows) {
        return retrievalGate.read(domainId, () -> {
            if (domainId == null || domainId.trim().isEmpty()) {
                return List.of();
            }
            float[] embedding = embeddingService.embedding(question, domainId);
            if (isOnnCoreBackend()) {
                return recallViaOnnCore(embedding, domainId.trim(), maxDistance, maxRows);
            }
            PGvector vector = new PGvector(embedding);
            int dimensions = embedding.length;
            return jdbcTemplate.query(
                recallSql(),
                (rs, n) -> new MetricRecall(rs.getString(1), rs.getString(2), rs.getDouble(3)),
                MetricView.STATUS_PUBLISHED, Function.OPERATION_READ, domainId, dimensions,
                MetricView.STATUS_PUBLISHED, Function.OPERATION_READ, domainId, dimensions,
                vector, maxDistance, maxRows);
        });
    }

    private List<Object[]> searchMetricsViaOnnCore(float[] queryVector, String className, int maxResult, String domainId) {
        if (maxResult <= 0) {
            return List.of();
        }
        int fetchK = Math.max(maxResult * 4, 64);
        List<Object[]> rows = fetchAndFilterMetrics(queryVector, className, fetchK, maxResult, domainId);
        if (rows.size() < maxResult) {
            int expandedK = Math.min(Math.max(maxResult * 16, 256), 2048);
            if (expandedK > fetchK) {
                rows = fetchAndFilterMetrics(queryVector, className, expandedK, maxResult, domainId);
            }
        }
        return rows;
    }

    private List<Object[]> fetchAndFilterMetrics(float[] queryVector, String className, int fetchK, int maxResult, String domainId) {
        List<VectorMatch> matches = vectorBackend.search(
                domainId, VectorClassPaths.METRIC_VIEW, VectorClassPaths.METRIC_ATTR, queryVector, fetchK, null);
        if (matches.isEmpty()) {
            return List.of();
        }
        List<String> candidateIds = matches.stream().map(VectorMatch::id).toList();
        boolean filterClassName = className != null && !className.isEmpty();
        String sql = "SELECT " + COLUMNS + " FROM " + TABLE_NAME
                + " WHERE type = 'GENERAL' AND status = ?"
                + (filterClassName ? " AND class_names LIKE ?" : "")
                + " AND domain_id = ? AND id = ANY(?)";
        List<Object[]> pgRows = jdbcTemplate.query(sql, statement -> {
            int idx = 1;
            statement.setString(idx++, MetricView.STATUS_PUBLISHED);
            if (filterClassName) {
                statement.setString(idx++, "%," + className + ",%");
            }
            statement.setString(idx++, domainId);
            statement.setArray(idx, statement.getConnection().createArrayOf("varchar", candidateIds.toArray()));
        }, (rs, rowNum) -> mapRowWithFunctionId(rs));
        Map<String, Object[]> byId = new HashMap<>();
        for (Object[] row : pgRows) {
            byId.put(((MetricView) row[0]).getId(), row);
        }
        List<Object[]> ordered = new ArrayList<>(Math.min(maxResult, pgRows.size()));
        for (VectorMatch match : matches) {
            Object[] row = byId.get(match.id());
            if (row != null) {
                ordered.add(new Object[] { row[0], row[1], match.distance() });
                if (ordered.size() >= maxResult) {
                    break;
                }
            }
        }
        return ordered;
    }

    private List<MetricRecall> recallViaOnnCore(float[] embedding, String domainId, double maxDistance, int maxRows) {
        if (maxRows <= 0) {
            return List.of();
        }
        int fetchK = Math.max(maxRows * 4, 64);
        List<MetricRecall> results = fetchAndFilterRecall(embedding, domainId, maxDistance, fetchK, maxRows);
        if (results.size() < maxRows) {
            int expandedK = Math.min(Math.max(maxRows * 16, 256), 2048);
            if (expandedK > fetchK) {
                results = fetchAndFilterRecall(embedding, domainId, maxDistance, expandedK, maxRows);
            }
        }
        return results;
    }

    private List<MetricRecall> fetchAndFilterRecall(float[] embedding, String domainId, double maxDistance, int fetchK, int maxRows) {
        List<VectorStoreBackend.MultiSearchTarget> targets = List.of(
                new VectorStoreBackend.MultiSearchTarget(VectorClassPaths.METRIC_VIEW, VectorClassPaths.METRIC_ATTR, "metric", 1.0),
                new VectorStoreBackend.MultiSearchTarget(VectorClassPaths.METRIC_VIEW_BINDING, VectorClassPaths.METRIC_ATTR, "binding", 1.0));
        List<VectorMatch> matches = vectorBackend.multiSearch(domainId, embedding, fetchK, maxDistance, targets);
        if (matches.isEmpty()) {
            return List.of();
        }
        List<String> metricIds = new ArrayList<>();
        List<String> bindingIds = new ArrayList<>();
        for (VectorMatch m : matches) {
            if (m.distance() > maxDistance) {
                continue;
            }
            if ("binding".equals(m.sourceTag()) || VectorClassPaths.METRIC_VIEW_BINDING.equals(m.classPath())) {
                bindingIds.add(m.id());
            } else {
                metricIds.add(m.id());
            }
        }
        Set<String> validMetricIds = metricIds.isEmpty() ? Set.of() : new HashSet<>(jdbcTemplate.query(
                "SELECT m.id FROM metric_view m JOIN function f ON f.id = m.function_id AND f.domain_id = m.domain_id "
                        + "WHERE m.type = 'GENERAL' AND m.status = ? AND f.operation = ? AND m.domain_id = ? AND m.id = ANY(?)",
                statement -> {
                    statement.setString(1, MetricView.STATUS_PUBLISHED);
                    statement.setString(2, Function.OPERATION_READ);
                    statement.setString(3, domainId);
                    statement.setArray(4, statement.getConnection().createArrayOf("varchar", metricIds.toArray()));
                }, (rs, n) -> rs.getString(1)));

        Map<String, String> validBindingToMetric = new HashMap<>();
        if (!bindingIds.isEmpty()) {
            List<Object[]> pairs = jdbcTemplate.query(
                    "SELECT b.id, b.metric_view_id FROM metric_view_binding b "
                            + "JOIN metric_view m ON m.id = b.metric_view_id "
                            + "JOIN function f ON f.id = m.function_id AND f.domain_id = m.domain_id "
                            + "WHERE m.type = 'GENERAL' AND m.status = ? AND f.operation = ? AND m.domain_id = ? AND b.id = ANY(?)",
                    statement -> {
                        statement.setString(1, MetricView.STATUS_PUBLISHED);
                        statement.setString(2, Function.OPERATION_READ);
                        statement.setString(3, domainId);
                        statement.setArray(4, statement.getConnection().createArrayOf("varchar", bindingIds.toArray()));
                    }, (rs, n) -> new Object[] { rs.getString(1), rs.getString(2) });
            for (Object[] pair : pairs) {
                validBindingToMetric.put((String) pair[0], (String) pair[1]);
            }
        }

        List<MetricRecall> combined = new ArrayList<>();
        for (VectorMatch m : matches) {
            if (m.distance() > maxDistance) {
                continue;
            }
            if ("binding".equals(m.sourceTag()) || VectorClassPaths.METRIC_VIEW_BINDING.equals(m.classPath())) {
                String ownerMetricId = validBindingToMetric.get(m.id());
                if (ownerMetricId != null) {
                    combined.add(new MetricRecall(ownerMetricId, m.id(), m.distance()));
                }
            } else if (validMetricIds.contains(m.id())) {
                combined.add(new MetricRecall(m.id(), null, m.distance()));
            }
        }
        combined.sort(Comparator.comparingDouble(MetricRecall::distance)
                .thenComparing(MetricRecall::metricId)
                .thenComparing(MetricRecall::bindingId, Comparator.nullsFirst(Comparator.naturalOrder())));
        return combined.size() > maxRows ? combined.subList(0, maxRows) : combined;
    }

	private Object[] mapRowWithFunctionId(java.sql.ResultSet rs) throws java.sql.SQLException {
		MetricView metricView = new MetricView();
		metricView.setId(rs.getString("id"));
		metricView.setName(rs.getString("name"));
		metricView.setOrigin(rs.getString("origin"));
		metricView.setDescription(rs.getString("description"));
		metricView.setStatus(rs.getString("status"));
		metricView.setCreateTimestamp(rs.getObject("create_timestamp") == null ? null : rs.getLong("create_timestamp"));
		metricView.setModifyTimestamp(rs.getObject("modify_timestamp") == null ? null : rs.getLong("modify_timestamp"));
		metricView.setDomainId(rs.getString("domain_id"));
		metricView.setCreatedBy(rs.getString("created_by"));
		metricView.setCoauthorIds(JSON.parseArray(rs.getString("coauthor_ids"), String.class));
		metricView.setReviewedBy(rs.getString("reviewed_by"));
		metricView.setPreviouslyPublished(rs.getBoolean("previously_published"));
		metricView.setAdopted(rs.getBoolean("adopted"));
		metricView.setWorkflowSource(JSON.parseObject(rs.getString("workflow_source"), MetricView.WorkflowSource.class));
		String matchQuestionsStr = rs.getString("match_questions");
		Set<String> matchQuestions = new HashSet<String>();
		if (matchQuestionsStr != null && !"null".equals(matchQuestionsStr)) {
			List<String> parsed = JSONArray.parseArray(matchQuestionsStr, String.class);
			if (parsed != null) {
				matchQuestions.addAll(parsed);
			}
		}
		metricView.setMatchQuestions(matchQuestions);
		String originCheckResultStr = rs.getString("origin_check_result");
		metricView.setOriginCheckResult(originCheckResultStr == null ? null : JSONObject.parseObject(originCheckResultStr, OriginCheckResult.class));
		metricView.setOriginQuestion(rs.getString("origin_question"));
		String functionId = rs.getString("function_id");
		return new Object[] { metricView, functionId };
	}

}
