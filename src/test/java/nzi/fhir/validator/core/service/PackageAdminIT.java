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
import nzi.fhir.validator.testsupport.Await;
import nzi.fhir.validator.testsupport.CoreHarness;
import nzi.fhir.validator.testsupport.TestPackages;
import nzi.fhir.validator.web.ProblemException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Spec 015 US3 (T015): deleting a stored package that no validator context uses (FR-012 to FR-018).
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 240, timeUnit = TimeUnit.SECONDS)
class PackageAdminIT extends BaseTestContainer {
    private static final SupportedFhirVersion R4 = SupportedFhirVersion.R4;
    private static final SupportedFhirVersion R5 = SupportedFhirVersion.R5;
    private static final String SCHEMA = nzi.fhir.validator.core.config.ApplicationConfig.DB_POSTGRES_SCHEMA_NAME;
    private static final long PROPAGATION_MS = 15_000;

    private final List<CoreHarness> harnesses = new ArrayList<>();
    private CoreHarness core;
    private final Caller system = Caller.system("system");

    @BeforeEach
    void setUp(Vertx vertx, VertxTestContext ctx) {
        resetSchema();
        start(vertx).onComplete(ctx.succeeding(h -> {
            core = h;
            ctx.completeNow();
        }));
    }

    private Future<CoreHarness> start(Vertx vertx) {
        return CoreHarness.start(vertx, connectOptions()).map(h -> {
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

    private Future<Void> store(byte[] tgz) {
        return TestPackages.storePackage(core.services(), tgz).compose(v -> core.services().configSync().syncCatalogNow());
    }

    private Future<Void> store(String name, String version, Map<String, String> dependencies) {
        return store(TestPackages.npmPackage(name, version, dependencies, List.of()));
    }

    private Future<Boolean> listed(String key) {
        return service().listPackages(system).map(r -> r.getJsonArray("packages").stream().map(JsonObject.class::cast)
                .anyMatch(e -> (e.getString("name") + "#" + e.getString("version")).equals(key)));
    }

    private static <T> Future<ProblemException> problem(Future<T> f) {
        return f.transform(ar -> ar.succeeded() ? Future.failedFuture("expected a failure")
                : ar.cause() instanceof ProblemException p ? Future.succeededFuture(p) : Future.failedFuture(ar.cause()));
    }

    private static JsonObject use(String fhirVersion, String context) {
        return new JsonObject().put("fhirVersion", fhirVersion).put("context", context);
    }

    /** (a) The issue #116 flow. */
    @Test
    void issue116Flow(VertxTestContext ctx) {
        String key = "adm.a#1.0.0";
        store("adm.a", "1.0.0", Map.of())
                .compose(v -> service().include(system, R4, "adm.a", "1.0.0", Optional.empty()))
                .compose(v -> listed(key))
                .compose(listed -> {
                    ctx.verify(() -> assertTrue(listed));
                    return service().contexts(system, R4);
                })
                .compose(r -> {
                    ctx.verify(() -> assertTrue(r.getJsonArray("included").contains(key)));
                    return problem(service().deletePackage(system, "adm.a", "1.0.0"));
                })
                .compose(p -> {
                    ctx.verify(() -> {
                        assertEquals(409, p.status());
                        assertEquals("package-in-use", p.type());
                        assertEquals(new JsonArray().add(use("R4", key)), p.extensions().getJsonArray("usedBy"));
                    });
                    return listed(key);
                })
                .compose(stillListed -> {
                    ctx.verify(() -> assertTrue(stillListed, "a refused delete keeps the package"));
                    return service().exclude(system, R4, key);
                })
                .compose(v -> service().contexts(system, R4))
                .compose(r -> {
                    ctx.verify(() -> assertFalse(r.getJsonArray("included").contains(key)));
                    return service().deletePackage(system, "adm.a", "1.0.0");
                })
                .compose(v -> listed(key))
                .compose(listed -> {
                    ctx.verify(() -> assertFalse(listed));
                    return problem(service().deletePackage(system, "adm.a", "1.0.0"));
                })
                .onComplete(ctx.succeeding(p -> ctx.verify(() -> {
                    assertEquals(404, p.status());
                    assertEquals("package-not-found", p.type());
                    ctx.completeNow();
                })));
    }

    /** (b) A resolved dependency, (c) one IG of a two-IG context, (e) several versions sorted. */
    @Test
    void dependenciesAndTwoIgMembersBlockADelete(VertxTestContext ctx) {
        store("adm.dep", "1.0.0", Map.of())
                .compose(v -> store("adm.top", "1.0.0", Map.of("adm.dep", "1.0.0")))
                .compose(v -> store(TestPackages.igPackage("adm.r5", "1.0.0", List.of("5.0.0"), Map.of("adm.dep", "1.0.0"))))
                .compose(v -> store("adm.p", "1.0.0", Map.of()))
                .compose(v -> store("adm.q", "1.0.0", Map.of()))
                .compose(v -> service().include(system, R4, "adm.top", "1.0.0", Optional.empty()))
                .compose(v -> service().include(system, R5, "adm.r5", "1.0.0", Optional.empty()))
                .compose(v -> TestPackages.includePair(core.services(), R4, "adm.p", "1.0.0", "adm.q", "1.0.0"))
                .compose(v -> problem(service().deletePackage(system, "adm.dep", "1.0.0")))
                .compose(p -> {
                    ctx.verify(() -> {
                        assertEquals(409, p.status());
                        assertEquals(new JsonArray().add(use("R4", "adm.top#1.0.0")).add(use("R5", "adm.r5#1.0.0")),
                                p.extensions().getJsonArray("usedBy"), "sorted by FHIR version, then context");
                    });
                    return problem(service().deletePackage(system, "adm.q", "1.0.0"));
                })
                .onComplete(ctx.succeeding(p -> ctx.verify(() -> {
                    assertEquals(409, p.status());
                    assertEquals(new JsonArray().add(use("R4", "adm.p#1.0.0|adm.q#1.0.0")), p.extensions().getJsonArray("usedBy"));
                    ctx.completeNow();
                })));
    }

    /** (d) A context of a FHIR version that is not enabled still uses its packages. */
    @Test
    void anInactiveContextBlocksADelete(VertxTestContext ctx) {
        store("adm.in", "1.0.0", Map.of())
                .compose(v -> service().include(system, R4, "adm.in", "1.0.0", Optional.empty()))
                .compose(v -> core.services().pool().preparedQuery("UPDATE " + SCHEMA + ".fhir_validator_snapshots "
                                + "SET is_active = false, inactive_reason = 'fhir-version-disabled' WHERE ig_package = $1")
                        .execute(Tuple.of("adm.in#1.0.0")))
                .compose(v -> problem(service().deletePackage(system, "adm.in", "1.0.0")))
                .onComplete(ctx.succeeding(p -> ctx.verify(() -> {
                    assertEquals(409, p.status());
                    ctx.completeNow();
                })));
    }

    /** (f) Only the owner or the system organisation may delete; anyone else gets the not-stored answer. */
    @Test
    void onlyTheOwnerOrTheSystemMayDelete(VertxTestContext ctx) {
        Caller[] orgs = new Caller[2];
        Future.all(TestPackages.createOrganisation(core.services().pool(), "orgx"),
                        TestPackages.createOrganisation(core.services().pool(), "orgy"))
                .compose(cf -> {
                    UUID x = cf.resultAt(0);
                    orgs[0] = Caller.of(x, "orgx", ApiKeyRepository.Role.ADMIN);
                    orgs[1] = Caller.of(cf.resultAt(1), "orgy", ApiKeyRepository.Role.ADMIN);
                    return store("own.x", "1.0.0", Map.of())
                            .compose(v -> TestPackages.setPackageAccess(core.services().pool(), "own.x#1.0.0", x, true))
                            .compose(v -> store("own.sys", "1.0.0", Map.of()));
                })
                .compose(v -> problem(service().deletePackage(orgs[1], "own.x", "1.0.0")))
                .compose(p -> {
                    ctx.verify(() -> assertEquals(404, p.status()));
                    return listed("own.x#1.0.0");
                })
                .compose(stillListed -> {
                    ctx.verify(() -> assertTrue(stillListed));
                    return service().deletePackage(orgs[0], "own.x", "1.0.0");
                })
                .compose(v -> service().deletePackage(system, "own.sys", "1.0.0"))
                .compose(v -> Future.all(listed("own.x#1.0.0"), listed("own.sys#1.0.0")))
                .onComplete(ctx.succeeding(cf -> ctx.verify(() -> {
                    assertFalse(cf.<Boolean>resultAt(0));
                    assertFalse(cf.<Boolean>resultAt(1));
                    ctx.completeNow();
                })));
    }

    /** (g) Dependencies and other versions stay; (h) dependants stay; (i) a stored core package isn't usage. */
    @Test
    void aDeleteRemovesOnlyThatVersion(VertxTestContext ctx) {
        store("one.dep", "1.0.0", Map.of())
                .compose(v -> store("one.pkg", "1.0.0", Map.of("one.dep", "1.0.0")))
                .compose(v -> store("one.pkg", "2.0.0", Map.of()))
                .compose(v -> store("one.user", "1.0.0", Map.of("one.pkg", "1.0.0")))
                .compose(v -> store(TestPackages.npmPackage("hl7.fhir.r4.core", "4.0.1", Map.of(), List.of())))
                .compose(v -> store("one.ig", "1.0.0", Map.of()))
                .compose(v -> service().include(system, R4, "one.ig", "1.0.0", Optional.empty()))
                .compose(v -> service().deletePackage(system, "one.pkg", "1.0.0"))
                .compose(v -> service().deletePackage(system, "hl7.fhir.r4.core", "4.0.1"))
                .compose(v -> Future.all(List.of(listed("one.pkg#1.0.0"), listed("one.pkg#2.0.0"), listed("one.dep#1.0.0"),
                        listed("one.user#1.0.0"), listed("hl7.fhir.r4.core#4.0.1"))))
                .onComplete(ctx.succeeding(cf -> ctx.verify(() -> {
                    assertEquals(List.of(false, true, true, true, false), cf.list());
                    ctx.completeNow();
                })));
    }

    /** FR-016: no latest and no version series. */
    @Test
    void aVersionThatIsNotExactIsRefused(VertxTestContext ctx) {
        problem(service().deletePackage(system, "adm.a", "latest"))
                .compose(p -> {
                    ctx.verify(() -> assertEquals(400, p.status()));
                    return problem(service().deletePackage(system, "adm.a", "1.x"));
                })
                .onComplete(ctx.succeeding(p -> ctx.verify(() -> {
                    assertEquals(400, p.status());
                    assertEquals("invalid-request", p.type());
                    ctx.completeNow();
                })));
    }

    /** (j) FR-017: another instance's package catalog drops the deleted package within the propagation window. */
    @Test
    void anotherInstanceDropsTheDeletedPackage(Vertx vertx, VertxTestContext ctx) {
        String key = "prop.a#1.0.0";
        CoreHarness[] other = new CoreHarness[1];
        store(TestPackages.profilePackage("prop.a", "1.0.0"))
                .compose(v -> start(vertx))
                .compose(b -> {
                    other[0] = b;
                    return b.services().configSync().syncCatalogNow();
                })
                .compose(v -> {
                    ctx.verify(() -> assertTrue(other[0].services().configSync().catalog().current().contains(key)));
                    return service().deletePackage(system, "prop.a", "1.0.0");
                })
                .compose(v -> Await.until(vertx, PROPAGATION_MS, "the other instance's catalog drops the package",
                        () -> Future.succeededFuture(!other[0].services().configSync().catalog().current().contains(key))))
                .compose(v -> other[0].services().igPackageService().listPackages(system))
                .onComplete(ctx.succeeding(list -> ctx.verify(() -> {
                    // Validation is not checked here: only included packages are validated against, and an included
                    // package can't be deleted, so a refusal would prove nothing about propagation.
                    assertTrue(list.getJsonArray("packages").isEmpty());
                    ctx.completeNow();
                })));
    }
}
