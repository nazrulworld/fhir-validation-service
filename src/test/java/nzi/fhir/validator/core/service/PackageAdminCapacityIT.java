package nzi.fhir.validator.core.service;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Spec 015 T025 (SC-004): with 500 stored packages and 50 included contexts, listing packages and reading a context
 * answer in under 1 s, and a refused delete (usage resolved for all 50 contexts) in under 2 s. The rows are seeded by
 * SQL without bumping the configuration revision, so no validator is built.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 300, timeUnit = TimeUnit.SECONDS)
class PackageAdminCapacityIT extends BaseTestContainer {
    private static final String SCHEMA = nzi.fhir.validator.core.config.ApplicationConfig.DB_POSTGRES_SCHEMA_NAME;
    private static final int PACKAGES = 500;
    private static final int CONTEXTS = 50;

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

    /** cap.common#1.0.0, and cap.pkg.N#1.0.0 depending on it; the first 50 are included, 25 in R4 and 25 in R5. */
    private Future<Void> seed() {
        byte[] archive = TestPackages.npmPackage("cap.common", "1.0.0", Map.of(), List.of());
        List<Tuple> rows = new ArrayList<>();
        rows.add(Tuple.of("cap.common", "1.0.0", new String[0], Buffer.buffer(archive)));
        for (int i = 1; i < PACKAGES; i++) {
            rows.add(Tuple.of("cap.pkg." + i, "1.0.0", new String[]{"cap.common#1.0.0"}, Buffer.buffer(archive)));
        }
        List<String> r4 = new ArrayList<>();
        List<String> r5 = new ArrayList<>();
        for (int i = 1; i <= CONTEXTS; i++) {
            (i % 2 == 0 ? r5 : r4).add("cap.pkg." + i + "#1.0.0");
        }
        var pool = app.bootstrap().services().pool();
        return pool.withTransaction(tx -> tx.preparedQuery("INSERT INTO " + SCHEMA + ".fhir_implementation_guides "
                                + "(ig_package_id, ig_package_version, ig_package_meta, dependencies, content_raw, source) "
                                + "VALUES ($1, $2, '{}'::jsonb, $3, $4, 'UPLOAD')")
                        .executeBatch(rows)
                        .compose(v -> tx.preparedQuery("UPDATE " + SCHEMA + ".fhir_validator_logs SET included_ig_packages = $1 "
                                + "WHERE fhir_version = $2").execute(Tuple.of(r4.stream().sorted().toArray(String[]::new), "R4")))
                        .compose(v -> tx.preparedQuery("UPDATE " + SCHEMA + ".fhir_validator_logs SET included_ig_packages = $1 "
                                + "WHERE fhir_version = $2").execute(Tuple.of(r5.stream().sorted().toArray(String[]::new), "R5"))))
                .mapEmpty();
    }

    /** Elapsed ms of the second call (the first one warms up); fails unless it answers {@code status}. */
    private static Future<Long> timed(Supplier<Future<HttpResponse<Buffer>>> call, int status) {
        return call.get().compose(warm -> {
            long start = System.nanoTime();
            return call.get().map(r -> {
                assertEquals(status, r.statusCode(), r.bodyAsString());
                return (System.nanoTime() - start) / 1_000_000;
            });
        });
    }

    @Test
    void listReadAndRefusedDeleteStayWithinBudget(VertxTestContext ctx) {
        Future.<Long>succeededFuture()
                .compose(v -> timed(() -> AppHarness.asAdmin(app.client().get(app.port(), "localhost", "/igs")).send(), 200))
                .compose(list -> timed(() -> AppHarness.asAdmin(app.client().get(app.port(), "localhost", "/R4/validator")).send(), 200)
                        .compose(read -> timed(() -> AppHarness.asAdmin(app.client().delete(app.port(), "localhost",
                                "/igs/cap.common/1.0.0")).send(), 409)
                                .map(delete -> new long[]{list, read, delete})))
                .onComplete(ctx.succeeding(ms -> ctx.verify(() -> {
                    org.apache.logging.log4j.LogManager.getLogger(PackageAdminCapacityIT.class).info(
                            "SC-004: GET /igs {} ms, GET /R4/validator {} ms, refused DELETE {} ms", ms[0], ms[1], ms[2]);
                    assertTrue(ms[0] < 1_000, "GET /igs took " + ms[0] + " ms");
                    assertTrue(ms[1] < 1_000, "GET /R4/validator took " + ms[1] + " ms");
                    assertTrue(ms[2] < 2_000, "refused DELETE took " + ms[2] + " ms");
                    ctx.completeNow();
                })));
    }
}
