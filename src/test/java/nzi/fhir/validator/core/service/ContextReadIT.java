package nzi.fhir.validator.core.service;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.Timeout;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import io.vertx.sqlclient.Tuple;
import nzi.fhir.validator.core.enums.SupportedFhirVersion;
import nzi.fhir.validator.core.security.ApiKeyRepository;
import nzi.fhir.validator.core.security.Caller;
import nzi.fhir.validator.testcontainers.BaseTestContainer;
import nzi.fhir.validator.testsupport.CoreHarness;
import nzi.fhir.validator.testsupport.TestPackages;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Spec 015 US1 (T006): {@code GET /{version}/validator} reads the committed context set from PostgreSQL (FR-003 to
 * FR-006).
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 180, timeUnit = TimeUnit.SECONDS)
class ContextReadIT extends BaseTestContainer {
    private static final SupportedFhirVersion R4 = SupportedFhirVersion.R4;
    private static final String SCHEMA = nzi.fhir.validator.core.config.ApplicationConfig.DB_POSTGRES_SCHEMA_NAME;

    private final List<CoreHarness> harnesses = new ArrayList<>();
    private CoreHarness core;
    private final Caller system = Caller.system("system");

    @BeforeEach
    void setUp(Vertx vertx, VertxTestContext ctx) {
        resetSchema();
        start(vertx, new JsonObject()).onComplete(ctx.succeeding(h -> {
            core = h;
            ctx.completeNow();
        }));
    }

    private Future<CoreHarness> start(Vertx vertx, JsonObject overrides) {
        return CoreHarness.start(vertx, connectOptions(), overrides).map(h -> {
            harnesses.add(h);
            return h;
        });
    }

    @AfterEach
    void tearDown(VertxTestContext ctx) {
        Future<Void> all = Future.succeededFuture();
        for (CoreHarness h : harnesses) {
            all = all.eventually(h::stop);
        }
        harnesses.clear();
        all.onComplete(ar -> ctx.completeNow());
    }

    private IgPackageService service() {
        return core.services().igPackageService();
    }

    private Future<Void> store(String name) {
        return TestPackages.storePackage(core.services(), TestPackages.profilePackage(name, "1.0.0"))
                .compose(v -> core.services().configSync().syncCatalogNow());
    }

    @Test
    void anEmptyVersionHasNoContexts(VertxTestContext ctx) {
        service().contexts(system, SupportedFhirVersion.R5).onComplete(ctx.succeeding(r -> ctx.verify(() -> {
            assertEquals("R5", r.getString("fhirVersion"));
            assertTrue(r.getBoolean("active"));
            assertEquals(new JsonArray(), r.getJsonArray("included"));
            assertEquals(new JsonArray(), r.getJsonArray("contexts"));
            assertNotNull(r.getLong("revision"));
            ctx.completeNow();
        })));
    }

    @Test
    void includeAndExcludeAreReadBack(VertxTestContext ctx) {
        long[] includedRevision = new long[1];
        store("read.a")
                .compose(v -> service().include(system, R4, "read.a", "1.0.0", Optional.empty()))
                .compose(include -> {
                    includedRevision[0] = include.getLong("revision");
                    return service().contexts(system, R4).map(r -> {
                        ctx.verify(() -> {
                            assertEquals(include.getJsonArray("included"), r.getJsonArray("included"));
                            assertEquals(new JsonArray().add("read.a#1.0.0"), r.getJsonArray("included"));
                            assertEquals(includedRevision[0], r.getLong("revision"));
                            JsonObject entry = r.getJsonArray("contexts").getJsonObject(0);
                            assertEquals("read.a#1.0.0", entry.getString("key"));
                            assertEquals("system", entry.getString("owner"));
                            assertTrue(entry.getBoolean("shareable"));
                            assertEquals(new JsonArray(), entry.getJsonArray("aliases"));
                            assertEquals("none", entry.getJsonObject("terminology").getString("mode"));
                            assertTrue(entry.getBoolean("active"));
                            assertNull(entry.getString("inactiveReason"));
                        });
                        return r;
                    });
                })
                .compose(r -> service().exclude(system, R4, "read.a#1.0.0"))
                .compose(r -> service().contexts(system, R4))
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertEquals(new JsonArray(), r.getJsonArray("included"));
                    assertTrue(r.getLong("revision") > includedRevision[0]);
                    ctx.completeNow();
                })));
    }

    @Test
    void aTwoIgContextIsListedWithItsAliases(VertxTestContext ctx) {
        store("read.p")
                .compose(v -> store("read.q"))
                .compose(v -> TestPackages.includePair(core.services(), R4, "read.p", "1.0.0", "read.q", "1.0.0"))
                .compose(include -> service().contexts(system, R4).map(r -> {
                    ctx.verify(() -> {
                        assertEquals(new JsonArray().add("read.p#1.0.0|read.q#1.0.0"), r.getJsonArray("included"));
                        assertEquals(include.getJsonArray("aliases"), r.getJsonArray("contexts").getJsonObject(0).getJsonArray("aliases"));
                    });
                    return r;
                }))
                .onComplete(ctx.succeedingThenComplete());
    }

    /** FR-004: an instance that never heard of the change (notifications off, no poll yet) still reads it. */
    @Test
    void anotherInstanceReadsTheCommittedStateAtOnce(Vertx vertx, VertxTestContext ctx) {
        start(vertx, new JsonObject().put("sync", new JsonObject().put("pollIntervalMs", 60_000)))
                .compose(other -> {
                    other.services().configSync().setNotificationsEnabled(false);
                    return store("read.b")
                            .compose(v -> service().include(system, R4, "read.b", "1.0.0", Optional.empty()))
                            .compose(include -> other.services().igPackageService().contexts(system, R4)
                                    .map(r -> {
                                        ctx.verify(() -> {
                                            assertEquals(new JsonArray().add("read.b#1.0.0"), r.getJsonArray("included"));
                                            assertEquals(include.getLong("revision"), r.getLong("revision"));
                                        });
                                        return r;
                                    }));
                })
                .onComplete(ctx.succeedingThenComplete());
    }

    /** FR-003a, FR-005: an inactive context is marked; a FHIR version not served here reports active false. */
    @Test
    void inactiveContextsAndVersionsAreMarked(Vertx vertx, VertxTestContext ctx) {
        store("read.c")
                .compose(v -> service().include(system, R4, "read.c", "1.0.0", Optional.empty()))
                .compose(v -> core.services().pool().preparedQuery("UPDATE " + SCHEMA + ".fhir_validator_snapshots "
                                + "SET is_active = false, inactive_reason = 'fhir-version-disabled' WHERE ig_package = $1")
                        .execute(Tuple.of("read.c#1.0.0")))
                .compose(v -> service().contexts(system, R4))
                .compose(r -> {
                    ctx.verify(() -> {
                        JsonObject entry = r.getJsonArray("contexts").getJsonObject(0);
                        assertFalse(entry.getBoolean("active"));
                        assertEquals("fhir-version-disabled", entry.getString("inactiveReason"));
                    });
                    return start(vertx, new JsonObject().put("fhir", new JsonObject().put("enabledVersions", "R4")
                            .put("versionsChangeConfirmed", true)));
                })
                .compose(r4Only -> r4Only.services().igPackageService().contexts(system, SupportedFhirVersion.R5))
                .onComplete(ctx.succeeding(r -> ctx.verify(() -> {
                    assertFalse(r.getBoolean("active"), "R5 is not served by this instance");
                    ctx.completeNow();
                })));
    }

    /** FR-006 (clarified 2026-12-27): keys are never filtered; details only for contexts the caller may use. */
    @Test
    void contextDetailsAreShownOnlyToCallersWhoMayUseTheContext(VertxTestContext ctx) {
        Caller[] orgs = new Caller[2];
        Future.all(TestPackages.createOrganisation(core.services().pool(), "orgx"),
                        TestPackages.createOrganisation(core.services().pool(), "orgy"))
                .compose(cf -> {
                    UUID x = cf.resultAt(0);
                    orgs[0] = Caller.of(x, "orgx", ApiKeyRepository.Role.ADMIN);
                    orgs[1] = Caller.of(cf.resultAt(1), "orgy", ApiKeyRepository.Role.ADMIN);
                    return TestPackages.storePackage(core.services(), TestPackages.profilePackage("x.priv", "1.0.0"))
                            .compose(v -> TestPackages.setPackageAccess(core.services().pool(), "x.priv#1.0.0", x, false))
                            .compose(v -> TestPackages.storePackage(core.services(), TestPackages.profilePackage("x.shared", "1.0.0")))
                            .compose(v -> TestPackages.setPackageAccess(core.services().pool(), "x.shared#1.0.0", x, true))
                            .compose(v -> core.services().configSync().syncCatalogNow());
                })
                .compose(v -> service().include(orgs[0], R4, "x.priv", "1.0.0", Optional.of(false)))
                .compose(v -> service().include(orgs[0], R4, "x.shared", "1.0.0", Optional.empty()))
                .compose(v -> Future.all(service().contexts(orgs[1], R4), service().contexts(orgs[0], R4),
                        service().contexts(system, R4)))
                .onComplete(ctx.succeeding(cf -> ctx.verify(() -> {
                    JsonObject y = cf.resultAt(0);
                    assertEquals(new JsonArray().add("x.priv#1.0.0").add("x.shared#1.0.0"), y.getJsonArray("included"));
                    JsonObject hidden = y.getJsonArray("contexts").getJsonObject(0);
                    assertEquals("x.priv#1.0.0", hidden.getString("key"));
                    assertEquals(java.util.Set.of("key", "aliases", "active"), hidden.fieldNames());
                    JsonObject shared = y.getJsonArray("contexts").getJsonObject(1);
                    assertEquals("orgx", shared.getString("owner"));
                    for (JsonObject full : List.<JsonObject>of(cf.resultAt(1), cf.resultAt(2))) {
                        JsonObject priv = full.getJsonArray("contexts").getJsonObject(0);
                        assertEquals("orgx", priv.getString("owner"));
                        assertFalse(priv.getBoolean("shareable"));
                        assertNotNull(priv.getJsonObject("terminology"));
                    }
                    ctx.completeNow();
                })));
    }
}
