package nzi.fhir.validator.core.service;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.junit5.Timeout;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.sqlclient.Tuple;
import nzi.fhir.validator.ServiceRegistry;
import nzi.fhir.validator.testcontainers.BaseTestContainer;
import nzi.fhir.validator.testsupport.AppHarness;
import nzi.fhir.validator.testsupport.StubRegistry;
import nzi.fhir.validator.testsupport.TestPackages;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Spec 015 US2 (T011): {@code GET /igs} lists stored packages with source, size, owner and sharing, filtered by
 * organisation and ordered by name, then version order (FR-007 to FR-011).
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 180, timeUnit = TimeUnit.SECONDS)
class PackageListIT extends BaseTestContainer {
    private static final String SCHEMA = nzi.fhir.validator.core.config.ApplicationConfig.DB_POSTGRES_SCHEMA_NAME;

    private AppHarness app;
    private StubRegistry registry;

    private Future<AppHarness> start(Vertx vertx, boolean publicMode) {
        resetSchema();
        registry = new StubRegistry()
                .add("list.reg", "1.0.0", TestPackages.npmPackage("list.reg", "1.0.0", Map.of("list.dep", "2.0.0"), List.of()))
                .add("list.dep", "2.0.0", TestPackages.npmPackage("list.dep", "2.0.0", Map.of(), List.of()));
        return registry.start(vertx).compose(r -> {
            JsonObject config = AppHarness.baseConfig(getPostgresHost(), getPostgresPort(), POSTGRES_DATABASE,
                    POSTGRES_USERNAME, POSTGRES_PASSWORD);
            config.put("packages", new JsonObject().put("sources", registry.url()).put("registryEnabled", true)
                    .put("allowInsecureSources", true));
            if (publicMode) {
                config.put("fhir", new JsonObject().put("enabledVersions", "R4"));
                config.getJsonObject("auth").put("globalDisabledAclSecurity", true);
            }
            return AppHarness.start(vertx, config);
        }).compose(a -> {
            app = a;
            return a.awaitReady(120_000).map(a);
        });
    }

    @AfterEach
    void tearDown(VertxTestContext ctx) {
        (app == null ? Future.<Void>succeededFuture() : app.stop())
                .eventually(() -> registry == null ? Future.succeededFuture() : registry.stop())
                .onComplete(ar -> ctx.completeNow());
    }

    private ServiceRegistry services() {
        return app.bootstrap().services();
    }

    private Future<JsonArray> list(String key) {
        HttpRequest<Buffer> request = app.client().get(app.port(), "localhost", "/igs").timeout(30_000);
        if (key != null) {
            AppHarness.as(request, key);
        }
        return request.send().map(r -> {
            assertEquals(200, r.statusCode(), r.bodyAsString());
            return r.bodyAsJsonObject().getJsonArray("packages");
        });
    }

    private static JsonObject entry(JsonArray packages, String name, String version) {
        return packages.stream().map(JsonObject.class::cast)
                .filter(e -> e.getString("name").equals(name) && e.getString("version").equals(version))
                .findFirst().orElse(null);
    }

    @Test
    void sourceSizeDependenciesAndOrder(Vertx vertx, VertxTestContext ctx) {
        byte[] uploaded = TestPackages.profilePackage("list.up", "1.0.0");
        start(vertx, false)
                .compose(a -> AppHarness.asAdmin(app.client().post(app.port(), "localhost", "/igs/register")).timeout(60_000)
                        .sendJsonObject(new JsonObject().put("name", "list.reg").put("version", "1.0.0")))
                .compose(r -> {
                    ctx.verify(() -> assertEquals(200, r.statusCode(), r.bodyAsString()));
                    return services().igPackageService().registerIg(uploaded, false);
                })
                .compose(v -> services().igPackageService().registerIg(TestPackages.profilePackage("list.url", "1.0.0"), false, "URL"))
                .compose(v -> services().igPackageService().registerIg(TestPackages.profilePackage("list.old", "1.0.0"), false))
                .compose(v -> services().pool().preparedQuery("UPDATE " + SCHEMA + ".fhir_implementation_guides SET source = 'UNKNOWN' "
                        + "WHERE ig_package_id = $1").execute(Tuple.of("list.old")))
                .compose(v -> services().igPackageService().registerIg(TestPackages.profilePackage("list.ord", "1.10.0"), false))
                .compose(v -> services().igPackageService().registerIg(TestPackages.profilePackage("list.ord", "1.9.0"), false))
                .compose(v -> services().igPackageService().registerIg(TestPackages.profilePackage("list.ord", "1.10.0-ballot"), false))
                .compose(v -> list(AppHarness.ADMIN_KEY))
                .onComplete(ctx.succeeding(packages -> ctx.verify(() -> {
                    assertEquals("downloaded", entry(packages, "list.reg", "1.0.0").getString("source"));
                    assertEquals("downloaded", entry(packages, "list.dep", "2.0.0").getString("source"),
                            "a dependency stored by a registration is listed");
                    assertEquals("uploaded", entry(packages, "list.up", "1.0.0").getString("source"));
                    assertEquals("downloaded", entry(packages, "list.url", "1.0.0").getString("source"));
                    assertEquals("unknown", entry(packages, "list.old", "1.0.0").getString("source"));
                    assertEquals(uploaded.length, entry(packages, "list.up", "1.0.0").getLong("size"));
                    JsonObject up = entry(packages, "list.up", "1.0.0");
                    assertEquals("system", up.getString("owner"));
                    assertTrue(up.getBoolean("shareable"));
                    List<String> order = packages.stream().map(JsonObject.class::cast)
                            .map(e -> e.getString("name") + "#" + e.getString("version")).toList();
                    assertEquals(List.of("list.dep#2.0.0", "list.old#1.0.0", "list.ord#1.9.0", "list.ord#1.10.0-ballot",
                            "list.ord#1.10.0", "list.reg#1.0.0", "list.up#1.0.0", "list.url#1.0.0"), order);
                    ctx.completeNow();
                })));
    }

    @Test
    void anEmptyStoreListsNothing(Vertx vertx, VertxTestContext ctx) {
        start(vertx, false).compose(a -> list(AppHarness.ADMIN_KEY))
                .onComplete(ctx.succeeding(packages -> ctx.verify(() -> {
                    assertEquals(new JsonArray(), packages);
                    ctx.completeNow();
                })));
    }

    @Test
    void anotherOrganisationsPrivatePackageIsHidden(Vertx vertx, VertxTestContext ctx) {
        UUID[] orgs = new UUID[2];
        String[] keys = new String[2];
        start(vertx, false)
                .compose(a -> Future.all(TestPackages.createOrganisation(services().pool(), "orgx"),
                        TestPackages.createOrganisation(services().pool(), "orgy")))
                .compose(cf -> {
                    orgs[0] = cf.resultAt(0);
                    orgs[1] = cf.resultAt(1);
                    return Future.all(TestPackages.createKey(services().pool(), orgs[0], "x-admin", "ADMIN"),
                            TestPackages.createKey(services().pool(), orgs[1], "y-admin", "ADMIN"));
                })
                .compose(cf -> {
                    keys[0] = cf.resultAt(0);
                    keys[1] = cf.resultAt(1);
                    return TestPackages.storePackage(services(), TestPackages.profilePackage("x.priv", "1.0.0"))
                            .compose(v -> TestPackages.setPackageAccess(services().pool(), "x.priv#1.0.0", orgs[0], false))
                            .compose(v -> TestPackages.storePackage(services(), TestPackages.profilePackage("x.shared", "1.0.0")))
                            .compose(v -> TestPackages.setPackageAccess(services().pool(), "x.shared#1.0.0", orgs[0], true));
                })
                .compose(v -> Future.all(list(keys[0]), list(keys[1]), list(AppHarness.ADMIN_KEY)))
                .onComplete(ctx.succeeding(cf -> ctx.verify(() -> {
                    JsonArray x = cf.resultAt(0);
                    JsonArray y = cf.resultAt(1);
                    JsonArray system = cf.resultAt(2);
                    assertNotNull(entry(x, "x.priv", "1.0.0"), "the owner sees its private package");
                    assertNull(entry(y, "x.priv", "1.0.0"), "another organisation's private package is hidden");
                    assertNotNull(entry(system, "x.priv", "1.0.0"), "the system organisation sees every package");
                    JsonObject shared = entry(y, "x.shared", "1.0.0");
                    assertEquals("orgx", shared.getString("owner"));
                    assertTrue(shared.getBoolean("shareable"));
                    assertFalse(entry(x, "x.priv", "1.0.0").getBoolean("shareable"));
                    ctx.completeNow();
                })));
    }

    @Test
    void publicModeListsEveryPackageWithoutAKey(Vertx vertx, VertxTestContext ctx) {
        start(vertx, true)
                .compose(a -> TestPackages.createOrganisation(services().pool(), "orgx"))
                .compose(x -> TestPackages.storePackage(services(), TestPackages.profilePackage("pub.priv", "1.0.0"))
                        .compose(v -> TestPackages.setPackageAccess(services().pool(), "pub.priv#1.0.0", x, false)))
                .compose(v -> list(null))
                .onComplete(ctx.succeeding(packages -> ctx.verify(() -> {
                    assertEquals(List.of("pub.priv#1.0.0"), packages.stream().map(JsonObject.class::cast)
                            .map(e -> e.getString("name") + "#" + e.getString("version")).collect(Collectors.toList()));
                    ctx.completeNow();
                })));
    }

    /** Spec 015 T028 (FR-013, edge case "Public mode"): without a key, any unused package can be deleted. */
    @Test
    void publicModeDeletesWithoutAKey(Vertx vertx, VertxTestContext ctx) {
        start(vertx, true)
                .compose(a -> TestPackages.createOrganisation(services().pool(), "orgx"))
                .compose(x -> TestPackages.storePackage(services(), TestPackages.profilePackage("pub.other", "1.0.0"))
                        .compose(v -> TestPackages.setPackageAccess(services().pool(), "pub.other#1.0.0", x, false)))
                .compose(v -> TestPackages.includePackage(services(), TestPackages.profilePackage("pub.used", "1.0.0"),
                        "pub.used", "1.0.0"))
                .compose(v -> app.client().delete(app.port(), "localhost", "/igs/pub.other/1.0.0").timeout(30_000).send())
                .compose(r -> {
                    ctx.verify(() -> assertEquals(204, r.statusCode(), r.bodyAsString()));
                    return app.client().delete(app.port(), "localhost", "/igs/pub.used/1.0.0").timeout(30_000).send();
                })
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    nzi.fhir.validator.testsupport.ContractAssertions.assertProblem(r, 409, "package-in-use");
                    assertEquals(new JsonArray().add(new JsonObject().put("fhirVersion", "R4").put("context", "pub.used#1.0.0")),
                            r.bodyAsJsonObject().getJsonArray("usedBy"));
                    ctx.completeNow();
                })));
    }
}
