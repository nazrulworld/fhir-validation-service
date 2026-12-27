package nzi.fhir.validator.testsupport;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Shared assertions for the HTTP contract (contracts/http-api.md).
 */
public final class ContractAssertions {

    private ContractAssertions() {
    }

    /**
     * The response is an RFC 9457 problem with the given status and type, without internal details.
     */
    /** Spec 010 FR-010: a refusal (4xx, 503) carries none of the X-Tx-* headers; only a 200 reports the setting used. */
    public static void assertNoTxHeaders(HttpResponse<Buffer> r) {
        assertNull(r.getHeader("X-Tx-Mode"), "refusals carry no X-Tx-* header");
        assertNull(r.getHeader("X-Tx-Server"), "refusals carry no X-Tx-* header");
        assertNull(r.getHeader("X-Tx-Source"), "refusals carry no X-Tx-* header");
    }

    public static JsonObject assertProblem(HttpResponse<Buffer> r, int status, String type) {
        assertEquals(status, r.statusCode(), r.bodyAsString());
        assertNotNull(r.getHeader("Content-Type"), "Content-Type missing");
        assertTrue(r.getHeader("Content-Type").startsWith("application/problem+json"), r.getHeader("Content-Type"));
        JsonObject body = r.bodyAsJsonObject();
        assertTrue(body.getString("type").endsWith("/" + type), "type: " + body.getString("type"));
        assertEquals(status, body.getInteger("status"));
        assertNotNull(body.getString("title"));
        assertNotNull(body.getString("correlationId"));
        assertEquals(r.getHeader("X-Request-Id"), body.getString("correlationId"));
        String text = r.bodyAsString();
        assertFalse(text.contains("java.") || text.contains("Exception") || text.contains("\tat "), "internal details leaked: " + text);
        return body;
    }

    /**
     * Every top-level field of {@code body} is a property declared by {@code components.schemas.<schema>} in
     * {@code openapi.yaml}, and {@code required} properties are declared there too.
     */
    @SuppressWarnings("unchecked")
    public static void assertDeclaredBySchema(JsonObject body, String schema, String... required) {
        java.util.Map<String, Object> properties = schemaProperties(schema);
        for (String field : body.fieldNames()) {
            assertTrue(properties.containsKey(field), "openapi.yaml " + schema + " does not declare '" + field + "'");
        }
        for (String field : required) {
            assertTrue(properties.containsKey(field), "openapi.yaml " + schema + " does not declare '" + field + "'");
        }
    }

    /**
     * As {@link #assertDeclaredBySchema}, for an object nested in {@code schema}: {@code path} names the properties to
     * descend through; an array property descends into its {@code items}.
     */
    @SuppressWarnings("unchecked")
    public static void assertDeclaredAt(JsonObject body, String schema, java.util.List<String> path, String... required) {
        java.util.Map<String, Object> properties = schemaProperties(schema);
        for (String segment : path) {
            java.util.Map<String, Object> node = (java.util.Map<String, Object>) properties.get(segment);
            assertNotNull(node, "openapi.yaml " + schema + " has no '" + segment + "' on the path " + path);
            if (node.containsKey("items")) {
                node = (java.util.Map<String, Object>) node.get("items");
            }
            properties = (java.util.Map<String, Object>) node.get("properties");
            assertNotNull(properties, "openapi.yaml " + schema + " '" + segment + "' declares no properties");
        }
        for (String field : body.fieldNames()) {
            assertTrue(properties.containsKey(field), "openapi.yaml " + schema + " " + path + " does not declare '" + field + "'");
        }
        for (String field : required) {
            assertTrue(properties.containsKey(field), "openapi.yaml " + schema + " " + path + " does not declare '" + field + "'");
        }
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, Object> schemaProperties(String schema) {
        try (java.io.InputStream in = ContractAssertions.class.getResourceAsStream("/openapi.yaml")) {
            java.util.Map<String, Object> root = new org.yaml.snakeyaml.Yaml().load(java.util.Objects.requireNonNull(in));
            java.util.Map<String, Object> schemas = (java.util.Map<String, Object>)
                    ((java.util.Map<String, Object>) root.get("components")).get("schemas");
            java.util.Map<String, Object> definition = (java.util.Map<String, Object>) schemas.get(schema);
            assertNotNull(definition, "openapi.yaml has no schema " + schema);
            return properties(schemas, definition);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** The declared properties of a schema; an {@code allOf} merges the properties of its parts ({@code $ref}s followed). */
    @SuppressWarnings("unchecked")
    private static java.util.Map<String, Object> properties(java.util.Map<String, Object> schemas,
                                                            java.util.Map<String, Object> definition) {
        Object ref = definition.get("$ref");
        if (ref instanceof String r) {
            return properties(schemas, (java.util.Map<String, Object>) schemas.get(r.substring(r.lastIndexOf('/') + 1)));
        }
        java.util.Map<String, Object> result = new java.util.LinkedHashMap<>();
        if (definition.get("properties") instanceof java.util.Map<?, ?> own) {
            result.putAll((java.util.Map<String, Object>) own);
        }
        if (definition.get("allOf") instanceof java.util.List<?> parts) {
            for (Object part : parts) {
                java.util.Map<String, Object> merged = properties(schemas, (java.util.Map<String, Object>) part);
                if (merged != null) {
                    result.putAll(merged);
                }
            }
        }
        return result.isEmpty() && !definition.containsKey("properties") && !definition.containsKey("allOf") ? null : result;
    }
}
