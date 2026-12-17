package com.zifang.z.search.core;

/** 带 HTTP 状态码与 ES 风格错误类型的运行时异常。 */
public class SearchException extends RuntimeException {
    private final int status;
    private final String type;

    public SearchException(int status, String type, String reason) {
        super(reason);
        this.status = status;
        this.type = type;
    }

    public SearchException(int status, String type, String reason, Throwable cause) {
        super(reason, cause);
        this.status = status;
        this.type = type;
    }

    public int getStatus() {
        return status;
    }

    public String getType() {
        return type;
    }

    public static SearchException badRequest(String reason) {
        return new SearchException(400, "illegal_argument_exception", reason);
    }

    public static SearchException indexNotFound(String index) {
        return new SearchException(404, "index_not_found_exception", "no such index [" + index + "]");
    }

    public static SearchException aliasNotFound(String alias) {
        return new SearchException(404, "aliases_not_found_exception", "aliases [" + alias + "] missing");
    }

    public static SearchException alreadyExists(String index) {
        return new SearchException(400, "resource_already_exists_exception", "index [" + index + "] already exists");
    }

    public static SearchException conflict(String reason) {
        return new SearchException(409, "version_conflict_engine_exception", reason);
    }

    public static SearchException docMissing(String index, String id) {
        return new SearchException(404, "document_missing_exception", "[" + id + "]: document missing in [" + index + "]");
    }
}
