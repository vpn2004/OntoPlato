package io.ontomato.dataengine.vector.backend;

import java.util.regex.Pattern;

/**
 * Canonical ONN-Core class paths and vector text parsing helpers for data-engine vector collections.
 */
public final class VectorClassPaths {

    public static final String KNOWLEDGE = "/_sys/knowledge";
    public static final String KNOWLEDGE_ATTR = "knowledge_vector";

    public static final String ACTION = "/_sys/action";
    public static final String ACTION_ATTR = "brief_vector";

    public static final String METRIC_VIEW = "/_sys/metric_view";
    public static final String METRIC_VIEW_BINDING = "/_sys/metric_view_binding";
    public static final String METRIC_ATTR = "brief_vector";

    public static final String VECTOR_RESOURCE_ATTR = "brief_vector";

    private static final Pattern NON_SEGMENT_CHAR = Pattern.compile("[^A-Za-z0-9._-]+");

    private VectorClassPaths() {
    }

    public static String vectorResource(String className, String attrName) {
        return "/_sys/vec_res/" + sanitizeSegment(className) + "/" + sanitizeSegment(attrName);
    }

    public static String vectorSandbox(String sandboxTable) {
        return "/_sys/vec_sbx/" + sanitizeSegment(sandboxTable);
    }

    /**
     * Canonical ONN-Core class path for any dynamic {@code VectorResourceDao} table (regular or sandbox).
     */
    public static String vectorTable(String indexName) {
        return "/_sys/vec_tbl/" + sanitizeSegment(indexName);
    }

    /**
     * Extracts the owning domain ID from a dynamic {@code vector-<class>-<attr>-<domainId>} or sandbox table name.
     * Supports domain IDs containing hyphens (such as UUIDs).
     */
    public static String extractDomainFromVectorTable(String indexName) {
        if (indexName == null || indexName.isBlank()) {
            return "default";
        }
        String normalized = indexName.replaceFirst("_[a-z0-9]{8}_v[0-9]{2,}$", "");
        String[] parts = normalized.split("-", 4);
        if (parts.length == 4 && "vector".equals(parts[0]) && !parts[3].isBlank()) {
            return parts[3];
        }
        return "default";
    }

    /**
     * Parses a pgvector-style bracketed float list (e.g. {@code "[0.1, -0.2, 3.0]"}) into a {@code float[]}.
     * Returns {@code null} for blank or malformed inputs so callers can mark the row pending rebuild.
     */
    public static float[] parseVectorText(String vectorText) {
        if (vectorText == null) {
            return null;
        }
        String trimmed = vectorText.trim();
        if (trimmed.length() < 2 || trimmed.charAt(0) != '[' || trimmed.charAt(trimmed.length() - 1) != ']') {
            return null;
        }
        String body = trimmed.substring(1, trimmed.length() - 1).trim();
        if (body.isEmpty()) {
            return null;
        }
        String[] parts = body.split(",");
        float[] result = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                float parsed = Float.parseFloat(parts[i].trim());
                if (!Float.isFinite(parsed)) {
                    return null;
                }
                result[i] = parsed;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return result;
    }

    static String sanitizeSegment(String raw) {
        if (raw == null || raw.isBlank()) {
            return "_";
        }
        String replaced = raw.trim().replace('/', '_');
        replaced = NON_SEGMENT_CHAR.matcher(replaced).replaceAll("_");
        replaced = replaced.replaceAll("^_+|_+$", "");
        return replaced.isEmpty() ? "_" : replaced;
    }
}
