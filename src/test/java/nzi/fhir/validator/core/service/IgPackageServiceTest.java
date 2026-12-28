package nzi.fhir.validator.core.service;

import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.sqlclient.Pool;
import nzi.fhir.validator.core.enums.SupportedFhirVersion;
import nzi.fhir.validator.testcontainers.BaseTestContainer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(VertxExtension.class)
class IgPackageServiceTest extends BaseTestContainer {

    private Vertx vertx;
    private IgPackageService igPackageService;
    private static final String US_CORE_PACKAGE_PATH = "/ig/packages/hl7/fhir/us/core/hl7.fhir.us.core-7.0.0.tgz";
    private static final String PACKAGE_NAME = "hl7.fhir.us.core";
    private static final String PACKAGE_VERSION = "7.0.0";

    @BeforeEach
    void setUp() {
        startContainers();
        vertx = Vertx.vertx();
        Pool pgPool = getPgPool(vertx);
        initDatabaseScheme(pgPool);
        igPackageService = IgPackageService.create(vertx, pgPool);

        // Create the necessary table
        createTables(pgPool);
    }

    private byte[] loadUsCorePackage() throws IOException {
        try (InputStream is = getClass().getResourceAsStream(US_CORE_PACKAGE_PATH)) {
            if (is == null) {
                throw new IOException("Could not find US Core package in resources: " + US_CORE_PACKAGE_PATH);
            }
            return is.readAllBytes();
        }
    }

    @Test
    @DisplayName("Should successfully register and load US Core IG package")
    void whenRegisterAndLoadUsCorePackage_thenSucceeds(VertxTestContext testContext) throws IOException {
        byte[] packageContent = loadUsCorePackage();
        Pool pgPool = getPgPool(vertx);
        
        igPackageService.registerIg(packageContent, false)
            .compose(npmPackage -> {
                assertNotNull(npmPackage);
                assertEquals(PACKAGE_NAME, npmPackage.name());
                assertEquals(PACKAGE_VERSION, npmPackage.version());
                
                return igPackageService.loadIgPackage(PACKAGE_NAME, PACKAGE_VERSION);
            })
            .compose(loadedPackage -> {
                assertNotNull(loadedPackage);
                assertEquals(PACKAGE_NAME, loadedPackage.name());
                assertEquals(PACKAGE_VERSION, loadedPackage.version());
                
                return igPackageService.cacheManager().isPackageExists(PACKAGE_NAME, PACKAGE_VERSION);
            })
            .onComplete(testContext.succeeding(exists -> {
                assertTrue(exists);
                testContext.completeNow();
            }));
}

    @Test
    @org.junit.jupiter.api.condition.EnabledIf("hasInternetConnection")
    @DisplayName("Should successfully register US Core package via official source")
    void whenRegisterUsCoreThroughOfficialSource_thenSucceeds(VertxTestContext testContext) {
        nzi.fhir.validator.core.config.ApplicationConfig config = nzi.fhir.validator.core.config.ApplicationConfig.of(
                new io.vertx.core.json.JsonObject().put("profile", "dev"));
        io.vertx.core.WorkerExecutor workers = vertx.createSharedWorkerExecutor("registry-it", 2);
        nzi.fhir.validator.core.npm.PostgresPackageCacheManager registryManager = new nzi.fhir.validator.core.npm.PostgresPackageCacheManager(
                getPgPool(vertx), workers, nzi.fhir.validator.core.npm.PackageArchiveGuard.defaults(),
                nzi.fhir.validator.core.npm.SafePackageFetcher.create(vertx, workers, config), config.packageRegistryUrls(), true);
        IgPackageService.create(vertx, getPgPool(vertx), registryManager).registerIg(PACKAGE_NAME, PACKAGE_VERSION)
                .onComplete(testContext.succeeding(npmPackage -> {
                    assertNotNull(npmPackage);
                    assertEquals(PACKAGE_NAME, npmPackage.name());
                    assertEquals(PACKAGE_VERSION, npmPackage.version());
                    testContext.completeNow();
                }));
}

    @Test
    @DisplayName("Should successfully generate dependency graph for US Core")
    void whenGenerateDependencyGraph_thenSucceeds() throws IOException {
        byte[] packageContent = loadUsCorePackage();

        igPackageService.registerIg(packageContent)
                .compose(v -> igPackageService.getDependencyGraph(nzi.fhir.validator.core.security.Caller.system("system"), PACKAGE_NAME, PACKAGE_VERSION))
                .onComplete(ar -> {
                    assertTrue(ar.succeeded());
                    JsonObject graph = ar.result();
                    assertNotNull(graph);
                    assertEquals(PACKAGE_NAME, graph.getString("name"));
                    assertEquals(PACKAGE_VERSION, graph.getString("version"));
                    assertNotNull(graph.getJsonArray("dependencies"));
                    assertTrue(graph.getJsonArray("dependencies").size() > 0);
                })
                .toCompletionStage()
                .toCompletableFuture()
                .join();
    }

    @Test
    @DisplayName("Lists the files of a stored package (deprecated conformance operation, B21)")
    void whenListPackageFiles_thenSucceeds() throws IOException {
        byte[] packageContent = loadUsCorePackage();

        igPackageService.registerIg(packageContent)
                .compose(v -> igPackageService.listPackageFiles(nzi.fhir.validator.core.security.Caller.system("system"), PACKAGE_NAME, PACKAGE_VERSION))
                .onComplete(ar -> {
                    assertTrue(ar.succeeded(), String.valueOf(ar.cause()));
                    JsonObject report = ar.result();
                    assertEquals(PACKAGE_NAME, report.getString("name"));
                    assertEquals(PACKAGE_VERSION, report.getString("version"));
                    assertFalse(report.containsKey("conformance"), "no fake conformance verdict");
                    assertTrue(report.getJsonArray("files").size() > 0);
                })
                .toCompletionStage()
                .toCompletableFuture()
                .join();
    }

    @Test
    @DisplayName("Should fail when loading non-existent IG package")
    void whenLoadNonExistentPackage_thenFails(VertxTestContext testContext) {
        igPackageService.loadIgPackage("non-existent", "1.0.0")
        .onComplete(npmPackage -> {
            assertTrue(npmPackage.succeeded());
            assertNull(npmPackage.result());
            testContext.completeNow();
        });
    }

    @AfterEach
    void tearDown() {
        if (vertx != null) {
            if(hasPgPool()){
                Pool pool = getPgPool(vertx);
                dropTables(pool);
                pool.close();
                removePgPool();
            }
            vertx.close();
        }
    }

    /** Spec 009 (T024, FR-008): the service refuses a version it doesn't serve before any transaction starts. */
    @Test
    void includeRefusesAVersionThatIsNotServed(VertxTestContext ctx) {
        Pool pool = org.mockito.Mockito.mock(Pool.class);
        IgPackageService service = IgPackageService.create(vertx, pool,
                org.mockito.Mockito.mock(nzi.fhir.validator.core.npm.PostgresPackageCacheManager.class));
        service.setServedVersions(nzi.fhir.validator.core.enums.ServedVersions.parse("R4"));
        service.include(nzi.fhir.validator.core.security.Caller.system("system"),
                        nzi.fhir.validator.core.enums.SupportedFhirVersion.R5, "any.ig", "latest", java.util.Optional.empty())
                .onComplete(ctx.failing(err -> ctx.verify(() -> {
                    nzi.fhir.validator.web.ProblemException p = assertInstanceOf(nzi.fhir.validator.web.ProblemException.class, err);
                    assertEquals(422, p.status());
                    assertEquals("fhir-version-disabled", p.type());
                    org.mockito.Mockito.verifyNoInteractions(pool);
                    ctx.completeNow();
                })));
    }
    /**
     * Spec 016 (FR-005, FR-007, FR-009): the profiles of a stored package come from its own resources, never from its
     * dependencies; a package without StructureDefinitions gives an empty list.
     */
    @Test
    void listPackageProfilesListsOnlyThePackagesOwnStructureDefinitions(VertxTestContext ctx) {
        String base = "http://example.org/fhir/StructureDefinition/";
        byte[] dep = nzi.fhir.validator.testsupport.TestPackages.npmPackage("prof.dep", "1.0.0", java.util.Map.of(),
                java.util.List.of(nzi.fhir.validator.testsupport.TestPackages.requiredPatientElements(base + "dep-only", "gender")));
        byte[] main = nzi.fhir.validator.testsupport.TestPackages.npmPackage("prof.main", "1.0.0",
                java.util.Map.of("prof.dep", "1.0.0"),
                java.util.List.of(nzi.fhir.validator.testsupport.TestPackages.requiredPatientElements(base + "main-only", "birthDate")));
        byte[] terminology = nzi.fhir.validator.testsupport.TestPackages.terminologyPackage("6.0.2");
        nzi.fhir.validator.core.security.Caller system = nzi.fhir.validator.core.security.Caller.system("system");
        igPackageService.registerIg(dep, false)
                .compose(v -> igPackageService.registerIg(main, false))
                .compose(v -> igPackageService.registerIg(terminology, false))
                .compose(v -> igPackageService.listPackageProfiles(system, "prof.main", "1.0.0"))
                .compose(profiles -> {
                    ctx.verify(() -> {
                        assertEquals("prof.main", profiles.getString("name"));
                        assertEquals("1.0.0", profiles.getString("version"));
                        assertEquals(1, profiles.getJsonArray("profiles").size(), profiles.encode());
                        JsonObject entry = profiles.getJsonArray("profiles").getJsonObject(0);
                        assertEquals(base + "main-only", entry.getString("url"));
                        assertEquals("Patient", entry.getString("type"));
                        assertEquals("resource", entry.getString("kind"));
                        assertEquals("constraint", entry.getString("derivation"));
                        assertEquals(Boolean.FALSE, entry.getBoolean("abstract"));
                        assertFalse(entry.containsKey("version"), "absent fields are omitted, not null");
                        assertTrue(profiles.getJsonArray("unreadable").isEmpty());
                    });
                    return igPackageService.listPackageProfiles(system, "hl7.terminology.r4", "6.0.2");
                })
                .onComplete(ctx.succeeding(profiles -> ctx.verify(() -> {
                    assertTrue(profiles.getJsonArray("profiles").isEmpty(), profiles.encode());
                    assertTrue(profiles.getJsonArray("unreadable").isEmpty());
                    ctx.completeNow();
                })));
    }
}
