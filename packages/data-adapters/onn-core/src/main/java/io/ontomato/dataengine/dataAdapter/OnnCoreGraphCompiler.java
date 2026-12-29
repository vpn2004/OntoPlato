package io.ontomato.dataengine.dataAdapter;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import java.util.*;

/** Lowers typed inner joins to ONN bindings, then reuses the scalar DSL evaluator on a binding table. */
final class OnnCoreGraphCompiler {
    private static final String TABLE = "/adapter/bindings";
    private record Column(String variable, String field) { }
    private record Link(int from, int to, String type, String edgeAs) { }
    private final OnnCoreSchema schema;
    private final Map<Integer, JSONObject> objects = new LinkedHashMap<>();
    private final Map<String, String> classes = new LinkedHashMap<>();
    private final Map<String, String> edgeRelations = new LinkedHashMap<>();
    private final Map<Column, String> columns = new LinkedHashMap<>();
    private final OnnCoreDslCompiler residual;
    private final JSONObject pipeline;
    private final boolean extended;
    private boolean exactFilters = true;
    private final OnnCoreAggregatePlan aggregatePlan;
    private final JSONObject v17StreamAggregatePipeline;
    private final OnnCoreTiming timing;
    record Window(int offset, int count) { int needed() { return offset + count; } }
    private final Window window;
    private final Map<String, Set<String>> neededFields = new LinkedHashMap<>();

    static boolean isGraph(JSONObject dsl) {
        JSONObject answer = dsl.getJSONObject("answer");
        JSONArray steps = answer == null ? null : answer.getJSONArray("steps");
        if (steps == null || steps.size() != 1) return false;
        JSONObject graph = steps.getJSONObject(0).getJSONObject("graph");
        JSONArray patterns = graph == null ? null : graph.getJSONArray("patterns");
        if (patterns == null || patterns.size() != 1) return false;
        JSONObject pattern = patterns.getJSONObject(0);
        return pattern.getJSONArray("relationship") != null && !pattern.getJSONArray("relationship").isEmpty()
            || pattern.getJSONArray("relationships") != null && !pattern.getJSONArray("relationships").isEmpty()
            || pattern.getJSONArray("objects") != null && pattern.getJSONArray("objects").size() > 1;
    }

    OnnCoreGraphCompiler(JSONObject original, OnnCoreSchema schema, Map<String, Object> mapping) {
        this(original, schema, mapping, false);
    }
    OnnCoreGraphCompiler(JSONObject original, OnnCoreSchema schema, Map<String, Object> mapping, boolean extended) {
        this(original, schema, mapping, extended, new OnnCoreTiming());
    }
    OnnCoreGraphCompiler(JSONObject original, OnnCoreSchema schema, Map<String, Object> mapping, boolean extended, OnnCoreTiming timing) {
        this(original, schema, mapping, extended, timing, Set.of());
    }
    OnnCoreGraphCompiler(JSONObject original, OnnCoreSchema schema, Map<String, Object> mapping, boolean extended,
            OnnCoreTiming timing, Set<String> edgeAggregateOperators) {
        this(original, schema, mapping, extended, timing, edgeAggregateOperators, false, false);
    }
    OnnCoreGraphCompiler(JSONObject original, OnnCoreSchema schema, Map<String, Object> mapping, boolean extended,
            OnnCoreTiming timing, Set<String> edgeAggregateOperators, boolean v17WalkMode, boolean v17StreamAggregate) {
        this.schema = schema;
        this.extended = extended;
        this.timing = timing;
        long mappingStart = System.nanoTime();
        OnnCoreMappingView mappingView = new OnnCoreMappingView(mapping);
        timing.add("mapping", mappingStart); timing.count("mappingParses", 1);
        JSONObject lowered = JSON.parseObject(JSON.toJSONString(original, com.alibaba.fastjson2.JSONWriter.Feature.WriteMapNullValue));
        JSONObject step = lowered.getJSONObject("answer").getJSONArray("steps").getJSONObject(0);
        JSONObject pattern = step.getJSONObject("graph").getJSONArray("patterns").getJSONObject(0);
        keys(pattern, "objects", "relationship", "relationships", "conditions", "idx");
        if (pattern.containsKey("relationship") && pattern.containsKey("relationships")) fail("ambiguous relationship keys");
        JSONArray links = pattern.getJSONArray(pattern.containsKey("relationship") ? "relationship" : "relationships");
        JSONArray defs = pattern.getJSONArray("objects");
        if (defs == null || defs.size() < 2 || defs.size() > 8 || links == null || links.size() != defs.size() - 1)
            fail("only connected relationship trees with 2..8 objects are supported");
        Set<String> seenClasses = new HashSet<>();
        for (Object raw : defs) {
            JSONObject object = JSONObject.from(raw);
            keys(object, "idx", "class", "variable", "conditions");
            int idx = index(object.get("idx"));
            String variable = object.getString("variable"), cls = object.getString("class");
            if (variable == null || !variable.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) fail("invalid graph variable");
            schema.requireClass(cls);
            if (objects.put(idx, object) != null || classes.put(variable, cls) != null) fail("duplicate graph object index or variable");
            // ONN SIMPLE excludes repeated class+id; ONN v17 WALK preserves relational join multiplicity.
            if (!v17WalkMode && !seenClasses.add(cls)) fail("repeated classes require walk semantics unavailable in ONN bindings");
        }
        List<Link> pending = new ArrayList<>();
        for (Object raw : links) {
            JSONObject link = JSONObject.from(raw);
            keys(link, "from", "to", "type", "min_hops", "max_hops", "edge_as");
            for (String hop : List.of("min_hops", "max_hops"))
                if (link.containsKey(hop) && index(link.get(hop)) != 1) fail("variable length relationships");
            int from = index(link.get("from")), to = index(link.get("to"));
            if (!objects.containsKey(from) || !objects.containsKey(to) || from == to) fail("unknown relationship endpoint");
            JSONArray types = link.getJSONArray("type");
            if (types == null || types.size() != 1 || !(types.get(0) instanceof String)) fail("relationship unions and wildcards");
            String type = types.getString(0);
            mappingView.validateRelationship(schema, type, objects.get(from).getString("class"), objects.get(to).getString("class"));
            String edgeAs = link.getString("edge_as");
            if (edgeAs != null && (!edgeAs.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")
                || edgeRelations.putIfAbsent(edgeAs, type) != null)) fail("invalid or duplicate edge variable");
            pending.add(new Link(from, to, type, edgeAs));
        }
        if (edgeRelations.keySet().stream().anyMatch(classes::containsKey)) fail("edge and object variables share a namespace");

        JSONArray steps = new JSONArray();
        int root = objects.keySet().iterator().next();
        JSONObject rootObject = objects.get(root);
        steps.add(JSONObject.of("name", rootObject.getString("variable"), "graph", nativeObject(rootObject, mappingView)));
        Set<Integer> bound = new HashSet<>(Set.of(root));
        while (!pending.isEmpty()) {
            boolean progress = false;
            for (Iterator<Link> it = pending.iterator(); it.hasNext();) {
                Link link = it.next();
                boolean from = bound.contains(link.from), to = bound.contains(link.to);
                if (from == to) continue;
                JSONObject source = objects.get(from ? link.from : link.to), target = objects.get(from ? link.to : link.from);
                JSONObject traversal = JSONObject.of("relation_path", link.type, "direction", from ? "out" : "in", "next", nativeObject(target, mappingView));
                if (link.edgeAs != null) traversal.put("edge_as", link.edgeAs);
                JSONObject graph = JSONObject.of("from_step", source.getString("variable"), "traverse", traversal);
                steps.add(JSONObject.of("name", target.getString("variable"), "graph", graph));
                bound.add(from ? link.to : link.from);
                it.remove(); progress = true;
            }
            if (!progress) fail("disconnected or cyclic relationship pattern");
        }
        pipeline = JSONObject.of("steps", steps);
        if (v17WalkMode) pipeline.put("path_mode", "walk");
        window = eligibleWindow(step.getJSONObject("output"), pattern, steps);
        if (pattern.getJSONObject("conditions") != null && !pattern.getJSONObject("conditions").isEmpty()) exactFilters = false;
        aggregatePlan = extended && exactFilters && (edgeRelations.isEmpty() || !edgeAggregateOperators.isEmpty())
            ? OnnCoreAggregatePlan.compile(original, schema, classes, edgeRelations, edgeAggregateOperators) : null;
        v17StreamAggregatePipeline = v17StreamAggregate && exactFilters
            ? compileV17StreamAggregate(step.getJSONObject("output")) : null;

        // Qualify every field into a collision-free logical binding column. All final filtering,
        // aggregates (including path multiplicity), grouping, sorting and windows remain local.
        JSONArray predicates = new JSONArray();
        for (JSONObject object : objects.values()) {
            JSONObject condition = object.getJSONObject("conditions");
            if (condition != null && !condition.isEmpty()) {
                keys(condition, "properties");
                JSONObject p = condition.getJSONObject("properties");
                if (p == null) fail("missing object predicate");
                rewrite(p, object.getString("variable"), 0);
                predicates.add(p);
            }
        }
        JSONObject condition = pattern.getJSONObject("conditions");
        if (condition != null && !condition.isEmpty()) {
            keys(condition, "properties");
            JSONObject p = condition.getJSONObject("properties");
            if (p == null) fail("missing pattern predicate");
            rewrite(p, null, 0); predicates.add(p);
        }
        rewrite(step.getJSONObject("output"), null, 0);
        JSONObject object = JSONObject.of("idx", 0, "class", TABLE, "variable", "row");
        if (!predicates.isEmpty()) object.put("conditions", JSONObject.of("properties", JSONObject.of("operator", "logic", "and", predicates)));
        pattern.remove("relationship"); pattern.remove("relationships"); pattern.remove("conditions");
        pattern.put("objects", JSONArray.of(object));
        JSONArray attributes = new JSONArray();
        columns.forEach((column, name) -> attributes.add(JSONObject.of("name", name, "dataType",
            classes.containsKey(column.variable) ? schema.dataType(classes.get(column.variable), column.field)
                : schema.relationDataType(edgeRelations.get(column.variable), column.field))));
        OnnCoreSchema bindingSchema = new OnnCoreSchema(JSONObject.of("ontologies", JSONArray.of(JSONObject.of(
            "path", TABLE, "attributes", attributes)), "relations", new JSONArray()));
        residual = new OnnCoreDslCompiler(lowered, bindingSchema, bindingSchema.ontology());
        for (String variable : classes.keySet()) {
            Set<String> fields = new HashSet<>(Set.of("id"));
            columns.keySet().stream().filter(c -> c.variable.equals(variable)).forEach(c -> fields.add(c.field));
            mappingView.validate(schema, classes.get(variable), fields);
            Set<String> needed = new HashSet<>(fields); needed.remove("id");
            neededFields.put(variable, Collections.unmodifiableSet(needed));
        }
        edgeRelations.forEach((variable, relation) -> {
            Set<String> fields = new HashSet<>();
            columns.keySet().stream().filter(column -> column.variable.equals(variable)).forEach(column -> fields.add(column.field));
            schema.validateRelationMapping(mapping, relation, fields);
        });
    }

    private JSONObject nativeObject(JSONObject object, OnnCoreMappingView mapping) {
        JSONObject query = JSONObject.of("answer", JSONObject.of("steps", JSONArray.of(JSONObject.of(
            "graph", JSONObject.of("patterns", JSONArray.of(JSONObject.of("objects", JSONArray.of(object)))),
            "output", JSONObject.of("fields", JSONArray.of(JSONObject.of("variable", object.getString("variable"), "field", "id", "as", "id")))))));
        OnnCoreDslCompiler compiler = new OnnCoreDslCompiler(query, schema, mapping);
        exactFilters &= compiler.exactPredicates();
        JSONObject nativeQuery = compiler.nativeSnapshotRead(extended);
        nativeQuery.remove("output"); // Bindings hydrate complete objects; no user window is pushed ahead of residuals.
        return nativeQuery;
    }

    private void rewrite(Object value, String defaultVariable, int depth) {
        if (depth > 40) fail("binding expression depth");
        if (value instanceof JSONObject field) {
            if (field.containsKey("field")) {
                String variable = field.getString("variable");
                if (variable == null) variable = defaultVariable;
                if (variable == null || !classes.containsKey(variable) && !edgeRelations.containsKey(variable)) fail("ambiguous or unknown binding variable");
                if (defaultVariable != null && !defaultVariable.equals(variable)) fail("foreign variable in object conditions");
                String name = field.getString("field");
                if (classes.containsKey(variable)) schema.sourceField(classes.get(variable), name);
                else schema.relationSourceField(edgeRelations.get(variable), name);
                String column = columns.computeIfAbsent(new Column(variable, name), k -> "c" + columns.size());
                field.put("variable", "row"); field.put("field", column);
            }
            for (Object child : field.values()) if (child instanceof Map || child instanceof List) rewrite(child, defaultVariable, depth + 1);
        } else if (value instanceof List<?> list) for (Object child : list) rewrite(child, defaultVariable, depth + 1);
    }

    Window window() { return window; }
    private Window eligibleWindow(JSONObject output, JSONObject pattern, JSONArray steps) {
        if (!extended || !edgeRelations.isEmpty() || output == null || output.containsKey("group_by") || output.containsKey("sort")
            || pattern.getJSONObject("conditions") != null && !pattern.getJSONObject("conditions").isEmpty()) return null;
        for (JSONObject object : objects.values()) if (object.getJSONObject("conditions") != null && !object.getJSONObject("conditions").isEmpty()) return null;
        for (Object raw : output.getJSONArray("fields")) {
            JSONObject field = JSONObject.from(raw);
            if (field.get("function") != null || Boolean.TRUE.equals(field.get("distinct"))) return null;
        }
        List<String> declared = new ArrayList<>(classes.keySet());
        for (int i = 0; i < steps.size(); i++) if (!declared.get(i).equals(steps.getJSONObject(i).getString("name"))) return null;
        JSONObject limit = output.getJSONObject("limit");
        if (limit == null || !limit.containsKey("count")) return null;
        int offset = limit.getIntValue("offset", 0), count = limit.getIntValue("count");
        return count > 0 && offset >= 0 && (long) offset + count <= 100_000 ? new Window(offset, count) : null;
    }
    JSONObject nativePipeline() { return JSON.parseObject(pipeline.toJSONString()); }
    JSONObject projectedPipeline() {
        JSONObject query = nativePipeline();
        Map<String, Set<String>> projection = new LinkedHashMap<>();
        for (String variable : classes.keySet()) projection.put(variable, new TreeSet<>());
        for (Column column : columns.keySet()) {
            if (!classes.containsKey(column.variable)) continue;
            String source = schema.sourceField(classes.get(column.variable), column.field);
            if ("id".equals(source)) return query;
            if (source != null) projection.get(column.variable).add(source);
        }
        query.put("binding_output", projection);
        return query;
    }
    boolean nativeAggregate() { return aggregatePlan != null; }
    boolean hasV17StreamAggregate() { return v17StreamAggregatePipeline != null; }
    JSONObject v17StreamAggregatePipeline() { return JSON.parseObject(v17StreamAggregatePipeline.toJSONString()); }
    JSONObject aggregatePipeline() {
        JSONObject query = nativePipeline(); query.put("return", aggregatePlan.returns); return query;
    }

    private JSONObject compileV17StreamAggregate(JSONObject output) {
        if (output == null) return null;
        JSONObject grouping = output.getJSONObject("group_by");
        if (grouping != null && grouping.getJSONArray("having") != null && !grouping.getJSONArray("having").isEmpty()) {
            return null;
        }
        JSONArray fields = output.getJSONArray("fields");
        if (fields == null || fields.isEmpty()) return null;
        JSONArray groupByIn = grouping == null ? null : grouping.getJSONArray("fields");
        boolean hasAggregate = groupByIn != null && !groupByIn.isEmpty();
        JSONArray groupByOut = new JSONArray();
        JSONArray metricsOut = new JSONArray();
        Map<String, String> sortKeyToAlias = new HashMap<>();
        Set<String> outputAliases = new HashSet<>();
        Set<String> declaredGroupKeys = new HashSet<>();
        if (groupByIn != null) {
            for (Object raw : groupByIn) {
                JSONObject g = JSONObject.from(raw);
                if (g == null) return null;
                String v = g.getString("variable"), f = g.getString("field");
                if (v == null || f == null || (!classes.containsKey(v) && !edgeRelations.containsKey(v))) return null;
                declaredGroupKeys.add(v + "\u0000" + f);
            }
        }
        Set<String> supportedFns = Set.of("count", "sum", "avg", "min", "max");
        for (Object raw : fields) {
            JSONObject f = JSONObject.from(raw);
            if (f == null || f.containsKey("expr")) return null;
            String fn = f.getString("function");
            String variable = f.getString("variable");
            String fieldName = f.getString("field");
            String alias = f.getString("as");
            if (alias == null || alias.isBlank()) alias = fieldName;
            if (alias == null || alias.isBlank()) return null;
            outputAliases.add(alias);
            if (fn != null && !fn.isBlank()) {
                hasAggregate = true;
                String normalizedFn = fn.trim().toLowerCase(Locale.ROOT);
                if (!supportedFns.contains(normalizedFn)) return null;
                boolean distinct = Boolean.TRUE.equals(f.get("distinct"));
                JSONObject metric = JSONObject.of("fn", normalizedFn, "as", alias);
                if (variable != null && !variable.isBlank()) {
                    if (!classes.containsKey(variable) && !edgeRelations.containsKey(variable)) return null;
                    metric.put("step", variable);
                    if (fieldName != null && !fieldName.isBlank()) {
                        String src = resolveSourceField(variable, fieldName);
                        if (src == null) return null;
                        metric.put("field", src);
                    }
                } else if (!"count".equals(normalizedFn)) {
                    return null;
                }
                if (distinct) metric.put("distinct", true);
                metricsOut.add(metric);
                sortKeyToAlias.put(sortSignature(variable, fieldName, normalizedFn, distinct), alias);
            } else {
                if (variable == null || fieldName == null || (!classes.containsKey(variable) && !edgeRelations.containsKey(variable))) {
                    return null;
                }
                if (!declaredGroupKeys.isEmpty() && !declaredGroupKeys.contains(variable + "\u0000" + fieldName)) {
                    return null;
                }
                String src = resolveSourceField(variable, fieldName);
                if (src == null) return null;
                groupByOut.add(JSONObject.of("step", variable, "field", src, "as", alias));
                sortKeyToAlias.put(sortSignature(variable, fieldName, "", false), alias);
            }
        }
        if (!hasAggregate || metricsOut.isEmpty()) return null;

        JSONObject aggregate = new JSONObject();
        if (!groupByOut.isEmpty()) aggregate.put("group_by", groupByOut);
        aggregate.put("metrics", metricsOut);

        JSONObject sorting = output.getJSONObject("sort");
        JSONArray sortIn = sorting == null ? null : sorting.getJSONArray("fields");
        if (sortIn != null && !sortIn.isEmpty()) {
            JSONArray orderBy = new JSONArray();
            for (Object raw : sortIn) {
                JSONObject s = JSONObject.from(raw);
                if (s == null) return null;
                String sVar = s.getString("variable");
                String sField = s.getString("field");
                String sFn = s.getString("function");
                boolean sDist = Boolean.TRUE.equals(s.get("distinct"));
                String normFn = sFn == null ? "" : sFn.trim().toLowerCase(Locale.ROOT);
                String targetAlias = sortKeyToAlias.get(sortSignature(sVar, sField, normFn, sDist));
                if (targetAlias == null && sField != null && outputAliases.contains(sField)) {
                    targetAlias = sField;
                }
                if (targetAlias == null) return null;
                String dir = "desc".equalsIgnoreCase(s.getString("order")) || "desc".equalsIgnoreCase(s.getString("dir")) ? "desc" : "asc";
                orderBy.add(JSONObject.of("field", targetAlias, "dir", dir));
            }
            aggregate.put("order_by", orderBy);
        }

        JSONObject limit = output.getJSONObject("limit");
        int offset = limit == null ? 0 : limit.getIntValue("offset", 0);
        int count = limit == null ? 100 : limit.getIntValue("count", 100);
        if (offset < 0 || count < 0 || count > OnnCoreDslCompiler.MAX_ROWS) return null;
        aggregate.put("offset", offset);
        aggregate.put("limit", count);

        JSONObject query = nativePipeline();
        query.put("path_mode", "walk");
        query.put("aggregate", aggregate);
        return query;
    }

    private String resolveSourceField(String variable, String fieldName) {
        if ("id".equals(fieldName)) return "id";
        if (classes.containsKey(variable)) return schema.sourceField(classes.get(variable), fieldName);
        if (edgeRelations.containsKey(variable)) return schema.relationSourceField(edgeRelations.get(variable), fieldName);
        return null;
    }

    private static String sortSignature(String variable, String field, String fn, boolean distinct) {
        return (variable == null ? "" : variable) + "\u0000" + (field == null ? "" : field) + "\u0000" + fn + "\u0000" + distinct;
    }
    JSONArray evaluateAggregate(OnnCoreSnapshotReader.Result result) { return aggregatePlan.evaluate(result); }
    Map<String, String> bindings() { return Collections.unmodifiableMap(classes); }
    boolean requiresEdgeAttributes() { return !edgeRelations.isEmpty(); }

    JSONArray evaluate(List<JSONObject> bindings) {
        long flattenStart = System.nanoTime();
        List<JSONObject> rows = new ArrayList<>();
        for (JSONObject binding : bindings) {
            String identity = identity(binding);
            Map<String, JSONObject> flattened = new HashMap<>();
            classes.forEach((variable, cls) -> {
                JSONObject instance = new JSONObject(binding.getJSONObject(variable));
                instance.put("classPath", instance.getString("class_path"));
                Set<String> fields = neededFields.get(variable);
                flattened.put(variable, schema.flatten(cls, instance, fields));
                timing.count("flattenFields", fields.size());
            });
            JSONObject edgeBindings = binding.getJSONObject("@edge_bindings");
            if (!edgeRelations.isEmpty() && edgeBindings == null)
                throw new IllegalStateException("ONN omitted requested edge bindings");
            edgeRelations.forEach((variable, relation) -> {
                JSONObject edge = edgeBindings == null ? null : edgeBindings.getJSONObject(variable);
                if (edge == null || !relation.equals(edge.getString("relation_path")) || edge.getJSONObject("attributes") == null)
                    throw new IllegalStateException("ONN edge binding is missing or mismatched: " + variable);
                JSONObject values = edge.getJSONObject("attributes");
                JSONObject flattenedEdge = new JSONObject();
                columns.keySet().stream().filter(column -> column.variable.equals(variable)).forEach(column -> {
                    String source = schema.relationSourceField(relation, column.field);
                    flattenedEdge.put(column.field, values.get(source));
                });
                flattened.put(variable, flattenedEdge);
            });
            JSONObject row = JSONObject.of("id", identity);
            columns.forEach((column, name) -> row.put(name, flattened.get(column.variable).get(column.field)));
            rows.add(row);
        }
        timing.add("flatten", flattenStart);
        long residualStart = System.nanoTime();
        JSONArray result = residual.evaluate(rows);
        timing.add("localEvaluate", residualStart);
        return result;
    }

    String identity(JSONObject row) { return bindingIdentity(row, classes); }

    static String bindingIdentity(JSONObject row, Map<String, String> classes) {
        Set<String> bindingVariables = new HashSet<>(row.keySet());
        bindingVariables.remove("@edge_bindings");
        if (!bindingVariables.equals(classes.keySet())) throw new IllegalStateException("ONN binding variables are missing or unexpected");
        List<Object> identities = new ArrayList<>();
        classes.forEach((variable, cls) -> {
            JSONObject instance = row.getJSONObject(variable);
            if (instance == null || !cls.equals(instance.getString("class_path")) || !(instance.get("id") instanceof String id)
                || id.isEmpty() || instance.getJSONObject("attributes") == null)
                throw new IllegalStateException("ONN binding has a missing or mismatched object identity");
            identities.add(List.of(variable, cls, id));
        });
        return JSON.toJSONString(identities);
    }

    private static int index(Object value) {
        try { return new java.math.BigDecimal(value.toString()).intValueExact(); }
        catch (RuntimeException error) { throw new UnsupportedOperationException("ONN graph requires integer object indices and hop bounds"); }
    }
    private static void keys(JSONObject object, String... allowed) {
        Set<String> permitted = Set.of(allowed);
        for (String key : object.keySet()) if (!permitted.contains(key)) fail("graph field " + key);
    }
    private static void fail(String message) { throw new UnsupportedOperationException("ONN Core adapter: " + message); }
}
