package nzi.fhir.validator.web.endpoint;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.Timeout;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import nzi.fhir.validator.testcontainers.BaseTestContainer;
import nzi.fhir.validator.testsupport.AppHarness;
import nzi.fhir.validator.testsupport.Fixtures;
import nzi.fhir.validator.testsupport.TestPackages;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static nzi.fhir.validator.testsupport.ContractAssertions.assertProblem;
import static org.junit.jupiter.api.Assertions.*;

/**
 * HTTP contract of the {@code /igs/*} operations (FR-020, FR-023: B11, B21).
 */
@ExtendWith(VertxExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 120, timeUnit = TimeUnit.SECONDS)
class IgPackageApiContractTest extends BaseTestContainer {

    private AppHarness app;
    private HttpServer packageHost;

    @BeforeAll
    void setUp(Vertx vertx, VertxTestContext ctx) {
        startContainers();
        resetSchema();
        Buffer dk = Fixtures.buffer(Fixtures.DK_CORE_IG);
        vertx.createHttpServer()
                .requestHandler(req -> {
                    if (req.path().equals("/dk.tgz")) {
                        req.response().putHeader("Content-Type", "application/gzip").end(dk);
                    } else {
                        req.response().setStatusCode(404).end();
                    }
                })
                .listen(0)
                .compose(server -> {
                    packageHost = server;
                    JsonObject config = AppHarness.baseConfig(getPostgresHost(), getPostgresPort(), POSTGRES_DATABASE, POSTGRES_USERNAME, POSTGRES_PASSWORD);
                    // A local http package host: allowed only through the dev-profile switch.
                    // The package host doubles as the only registry (it answers 404 for unknown packages).
                    config.put("packages", new JsonObject().put("sources", "http://localhost:" + server.actualPort())
                            .put("allowInsecureSources", true).put("maxCompressedMb", 1));
                    return AppHarness.start(vertx, config);
                })
                .compose(a -> {
                    app = a;
                    return a.awaitReady(90_000);
                })
                .onComplete(ctx.succeedingThenComplete());
    }

    @AfterAll
    void tearDown(VertxTestContext ctx) {
        (app == null ? Future.<Void>succeededFuture() : app.stop())
                .eventually(() -> packageHost == null ? Future.succeededFuture() : packageHost.close())
                .onComplete(ar -> ctx.completeNow());
    }

    protected Future<io.vertx.ext.web.client.HttpResponse<Buffer>> registerFromUrl(String url) {
        return AppHarness.asAdmin(app.client().post(app.port(), "localhost", "/igs/register")).timeout(10_000)
                .sendJsonObject(new JsonObject().put("downloadUrl", url));
    }

    @Test
    void downloadReportsActualNameAndVersion(VertxTestContext ctx) {
        registerFromUrl("http://localhost:" + packageHost.actualPort() + "/dk.tgz")
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertEquals(200, r.statusCode(), r.bodyAsString());
                    assertEquals("hl7.fhir.dk.core", r.bodyAsJsonObject().getString("name"));
                    assertEquals("3.4.0", r.bodyAsJsonObject().getString("version"), "B11: version, not name");
                    // Spec 004 FR-030: every registration response says whether an archive was downloaded.
                    assertEquals(Boolean.TRUE, r.bodyAsJsonObject().getBoolean("downloaded"), "a URL registration downloads the archive");
                    assertEquals(new io.vertx.core.json.JsonArray(), r.bodyAsJsonObject().getJsonArray("warnings"));
                    // Spec 005 FR-020: the stored package's owner and sharing.
                    assertEquals("system", r.bodyAsJsonObject().getString("owner"));
                    assertEquals(Boolean.TRUE, r.bodyAsJsonObject().getBoolean("shareable"));
                    ctx.completeNow();
                })));
    }

    @Test
    void downloadOfMissingFileIs404(VertxTestContext ctx) {
        registerFromUrl("http://localhost:" + packageHost.actualPort() + "/missing.tgz")
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertProblem(r, 404, "package-not-found");
                    ctx.completeNow();
                })));
    }

    @Test
    void registerUnknownPackageByNameIs404Promptly(VertxTestContext ctx) {
        long start = System.currentTimeMillis();
        AppHarness.asAdmin(app.client().post(app.port(), "localhost", "/igs/register")).timeout(5_000)
                .sendJsonObject(new JsonObject().put("name", "no.such.pkg").put("version", "9.9.9"))
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertProblem(r, 404, "package-not-found");
                    assertTrue(System.currentTimeMillis() - start < 5_000);
                    ctx.completeNow();
                })));
    }

    @Test
    void uploadOverTheCompressedLimitIsRefusedBeforeReading(Vertx vertx, VertxTestContext ctx) throws java.io.IOException {
        java.nio.file.Path big = java.nio.file.Files.createTempFile("too-big", ".tgz");
        java.nio.file.Files.write(big, new byte[2 * 1024 * 1024]);
        AppHarness.asAdmin(app.client().post(app.port(), "localhost", "/igs/upload")).timeout(10_000)
                .sendMultipartForm(io.vertx.ext.web.multipart.MultipartForm.create()
                        .binaryFileUpload("file", "too-big.tgz", big.toString(), "application/gzip"))
                .compose(r -> {
                    ctx.verify(() -> assertProblem(r, 413, "package-too-large"));
                    return app.bootstrap().services().pool().query(
                            "SELECT count(*) FROM fhir_validator_schema.fhir_implementation_guides WHERE source = 'UPLOAD'").execute();
                })
                .onComplete(ctx.succeeding(rows -> ctx.verify(() -> {
                    assertEquals(0L, rows.iterator().next().getLong(0), "nothing stored");
                    ctx.completeNow();
                })));
    }

    /** Spec 006 FR-010, FR-017: a series resolves to a concrete version and the response echoes the request. */
    @Test
    void registerWithASeriesReportsTheConcreteAndTheRequestedVersion(VertxTestContext ctx) {
        app.bootstrap().services().igPackageService()
                .registerIg(TestPackages.npmPackage("ct.series", "1.2.3", Map.of(), List.of()))
                .compose(p -> AppHarness.asAdmin(app.client().post(app.port(), "localhost", "/igs/register")).timeout(10_000)
                        .sendJsonObject(new JsonObject().put("name", "ct.series").put("version", "1.2.x")))
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertEquals(200, r.statusCode(), r.bodyAsString());
                    JsonObject body = r.bodyAsJsonObject();
                    assertEquals("1.2.3", body.getString("version"));
                    assertEquals("1.2.x", body.getString("requestedVersion"));
                    assertEquals(Boolean.FALSE, body.getBoolean("downloaded"));
                    nzi.fhir.validator.testsupport.ContractAssertions.assertDeclaredBySchema(body, "IgRegistrationResponse",
                            "requestedVersion");
                    ctx.completeNow();
                })));
    }

    /** Spec 006 FR-002: a malformed series is a client error, not a literal version. */
    @Test
    void registerWithAMalformedSeriesIs400(VertxTestContext ctx) {
        AppHarness.asAdmin(app.client().post(app.port(), "localhost", "/igs/register")).timeout(5_000)
                .sendJsonObject(new JsonObject().put("name", "ct.series").put("version", "1.x.3"))
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    JsonObject problem = assertProblem(r, 400, "invalid-request");
                    assertEquals("Version series must be N.x, N.x.x or N.N.x (for example 1.2.x)", problem.getString("detail"));
                    ctx.completeNow();
                })));
    }

    @Test
    void registerWithoutNameOrUrlIs400(VertxTestContext ctx) {
        AppHarness.asAdmin(app.client().post(app.port(), "localhost", "/igs/register")).timeout(5_000).sendJsonObject(new JsonObject())
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertProblem(r, 400, "invalid-request");
                    ctx.completeNow();
                })));
    }

    /** Source URL: uploadOverTheCompressedLimitIsRefusedBeforeReading counts UPLOAD rows in the shared schema. */
    private Future<Void> storeAsUrl(byte[] tgz) {
        return app.bootstrap().services().igPackageService().registerIg(tgz, false, "URL").mapEmpty();
    }

    private Future<io.vertx.ext.web.client.HttpResponse<Buffer>> profiles(String name, String version) {
        return app.client().get(app.port(), "localhost", "/igs/" + name + "/" + version + "/profiles")
                .putHeader("Authorization", AppHarness.VALIDATOR_AUTH).timeout(10_000).send();
    }

    /** Spec 016 US1, FR-005, FR-005a, FR-006, FR-008, SC-002: read from the resources, sorted, unreadable reported. */
    @Test
    void profilesOfStoredPackage(VertxTestContext ctx) {
        String base = "http://example.org/fhir/StructureDefinition/";
        Map<String, String> files = new java.util.LinkedHashMap<>();
        files.put("package/StructureDefinition-foo.json", TestPackages.requiredPatientElements(base + "zz-bar-profile", "gender").encode());
        files.put("package/StructureDefinition-aa.json", TestPackages.requiredPatientElements(base + "aa-profile", "birthDate").encode());
        files.put("package/broken.json", "{\"resourceType\": ");
        storeAsUrl(TestPackages.rawPackage("contract.profiles", "1.0.0", files))
                .compose(v -> profiles("contract.profiles", "1.0.0"))
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertEquals(200, r.statusCode(), r.bodyAsString());
                    JsonObject body = r.bodyAsJsonObject();
                    nzi.fhir.validator.testsupport.ContractAssertions.assertDeclaredBySchema(body, "PackageProfileList",
                            "name", "version", "profiles", "unreadable");
                    assertEquals("contract.profiles", body.getString("name"));
                    assertEquals("1.0.0", body.getString("version"));
                    List<String> urls = new java.util.ArrayList<>();
                    for (Object entry : body.getJsonArray("profiles")) {
                        nzi.fhir.validator.testsupport.ContractAssertions.assertDeclaredBySchema((JsonObject) entry, "PackageProfile", "url");
                        urls.add(((JsonObject) entry).getString("url"));
                    }
                    assertEquals(List.of(base + "aa-profile", base + "zz-bar-profile"), urls);
                    assertTrue(urls.contains(base + "zz-bar-profile"), "found by exact canonical URL, not file name");
                    assertEquals(List.of("broken.json"), body.getJsonArray("unreadable").getList());
                    ctx.completeNow();
                })));
    }

    /** Spec 016 US1-5, FR-009: a package without StructureDefinitions is a valid, empty answer. */
    @Test
    void profilesOfPackageWithoutStructureDefinitions(VertxTestContext ctx) {
        storeAsUrl(TestPackages.rawPackage("contract.empty", "1.0.0", Map.of()))
                .compose(v -> profiles("contract.empty", "1.0.0"))
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertEquals(200, r.statusCode(), r.bodyAsString());
                    assertTrue(r.bodyAsJsonObject().getJsonArray("profiles").isEmpty());
                    assertTrue(r.bodyAsJsonObject().getJsonArray("unreadable").isEmpty());
                    ctx.completeNow();
                })));
    }

    /** Spec 016 US2-6, FR-004. */
    @Test
    void profilesOfUnknownPackageIs404(VertxTestContext ctx) {
        profiles("unknown.pkg", "1.0.0").onComplete(ctx.succeeding(r -> ctx.verify(() -> {
            assertProblem(r, 404, "package-not-found");
            ctx.completeNow();
        })));
    }

    /** Spec 016 FR-009a: the version is matched exactly, as for /dependencies. */
    @Test
    void profilesWithVersionSeriesIs404(VertxTestContext ctx) {
        storeAsUrl(TestPackages.rawPackage("contract.series", "1.2.0", Map.of()))
                .compose(v -> Future.all(profiles("contract.series", "1.2.x"), profiles("contract.series", "latest")))
                .onComplete(ctx.succeeding(cf -> ctx.verify(() -> {
                    assertProblem(cf.resultAt(0), 404, "package-not-found");
                    assertProblem(cf.resultAt(1), 404, "package-not-found");
                    ctx.completeNow();
                })));
    }

    /** Spec 016 SC-001: a real published IG; the expected URL is read from the profile fixture itself. */
    @Test
    void dkCoreProfilesIncludeDkCorePatient(VertxTestContext ctx) {
        String expected = new JsonObject(Fixtures.buffer("fhir/profiles/dk/StructureDefinition-dk-core-patient.json")).getString("url");
        storeAsUrl(Fixtures.bytes(Fixtures.DK_CORE_IG))
                .compose(p -> profiles("hl7.fhir.dk.core", "3.4.0"))
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertEquals(200, r.statusCode(), r.bodyAsString());
                    List<String> urls = r.bodyAsJsonObject().getJsonArray("profiles").stream()
                            .map(e -> ((JsonObject) e).getString("url")).toList();
                    assertTrue(urls.contains(expected), expected + " not in " + urls);
                    assertTrue(r.bodyAsJsonObject().getJsonArray("unreadable").isEmpty());
                    ctx.completeNow();
                })));
    }

    /** Spec 016 FR-010: a stored archive that no longer parses is a 500 problem without internal detail. */
    @Test
    void profilesOfCorruptStoredArchiveIs500(VertxTestContext ctx) {
        String schema = nzi.fhir.validator.core.config.ApplicationConfig.DB_POSTGRES_SCHEMA_NAME;
        var pool = app.bootstrap().services().pool();
        pool.preparedQuery("INSERT INTO " + schema + ".fhir_implementation_guides "
                        + "(ig_package_id, ig_package_version, ig_package_meta, dependencies, content_raw, source) "
                        + "VALUES ($1, $2, '{}'::jsonb, $3, $4, 'URL')")
                .execute(io.vertx.sqlclient.Tuple.of("contract.corrupt", "1.0.0", new String[0], Buffer.buffer("not a gzip archive")))
                .compose(v -> profiles("contract.corrupt", "1.0.0"))
                .compose(r -> pool.preparedQuery("DELETE FROM " + schema + ".fhir_implementation_guides "
                                + "WHERE ig_package_id = $1").execute(io.vertx.sqlclient.Tuple.of("contract.corrupt"))
                        .map(r))
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    JsonObject problem = assertProblem(r, 500, "internal-error");
                    String detail = problem.getString("detail", "");
                    assertFalse(detail.contains("Exception") || detail.toLowerCase(java.util.Locale.ROOT).contains("gzip"),
                            "no internal detail: " + detail);
                    ctx.completeNow();
                })));
    }

    /** Spec 016 edge case: path parameters are decoded before lookup, as for /dependencies. */
    @Test
    void profilesOfUrlEncodedPathParameters(VertxTestContext ctx) {
        storeAsUrl(TestPackages.rawPackage("contract.encoded", "1.0.0+build.1", Map.of()))
                .compose(v -> Future.all(profiles("contract.encoded", "1.0.0%2Bbuild.1"),
                        app.client().get(app.port(), "localhost", "/igs/contract.encoded/1.0.0%2Bbuild.1/dependencies")
                                .putHeader("Authorization", AppHarness.VALIDATOR_AUTH).timeout(10_000).send()))
                .onComplete(ctx.succeeding(cf -> ctx.verify(() -> {
                    io.vertx.ext.web.client.HttpResponse<Buffer> profiles = cf.resultAt(0);
                    io.vertx.ext.web.client.HttpResponse<Buffer> dependencies = cf.resultAt(1);
                    assertEquals(200, profiles.statusCode(), profiles.bodyAsString());
                    assertEquals("1.0.0+build.1", profiles.bodyAsJsonObject().getString("version"));
                    assertEquals(dependencies.statusCode(), profiles.statusCode(), dependencies.bodyAsString());
                    ctx.completeNow();
                })));
    }

    /** Spec 016 US3, FR-012: the deprecated file listing stays deprecated and points clients to /profiles. */
    @Test
    @SuppressWarnings("unchecked")
    void conformanceOperationPointsToProfiles() throws java.io.IOException {
        java.util.Map<String, Object> root;
        try (java.io.InputStream in = getClass().getResourceAsStream("/openapi.yaml")) {
            root = new org.yaml.snakeyaml.Yaml().load(java.util.Objects.requireNonNull(in));
        }
        java.util.Map<String, Object> paths = (java.util.Map<String, Object>) root.get("paths");
        java.util.Map<String, Object> get = (java.util.Map<String, Object>)
                ((java.util.Map<String, Object>) paths.get("/igs/{name}/{version}/conformance")).get("get");
        assertEquals(Boolean.TRUE, get.get("deprecated"));
        assertTrue(String.valueOf(get.get("description")).contains("/igs/{name}/{version}/profiles"),
                "description: " + get.get("description"));
    }

    @Test
    void dependenciesOfUnknownPackageIs404(VertxTestContext ctx) {
        app.client().get(app.port(), "localhost", "/igs/unknown.pkg/1.0.0/dependencies").putHeader("Authorization", AppHarness.VALIDATOR_AUTH).timeout(5_000).send()
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertProblem(r, 404, "package-not-found");
                    ctx.completeNow();
                })));
    }

    @Test
    void dependenciesAndFileListingOfStoredPackage(VertxTestContext ctx) {
        app.bootstrap().services().igPackageService().registerIg(Fixtures.bytes(Fixtures.DK_CORE_IG))
                .compose(p -> app.client().get(app.port(), "localhost", "/igs/hl7.fhir.dk.core/3.4.0/dependencies").putHeader("Authorization", AppHarness.VALIDATOR_AUTH).send())
                .compose(deps -> {
                    ctx.verify(() -> {
                        assertEquals(200, deps.statusCode(), deps.bodyAsString());
                        assertFalse(deps.bodyAsJsonObject().getJsonArray("dependencies").isEmpty());
                    });
                    return app.client().get(app.port(), "localhost", "/igs/hl7.fhir.dk.core/3.4.0/conformance").putHeader("Authorization", AppHarness.VALIDATOR_AUTH).send();
                })
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertEquals(200, r.statusCode(), r.bodyAsString());
                    JsonObject body = r.bodyAsJsonObject();
                    assertFalse(body.containsKey("conformance"), "B21: no fake conformance verdict");
                    assertFalse(body.getJsonArray("files").isEmpty());
                    ctx.completeNow();
                })));
    }

    /**
     * CHK038: an IG declared for another FHIR version is refused before anything is committed.
     */
    @Test
    void includeOfAnIgForAnotherFhirVersionIs400(VertxTestContext ctx) {
        var services = app.bootstrap().services();
        // Source URL: uploadOverTheCompressedLimitIsRefusedBeforeReading counts UPLOAD rows in the shared schema.
        services.igPackageService().registerIg(TestPackages.npmPackage("example.r4only", "1.0.0", Map.of(), List.of()), false, "URL")
                .compose(p -> AppHarness.asAdmin(app.client().post(app.port(), "localhost", "/R5/validator")).timeout(10_000)
                        .sendJsonObject(new JsonObject().put("igPackageId", "example.r4only").put("igPackageVersion", "1.0.0")))
                .compose(r -> {
                    ctx.verify(() -> {
                        assertEquals(400, r.statusCode(), r.bodyAsString());
                        JsonObject problem = r.bodyAsJsonObject();
                        assertTrue(problem.getString("type").endsWith("/invalid-request"), problem.encode());
                        assertTrue(problem.getString("detail").contains("R4") && problem.getString("detail").contains("R5"),
                                problem.encode());
                    });
                    return nzi.fhir.validator.core.service.ConfigRevisionRepository.current(services.pool());
                })
                .onComplete(ctx.succeeding(rows -> ctx.verify(() -> {
                    assertEquals(List.of(), rows.get(nzi.fhir.validator.core.enums.SupportedFhirVersion.R5).included(),
                            "nothing was committed for R5");
                    ctx.completeNow();
                })));
    }

    private Future<io.vertx.ext.web.client.HttpResponse<Buffer>> include(String name) {
        return AppHarness.asAdmin(app.client().post(app.port(), "localhost", "/R4/validator")).timeout(10_000)
                .sendJsonObject(new JsonObject().put("igPackageId", name).put("igPackageVersion", "1.0.0"));
    }

    private void restoreLocalApply() {
        var services = app.bootstrap().services();
        services.igPackageService().setApplyLocally(services.configSync()::syncNow);
        services.igPackageService().setLocalApplyWaitMs(10_000);
    }

    /**
     * Constitution IV regression: a committed include whose local apply fails reports curated text, never the cause.
     */
    @Test
    void includeWarningsContainNoInternalMessages(VertxTestContext ctx) {
        var igs = app.bootstrap().services().igPackageService();
        igs.registerIg(TestPackages.npmPackage("example.warn", "1.0.0", Map.of(), List.of()))
                .compose(p -> {
                    igs.setApplyLocally(v -> Future.failedFuture(new IllegalStateException("secret-internal")));
                    return include("example.warn");
                })
                .onComplete(ar -> restoreLocalApply())
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertEquals(200, r.statusCode(), r.bodyAsString());
                    String warnings = r.bodyAsJsonObject().getJsonArray("warnings").encode();
                    assertFalse(warnings.contains("secret-internal") || warnings.contains("Exception"), warnings);
                    assertTrue(warnings.contains("/health"), warnings);
                    ctx.completeNow();
                })));
    }

    /**
     * FR-020: a slow local rebuild does not hold the include answer past the bounded wait.
     */
    @Test
    void includeAnswersWhileTheLocalRebuildIsStillRunning(VertxTestContext ctx) {
        var igs = app.bootstrap().services().igPackageService();
        igs.registerIg(TestPackages.npmPackage("example.slow", "1.0.0", Map.of(), List.of()))
                .compose(p -> {
                    igs.setApplyLocally(v -> io.vertx.core.Promise.<Void>promise().future()); // never completes
                    igs.setLocalApplyWaitMs(300);
                    return include("example.slow");
                })
                .onComplete(ar -> restoreLocalApply())
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertEquals(200, r.statusCode(), r.bodyAsString());
                    JsonObject body = r.bodyAsJsonObject();
                    assertNotNull(body.getLong("revision"));
                    assertTrue(body.getJsonArray("warnings").encode().contains("still rebuilding"), body.encode());
                    ctx.completeNow();
                })));
    }

    /** Spec 005 contracts §6: the upload form's shareable field, and its response fields. */
    @Test
    void uploadReportsOwnerAndSharingAndRefusesABadFlag(VertxTestContext ctx) throws java.io.IOException {
        java.nio.file.Path tgz = java.nio.file.Files.createTempFile("private", ".tgz");
        java.nio.file.Files.write(tgz, TestPackages.npmPackage("contract.private", "1.0.0", Map.of(), List.of()));
        AppHarness.asAdmin(app.client().post(app.port(), "localhost", "/igs/upload")).timeout(10_000)
                .sendMultipartForm(io.vertx.ext.web.multipart.MultipartForm.create().attribute("shareable", "false")
                        .binaryFileUpload("file", "private.tgz", tgz.toString(), "application/gzip"))
                .compose(r -> {
                    ctx.verify(() -> {
                        assertEquals(200, r.statusCode(), r.bodyAsString());
                        assertEquals("system", r.bodyAsJsonObject().getString("owner"));
                        assertEquals(Boolean.FALSE, r.bodyAsJsonObject().getBoolean("shareable"));
                    });
                    return AppHarness.asAdmin(app.client().post(app.port(), "localhost", "/igs/upload")).timeout(10_000)
                            .sendMultipartForm(io.vertx.ext.web.multipart.MultipartForm.create().attribute("shareable", "maybe")
                                    .binaryFileUpload("file", "private.tgz", tgz.toString(), "application/gzip"));
                })
                .compose(r -> {
                    ctx.verify(() -> assertProblem(r, 400, "invalid-request"));
                    // uploadOverTheCompressedLimitIsRefusedBeforeReading counts UPLOAD rows in the shared schema.
                    return app.bootstrap().services().igPackageService().cacheManager().removePackage("contract.private", "1.0.0");
                })
                .onComplete(ctx.succeedingThenComplete());
    }

    /** Spec 005 contracts §5: the package PATCH answers IgAccessResponse. */
    @Test
    void packageAccessChangeResponseShape(VertxTestContext ctx) {
        app.bootstrap().services().igPackageService()
                .registerIg(TestPackages.npmPackage("contract.patch", "1.0.0", Map.of(), List.of()), false, "URL")
                .compose(p -> AppHarness.asAdmin(app.client().patch(app.port(), "localhost", "/igs/contract.patch/1.0.0"))
                        .timeout(10_000).sendJsonObject(new JsonObject().put("shareable", false)))
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertEquals(200, r.statusCode(), r.bodyAsString());
                    assertEquals(new JsonObject().put("status", "success").put("name", "contract.patch").put("version", "1.0.0")
                            .put("owner", "system").put("shareable", false), r.bodyAsJsonObject());
                    ctx.completeNow();
                })));
    }

    /** Spec 007 contracts §2-3: include and PATCH carry the context's terminology setting, declared by openapi.yaml. */
    @Test
    void includeAndPatchCarryTheTerminologySetting(VertxTestContext ctx) {
        TestPackages.storePackage(app.bootstrap().services(), TestPackages.profilePackage("contract.tx", "1.0.0"))
                .compose(v -> AppHarness.asAdmin(app.client().post(app.port(), "localhost", "/R4/validator")).timeout(10_000)
                        .sendJsonObject(new JsonObject().put("igPackageId", "contract.tx").put("igPackageVersion", "1.0.0")
                                .put("terminology", new JsonObject().put("mode", "none"))))
                .compose(r -> {
                    ctx.verify(() -> {
                        assertEquals(200, r.statusCode(), r.bodyAsString());
                        nzi.fhir.validator.testsupport.ContractAssertions.assertDeclaredBySchema(r.bodyAsJsonObject(),
                                "IncludeResponse", "terminology");
                        assertEquals(new JsonObject().put("mode", "none"), r.bodyAsJsonObject().getJsonObject("terminology"));
                    });
                    // No registry list in this test JVM: R4 is on the built-in list, which has tx.fhir.org only.
                    return AppHarness.asAdmin(app.client().patch(app.port(), "localhost", "/R4/validator"))
                            .addQueryParam("ig", "contract.tx#1.0.0").timeout(10_000)
                            .sendJsonObject(new JsonObject().put("terminology",
                                    new JsonObject().put("mode", "server").put("server", "https://tx.fhir.ch/r4")));
                })
                .compose(r -> {
                    ctx.verify(() -> {
                        JsonObject problem = assertProblem(r, 503, "tx-registry-unavailable");
                        assertEquals("60", r.getHeader("Retry-After"));
                        assertEquals("https://ecosystem.hl7.org/tx-reg", problem.getString("registry"));
                    });
                    return AppHarness.asAdmin(app.client().patch(app.port(), "localhost", "/R4/validator"))
                            .addQueryParam("ig", "contract.tx#1.0.0").timeout(10_000)
                            .sendJsonObject(new JsonObject().put("terminology", new JsonObject().put("mode", "sometimes")));
                })
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertEquals(400, r.statusCode(), "the contract refuses an unknown mode: " + r.bodyAsString());
                    ctx.completeNow();
                })));
    }

    private Future<io.vertx.ext.web.client.HttpResponse<Buffer>> adminGet(String path) {
        return AppHarness.asAdmin(app.client().get(app.port(), "localhost", path)).timeout(30_000).send();
    }

    private Future<io.vertx.ext.web.client.HttpResponse<Buffer>> adminDelete(String path) {
        return AppHarness.asAdmin(app.client().delete(app.port(), "localhost", path)).timeout(30_000).send();
    }

    /** Spec 015 US2 (T010): GET /igs returns the declared shape; a validator key is 403. */
    @Test
    void listPackages(VertxTestContext ctx) {
        nzi.fhir.validator.testsupport.TestPackages.storePackage(app.bootstrap().services(),
                        nzi.fhir.validator.testsupport.TestPackages.profilePackage("contract.list", "1.0.0"))
                .compose(v -> adminGet("/igs"))
                .compose(r -> {
                    ctx.verify(() -> {
                        assertEquals(200, r.statusCode(), r.bodyAsString());
                        JsonObject body = r.bodyAsJsonObject();
                        nzi.fhir.validator.testsupport.ContractAssertions.assertDeclaredBySchema(body, "IgPackageList", "packages");
                        JsonObject entry = body.getJsonArray("packages").stream().map(JsonObject.class::cast)
                                .filter(e -> e.getString("name").equals("contract.list")).findFirst().orElseThrow();
                        nzi.fhir.validator.testsupport.ContractAssertions.assertDeclaredAt(entry, "IgPackageList",
                                java.util.List.of("packages"), "name", "version", "source", "size", "owner", "shareable");
                        assertEquals("1.0.0", entry.getString("version"));
                        assertEquals("uploaded", entry.getString("source"), "registerIg stores with source UPLOAD by default");
                        assertTrue(entry.getLong("size") > 0);
                        assertEquals("system", entry.getString("owner"));
                    });
                    return AppHarness.asValidator(app.client().get(app.port(), "localhost", "/igs")).timeout(30_000).send();
                })
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertProblem(r, 403, "forbidden");
                    ctx.completeNow();
                })));
    }

    /** Spec 015 US3 (T014): 409 package-in-use with usedBy, 204 without a body, 404, and 400 for latest or a series. */
    @Test
    void deletePackage(VertxTestContext ctx) {
        nzi.fhir.validator.ServiceRegistry services = app.bootstrap().services();
        nzi.fhir.validator.testsupport.TestPackages.includePackage(services,
                        nzi.fhir.validator.testsupport.TestPackages.profilePackage("contract.delete", "1.0.0"),
                        "contract.delete", "1.0.0")
                .compose(v -> adminDelete("/igs/contract.delete/1.0.0"))
                .compose(r -> {
                    ctx.verify(() -> {
                        JsonObject body = assertProblem(r, 409, "package-in-use");
                        nzi.fhir.validator.testsupport.ContractAssertions.assertDeclaredBySchema(body, "PackageInUseProblem", "usedBy");
                        assertEquals(new io.vertx.core.json.JsonArray().add(new JsonObject().put("fhirVersion", "R4")
                                .put("context", "contract.delete#1.0.0")), body.getJsonArray("usedBy"));
                    });
                    return AppHarness.asAdmin(app.client().delete(app.port(), "localhost", "/R4/validator?ig=contract.delete%231.0.0"))
                            .timeout(30_000).send();
                })
                .compose(r -> {
                    ctx.verify(() -> assertEquals(200, r.statusCode(), r.bodyAsString()));
                    return adminDelete("/igs/contract.delete/1.0.0");
                })
                .compose(r -> {
                    ctx.verify(() -> {
                        assertEquals(204, r.statusCode(), r.bodyAsString());
                        assertNull(r.body(), "204 has no body");
                    });
                    return adminDelete("/igs/contract.delete/1.0.0");
                })
                .compose(r -> {
                    ctx.verify(() -> assertProblem(r, 404, "package-not-found"));
                    return adminDelete("/igs/contract.delete/latest");
                })
                .compose(r -> {
                    ctx.verify(() -> assertProblem(r, 400, "invalid-request"));
                    return adminDelete("/igs/contract.delete/1.2.x");
                })
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertProblem(r, 400, "invalid-request");
                    ctx.completeNow();
                })));
    }

    /** Spec 015 T015 (k), (l): an encoded version is found; the delete is logged with package, organisation, request id. */
    @Test
    void deleteDecodesThePathAndIsLogged(VertxTestContext ctx) {
        nzi.fhir.validator.testsupport.LogCapture logs = nzi.fhir.validator.testsupport.LogCapture.start();
        TestPackages.storePackage(app.bootstrap().services(), TestPackages.profilePackage("contract.enc", "1.0.0+build.1"))
                .compose(v -> adminDelete("/igs/contract.enc/1.0.0%2Bbuild.1"))
                .onComplete(ar -> {
                    logs.close();
                    ctx.verify(() -> {
                        assertTrue(ar.succeeded(), String.valueOf(ar.cause()));
                        assertEquals(204, ar.result().statusCode(), ar.result().bodyAsString());
                        List<nzi.fhir.validator.testsupport.LogCapture.Captured> deleted = logs
                                .from(nzi.fhir.validator.core.service.IgPackageService.class.getName()).stream()
                                .filter(e -> e.message().contains("Deleted package contract.enc#1.0.0+build.1"))
                                // LogCapture sees an event once per logger it is attached to (root and nzi.fhir.validator).
                                .distinct().toList();
                        assertEquals(1, deleted.size(), "one log line per delete");
                        assertTrue(deleted.get(0).message().contains("system"), deleted.get(0).message());
                        assertEquals(ar.result().getHeader("X-Request-Id"), deleted.get(0).requestId());
                    });
                    ctx.completeNow();
                });
    }
}
