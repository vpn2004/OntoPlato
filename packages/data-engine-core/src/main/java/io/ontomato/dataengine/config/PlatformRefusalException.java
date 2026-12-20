package io.ontomato.dataengine.config;

import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Structured owner refusal mapped to the unified {@code PlatformErrorBody} contract at the HTTP boundary.
 *
 * <p>Extends {@link ResponseStatusException} so existing callers and tests expecting Spring HTTP status
 * exceptions remain compatible while HTTP responses carry a stable machine-readable {@code code},
 * reader-localized {@code message}, optional {@code params}, and optional technical {@code detail}.</p>
 */
public class PlatformRefusalException extends ResponseStatusException {
    private final String code;
    private final Map<String, Object> params;
    private final String detail;

    public PlatformRefusalException(HttpStatus status, String code, String message) {
        this(status, code, message, null, null);
    }

    public PlatformRefusalException(HttpStatus status, String code, String message, Map<String, Object> params) {
        this(status, code, message, params, null);
    }

    public PlatformRefusalException(HttpStatus status, String code, String message, Map<String, Object> params, String detail) {
        super(status, message);
        this.code = code;
        this.params = params == null || params.isEmpty() ? Map.of() : Map.copyOf(params);
        this.detail = detail == null || detail.isBlank() ? null : detail;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> params() {
        return params;
    }

    public String detail() {
        return detail;
    }
}
