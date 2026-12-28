package nzi.fhir.validator.core.npm;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.junit5.Timeout;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.sqlclient.Tuple;
import nzi.fhir.validator.testcontainers.BaseTestContainer;
import nzi.fhir.validator.testsupport.AppHarness;
import nzi.fhir.validator.testsupport.TestPackages;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Spec 016 T021 (SC-004): the profiles of a package with 1,000 StructureDefinitions, each carrying a snapshot of about
 * 40 KB (about 40 MB expanded, the order of a FHIR core package), are listed in under 2 s on a warm instance, and
 * repeated requests return byte-identical bodies. The archive is seeded by SQL, as {@code PackageAdminCapacityIT}
 * does, so the test does not depend on the upload limits.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 300, timeUnit = TimeUnit.SECONDS)
class PackageProfilesCapacityIT extends BaseTestContainer {
    private static final String SCHEMA = nzi.fhir.validator.core.config.ApplicationConfig.DB_POSTGRES_SCHEMA_NAME;
    private static final int PROFILES = 1_000;
    private static final int ELEMENTS_PER_SNAPSHOT = 100;

    private AppHarness app;

    @BeforeEach
    void setUp(Vertx vertx, VertxTestContext ctx) {
        resetSchema();
        AppHarness.start(vertx, AppHarness.baseConfig(getPostgresHost(), getPostgresPort(), POSTGRES_DATABASE,
                        POSTGRES_USERNAME, POSTGRES_PASSWORD))
                .compose(a -> {
                    app = a;
                    return a.awaitReady(120_000);
                })
                .compose(v -> seed())
                .onComplete(ctx.succeedingThenComplete());
    }

    @AfterEach
    void tearDown(VertxTestContext ctx) {
        (app == null ? Future.<Void>succeededFuture() : app.stop()).onComplete(ar -> ctx.completeNow());
    }

    /** Snapshot elements with varied text, so the archive compresses like a real package rather than 1000:1. */
    private static JsonObject structureDefinition(int i, Random random) {
        JsonArray elements = new JsonArray();
        for (int e = 0; e < ELEMENTS_PER_SNAPSHOT; e++) {
            StringBuilder text = new StringBuilder();
            for (int w = 0; w < 30; w++) {
                text.append(Long.toString(random.nextLong(), 36)).append(' ');
            }
            elements.add(new JsonObject().put("id", "Patient.e" + e).put("path", "Patient.e" + e)
                    .put("short", "Element " + e).put("definition", text.toString())
                    .put("min", 0).put("max", "1").put("type", new JsonArray().add(new JsonObject().put("code", "string"))));
        }
        return new JsonObject().put("resourceType", "StructureDefinition").put("id", "p" + i)
                .put("url", "http://example.org/fhir/StructureDefinition/capacity-" + i).put("version", "1.0.0")
                .put("name", "Capacity" + i).put("status", "active").put("kind", "resource").put("abstract", false)
                .put("type", "Patient").put("derivation", "constraint")
                .put("baseDefinition", "http://hl7.org/fhir/StructureDefinition/Patient")
                .put("snapshot", new JsonObject().put("element", elements));
    }

    private Future<Void> seed() {
        Random random = new Random(16);
        Map<String, String> files = new LinkedHashMap<>();
        for (int i = 0; i < PROFILES; i++) {
            files.put("package/StructureDefinition-p" + i + ".json", structureDefinition(i, random).encode());
        }
        byte[] archive = TestPackages.rawPackage("cap.profiles", "1.0.0", files);
        return app.bootstrap().services().pool().preparedQuery("INSERT INTO " + SCHEMA + ".fhir_implementation_guides "
                        + "(ig_package_id, ig_package_version, ig_package_meta, dependencies, content_raw, source) "
                        + "VALUES ($1, $2, '{}'::jsonb, $3, $4, 'UPLOAD')")
                .execute(Tuple.of("cap.profiles", "1.0.0", new String[0], Buffer.buffer(archive)))
                .mapEmpty();
    }

    private Future<HttpResponse<Buffer>> profiles() {
        return app.client().get(app.port(), "localhost", "/igs/cap.profiles/1.0.0/profiles")
                .putHeader("Authorization", AppHarness.VALIDATOR_AUTH).timeout(60_000).send();
    }

    @Test
    void aThousandProfilesAreListedInUnderTwoSeconds(VertxTestContext ctx) {
        profiles() // warm-up
                .compose(warm -> {
                    long start = System.nanoTime();
                    return profiles().map(r -> {
                        long ms = (System.nanoTime() - start) / 1_000_000;
                        ctx.verify(() -> {
                            assertEquals(200, r.statusCode(), r.bodyAsString());
                            assertEquals(PROFILES, r.bodyAsJsonObject().getJsonArray("profiles").size());
                            assertTrue(ms < 2_000, "listing took " + ms + " ms");
                        });
                        System.out.println("PackageProfilesCapacityIT: " + PROFILES + " profiles listed in " + ms + " ms");
                        return r;
                    });
                })
                .compose(first -> profiles().map(second -> {
                    ctx.verify(() -> assertEquals(first.bodyAsString(), second.bodyAsString(), "byte-identical"));
                    return second;
                }))
                .onComplete(ctx.succeedingThenComplete());
    }
}
