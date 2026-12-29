package io.ontomato.dataengine.dataAdapter;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;

/** Negotiates only explicitly enabled, understood contracts; it never grants write access. */
record OnnCoreCapabilities(String commit, boolean snapshotReads, int pageSize, boolean bindingReads,
        boolean pushdown, boolean inlinePages, boolean returnReads, String buildIdentity, boolean windowReads,
        boolean edgeAttributeQuery, boolean edgeAttributeAnalytics, Set<String> edgeAggregateOperators,
        boolean v17GraphAggregatePushdown, boolean v17GraphWalkMode, boolean v17ActionSandboxCow, int v17VarHopMax) {
    OnnCoreCapabilities(String commit, boolean snapshotReads, int pageSize, boolean bindingReads) {
        this(commit, snapshotReads, pageSize, bindingReads, false, false, false, commit, false, false, false,
            Set.of(), false, false, false, 0);
    }
    OnnCoreCapabilities(String commit, boolean snapshotReads, int pageSize, boolean bindingReads,
            boolean pushdown, boolean inlinePages, boolean returnReads, String buildIdentity, boolean windowReads,
            boolean edgeAttributeQuery, boolean edgeAttributeAnalytics, Set<String> edgeAggregateOperators) {
        this(commit, snapshotReads, pageSize, bindingReads, pushdown, inlinePages, returnReads, buildIdentity,
            windowReads, edgeAttributeQuery, edgeAttributeAnalytics, edgeAggregateOperators, false, false, false, 0);
    }
    static OnnCoreCapabilities discover(OnnCoreHttpClient client) throws Exception {
        try { return parse(client.capabilities()); }
        catch (OnnCoreHttpClient.OnnHttpException error) {
            if (error.status == 404) return new OnnCoreCapabilities("unknown", false, 0, false);
            throw error;
        }
    }

    static OnnCoreCapabilities parse(JSONObject wire) {
        JSONArray features = wire.getJSONArray("features");
        if (features == null || wire.getString("api_contract_version") == null)
            throw new IllegalStateException("ONN capability manifest is incomplete");
        Map<String, JSONObject> byId = new HashMap<>();
        for (Object raw : features) {
            JSONObject feature = JSONObject.from(raw);
            String id = feature.getString("id");
            if (id == null || !(feature.get("enabled") instanceof Boolean) || byId.put(id, feature) != null)
                throw new IllegalStateException("ONN capability manifest has invalid or duplicate features");
        }
        String commit = wire.getString("commit");
        if (commit == null || !commit.matches("[a-zA-Z0-9._-]{1,80}")) commit = "unknown";
        JSONObject snapshot = byId.get("snapshot_pagination");
        boolean supported = "v1".equals(wire.getString("api_contract_version"))
            && enabled(byId.get("query_contract"), "v2") && enabled(snapshot, "v2");
        if (!supported) return new OnnCoreCapabilities(commit, false, 0, false);
        JSONObject pagination = snapshot.getJSONObject("pagination");
        if (pagination == null || !contains(pagination, "modes", "snapshot") || !contains(pagination, "result_kinds", "data")
            || !"single_process_single_data_directory".equals(pagination.getString("boundary")))
            throw new IllegalStateException("ONN snapshot capability has an unsupported contract");
        int max;
        try { max = new java.math.BigDecimal(pagination.get("max_page_size").toString()).intValueExact(); }
        catch (RuntimeException error) { throw new IllegalStateException("ONN snapshot page bound is invalid"); }
        if (max < 1) throw new IllegalStateException("ONN snapshot page bound is invalid");
        boolean bindings = contains(pagination, "result_kinds", "bindings")
            && enabled(byId.get("pipeline"), "v1") && enabled(byId.get("graph_query"), "v1")
            && enabled(byId.get("graph_binding_aggregate"), "v1");
        JSONObject push = byId.get("query_pushdown");
        JSONObject contract = push == null ? null : push.getJSONObject("query_pushdown");
        boolean pushdown = enabled(push, "v1") && contract != null && "v1".equals(contract.getString("contract_version"))
            && "absolute_instant".equals(contract.getString("datetime_comparison"))
            && "null_or_missing".equals(contract.getString("null_equality"))
            && "single_class_identity_count_without_attribute_or_expr".equals(contract.getString("metrics_only_scope"))
            && contains(contract, "metrics_only_operators", "count");
        String build = commit + ":" + wire.getString("build_time") + ":" + OnnCoreSchema.digest(wire.toJSONString());
        JSONObject window = contract == null ? null : contract.getJSONObject("binding_window");
        boolean windowReads = pushdown && bindings && window != null && Boolean.TRUE.equals(window.get("enabled"))
            && "version_checked".equals(window.getString("mode")) && "bindings".equals(window.getString("result_kind"))
            && OnnCoreWindowReader.ORDERING.equals(window.getString("optional_ordering"))
            && "binding_window_close_v1".equals(window.getString("close_contract"))
            && "/api/v1/query/windows/close".equals(window.getString("close_endpoint"));
        boolean edgeQuery = bindings && enabled(byId.get("edge_attribute_query"), "v1");
        boolean edgeAnalytics = edgeQuery && enabled(byId.get("edge_attribute_analytics"), "v1");
        boolean returns = pushdown && bindings && contains(pagination, "result_kinds", "return");
        Set<String> edgeOperators = returns && edgeAnalytics
            ? edgeAggregateOperators(contract.get("factorized_aggregate")) : Set.of();
        JSONObject v17 = wire.getJSONObject("v17_capabilities");
        boolean v17Agg = v17 != null && Boolean.TRUE.equals(v17.get("graph_aggregate_pushdown"));
        boolean v17Walk = v17 != null && Boolean.TRUE.equals(v17.get("graph_walk_mode"));
        boolean v17Sbx = v17 != null && Boolean.TRUE.equals(v17.get("action_sandbox_cow"));
        int v17Hops = 0;
        if (v17 != null) {
            Object rawMax = v17.get("variable_length_hops_max");
            if (rawMax instanceof Number n) v17Hops = n.intValue();
            else if (v17.getJSONObject("variable_length_hops") != null
                    && v17.getJSONObject("variable_length_hops").get("max") instanceof Number n2) {
                v17Hops = n2.intValue();
            }
        }
        return new OnnCoreCapabilities(commit, true, Math.min(500, max), bindings, pushdown,
            pushdown && Boolean.TRUE.equals(contract.get("single_page_elision")),
            returns, build, windowReads, edgeQuery, edgeAnalytics, edgeOperators,
            v17Agg, v17Walk, v17Sbx, Math.max(0, v17Hops));
    }

    private static Set<String> edgeAggregateOperators(Object claim) {
        if (!(claim instanceof JSONObject factorized) || !Boolean.TRUE.equals(factorized.get("enabled"))
            || !"return".equals(factorized.get("result_kind"))
            || !"mandatory_single_edge_tree".equals(factorized.get("shape"))
            || !Boolean.TRUE.equals(factorized.get("distinct_classes_required"))
            || !"single_variable".equals(factorized.get("group_by_scope"))
            || !"materialized_with_existing_budgets".equals(factorized.get("fallback"))
            || !(factorized.get("operators") instanceof java.util.List<?> operators) || operators.isEmpty()) return Set.of();
        Set<String> supported = new HashSet<>();
        for (Object op : operators) {
            if (!(op instanceof String name)) return Set.of();
            supported.add(name);
        }
        return Set.copyOf(supported);
    }

    private static boolean contains(JSONObject object, String key, String value) {
        JSONArray values = object.getJSONArray(key);
        return values != null && values.contains(value);
    }

    private static boolean enabled(JSONObject feature, String version) {
        return feature != null && Boolean.TRUE.equals(feature.get("enabled")) && version.equals(feature.getString("contract_version"));
    }
}
