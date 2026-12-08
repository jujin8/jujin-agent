package com.jujin.agent.local.http.openapi;

/** 一个 OpenAPI 参数（path/query/header）。 */
public record ApiParameter(String name, String in, boolean required, Schema schema,
                           String description) {

    public static ApiParameter path(String name, String description) {
        return new ApiParameter(name, "path", true, Schemas.str(), description);
    }

    public static ApiParameter query(String name, Schema schema, boolean required,
                                     String description) {
        return new ApiParameter(name, "query", required, schema, description);
    }
}
