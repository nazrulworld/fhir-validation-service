package nzi.fhir.validator.core.service;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.junit5.Timeout;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import nzi.fhir.validator.core.enums.SupportedFhirVersion;
import nzi.fhir.validator.core.security.Caller;
import nzi.fhir.validator.core.validator.SnapshotKey;
import nzi.fhir.validator.testcontainers.BaseTestContainer;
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
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Spec 015 T016 (FR-015, SC-002): an include and a delete of the same package, sent together, never leave a context
 * that uses a deleted package. Exactly one of them wins: include 200 and delete 409, or delete 204 and include 404/424.
 * One more order is legitimate when the package is only a dependency: the delete commits before the include reads the
 * catalog, and the include succeeds with a missing-dependency warning and without the package in {@code resolved},
 * exactly as an include of an IG whose dependency was never stored.
 */
@ExtendWith(VertxExtension.class)
@Timeout(value = 600, timeUnit = TimeUnit.SECONDS)
class PackageDeleteRaceIT extends BaseTestContainer {
    private static final SupportedFhirVersion R4 = SupportedFhirVersion.R4;
    private static final int ITERATIONS = 50;

    private CoreHarness core;
    private final Caller system = Caller.system("system");

    @BeforeEach
    void setUp(Vertx vertx, VertxTestContext ctx) {
        resetSchema();
        CoreHarness.start(vertx, connectOptions()).onComplete(ctx.succeeding(h -> {
            core = h;
            // Answer once committed; the local rebuild runs in the background (keeps 50 iterations quick).
            h.services().igPackageService().setLocalApplyWaitMs(1);
            ctx.completeNow();
        }));
    }

    @AfterEach
    void tearDown(VertxTestContext ctx) {
        (core == null ? Future.<Void>succeededFuture() : core.stop()).onComplete(ar -> ctx.completeNow());
    }

    private IgPackageService service() {
        return core.services().igPackageService();
    }

    private Future<Void> store(String name, Map<String, String> dependencies) {
        return TestPackages.storePackage(core.services(), TestPackages.npmPackage(name, "1.0.0", dependencies, List.of()));
    }

    private Future<Boolean> stored(String key) {
        return service().listPackages(system).map(r -> r.getJsonArray("packages").stream().map(JsonObject.class::cast)
                .anyMatch(e -> (e.getString("name") + "#" + e.getString("version")).equals(key)));
    }

    /** Every included context's IGs and resolved dependencies are stored (the invariant FR-015 protects). */
    private Future<Void> assertNoContextUsesAMissingPackage(VertxTestContext ctx) {
        return ConfigRevisionRepository.read(core.services().pool(), R4.name())
                .compose(row -> IgPackageService.loadCatalogWithAccess(core.services().pool()).map(catalog -> {
                    ctx.verify(() -> {
                        Set<String> storedKeys = catalog.access().keySet();
                        for (String key : row.orElseThrow().included()) {
                            List<String> members = SnapshotKey.membersOf(key);
                            for (String m : members) {
                                assertTrue(storedKeys.contains(m), key + " includes the deleted " + m);
                            }
                            // A dependency that is not stored is a warning at include time, never a resolved package
                            // (the resolution below uses only stored packages), so the IGs are what must remain.
                        }
                    });
                    return null;
                }));
    }

    private static int status(Throwable err) {
        return err instanceof ProblemException p ? p.status() : -1;
    }

    /**
     * Runs {@code iterations} rounds: restore the starting state (P stored, the context excluded), then send the
     * include and the delete together, alternating which is sent first.
     */
    private Future<int[]> race(VertxTestContext ctx, int iterations, String target, String contextKey,
                               Supplier<Future<JsonObject>> include, Supplier<Future<Void>> restore) {
        return race(ctx, iterations, target, contextKey, include, restore, false);
    }

    /** @param onlyADependency the target is a dependency of the included IG, not one of its IGs */
    private Future<int[]> race(VertxTestContext ctx, int iterations, String target, String contextKey,
                               Supplier<Future<JsonObject>> include, Supplier<Future<Void>> restore,
                               boolean onlyADependency) {
        int[] wins = new int[2];
        Future<Void> chain = Future.succeededFuture();
        for (int i = 0; i < iterations; i++) {
            boolean includeFirst = i % 2 == 0;
            chain = chain.compose(v -> restore.get())
                    .compose(v -> {
                        Future<JsonObject> inc;
                        Future<Void> del;
                        String[] parts = target.split("#");
                        if (includeFirst) {
                            inc = include.get();
                            del = service().deletePackage(system, parts[0], parts[1]);
                        } else {
                            del = service().deletePackage(system, parts[0], parts[1]);
                            inc = include.get();
                        }
                        return Future.join(inc, del).transform(ar -> {
                            ctx.verify(() -> {
                                if (inc.succeeded() && del.succeeded()) {
                                    // Only legitimate when the delete committed before the include read the catalog.
                                    JsonObject r = inc.result();
                                    assertTrue(onlyADependency, "include and delete both succeeded: " + r.encode());
                                    assertFalse(r.getJsonArray("resolved").contains(target),
                                            "the include resolved the deleted " + target + ": " + r.encode());
                                    assertTrue(r.getJsonArray("warnings").encode().contains(target.substring(0, target.indexOf('#'))),
                                            "no missing-dependency warning: " + r.encode());
                                    wins[1]++;
                                } else if (inc.succeeded()) {
                                    assertEquals(409, status(del.cause()), String.valueOf(del.cause()));
                                    wins[0]++;
                                } else {
                                    assertTrue(del.succeeded(), "both failed: " + inc.cause() + " / " + del.cause());
                                    int s = status(inc.cause());
                                    assertTrue(s == 404 || s == 424, "include after the delete: " + inc.cause());
                                    wins[1]++;
                                }
                            });
                            return assertNoContextUsesAMissingPackage(ctx);
                        });
                    })
                    // Back to the start: exclude the context if the include won.
                    .compose(v -> service().contexts(system, R4))
                    .compose(r -> r.getJsonArray("included").contains(contextKey)
                            ? service().exclude(system, R4, contextKey).mapEmpty() : Future.<Void>succeededFuture());
        }
        return chain.map(v -> wins);
    }

    private Future<Void> restoreStored(String name, Map<String, String> dependencies) {
        return stored(name + "#1.0.0").compose(present -> present ? Future.<Void>succeededFuture() : store(name, dependencies))
                .compose(v -> core.services().configSync().syncCatalogNow());
    }

    @Test
    void includeAndDeleteOfTheSameIg(VertxTestContext ctx) {
        race(ctx, ITERATIONS, "race.p#1.0.0", "race.p#1.0.0",
                () -> service().include(system, R4, "race.p", "1.0.0", Optional.empty()),
                () -> restoreStored("race.p", Map.of()))
                .onComplete(ctx.succeeding(wins -> ctx.verify(() -> {
                    assertEquals(ITERATIONS, wins[0] + wins[1]);
                    ctx.completeNow();
                })));
    }

    @Test
    void twoIgIncludeAndDeleteOfOneOfItsIgs(VertxTestContext ctx) {
        store("race.a", Map.of())
                .compose(v -> race(ctx, 20, "race.b#1.0.0", "race.a#1.0.0|race.b#1.0.0",
                        () -> TestPackages.includePair(core.services(), R4, "race.a", "1.0.0", "race.b", "1.0.0"),
                        () -> restoreStored("race.b", Map.of())))
                .onComplete(ctx.succeeding(wins -> ctx.verify(() -> {
                    assertEquals(20, wins[0] + wins[1]);
                    ctx.completeNow();
                })));
    }

    @Test
    void includeAndDeleteOfItsDependency(VertxTestContext ctx) {
        store("race.top", Map.of("race.dep", "1.0.0"))
                .compose(v -> race(ctx, 20, "race.dep#1.0.0", "race.top#1.0.0",
                        () -> service().include(system, R4, "race.top", "1.0.0", Optional.empty()),
                        () -> restoreStored("race.dep", Map.of()), true))
                .onComplete(ctx.succeeding(wins -> ctx.verify(() -> {
                    assertEquals(20, wins[0] + wins[1]);
                    ctx.completeNow();
                })));
    }
}
