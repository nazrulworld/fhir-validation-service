package nzi.fhir.validator.web;

import io.vertx.core.json.JsonObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A failure that maps to a specific RFC 9457 problem response. {@code detail} is client-facing and must be curated:
 * never an exception message, class name or stack trace.
 */
public class ProblemException extends RuntimeException {
    private final int status;
    private final String type;
    private final String detail;
    private final JsonObject extensions = new JsonObject();
    private final Map<String, String> headers = new LinkedHashMap<>();

    public ProblemException(int status, String type, String detail) {
        super(type + ": " + detail, null, false, false);
        this.status = status;
        this.type = type;
        this.detail = detail;
    }

    public static ProblemException notReady(String detail) {
        return new ProblemException(503, "not-ready", detail).withHeader("Retry-After", "5");
    }

    /** Spec 009 FR-005: the same 400 for an unknown version and one this deployment doesn't serve; lists the served. */
    public static ProblemException unsupportedVersion(String version, nzi.fhir.validator.core.enums.ServedVersions served) {
        return new ProblemException(400, "unsupported-fhir-version",
                "FHIR version '" + version + "' is not supported. Supported versions: " + served.label());
    }

    /**
     * Spec 009 FR-008: adding a validator context for a version this release supports but this deployment doesn't
     * serve ({@code FV_ENABLED_FHIR_VERSIONS}).
     */
    public static ProblemException fhirVersionDisabled(nzi.fhir.validator.core.enums.SupportedFhirVersion version,
                                                       nzi.fhir.validator.core.enums.ServedVersions served) {
        return new ProblemException(422, "fhir-version-disabled", "IG validator contexts for " + version.name()
                + " can't be added: this service serves " + served.label() + " only (FV_ENABLED_FHIR_VERSIONS)");
    }

    /**
     * Requested profiles that none of the version's definitions (core, included IGs and their dependencies) define.
     * The URLs are client input, so echoing them is safe; nothing internal is exposed.
     */
    public static ProblemException unknownProfiles(nzi.fhir.validator.core.enums.SupportedFhirVersion version,
                                                   java.util.List<String> unresolved) {
        return unknownProfiles(version, null, unresolved);
    }

    /**
     * @param igPackage the context's key ({@code name#version}, or {@code A#a|B#b} for a two-IG context), or
     *                  {@code null} for the core-only base context
     */
    public static ProblemException unknownProfiles(nzi.fhir.validator.core.enums.SupportedFhirVersion version, String igPackage,
                                                   java.util.List<String> unresolved) {
        String context = igPackage == null ? "the core specification of FHIR " + version
                : nzi.fhir.validator.core.validator.SnapshotKey.isCombined(igPackage)
                // Spec 012: a two-IG context reads "IG packages A#a and B#b".
                ? "IG packages " + igPackage.replace("|", " and ") + " (FHIR " + version + "), their dependencies or the "
                + "core specification"
                : "IG package " + igPackage + " (FHIR " + version + "), its dependencies or the core specification";
        return new ProblemException(400, TYPE_UNKNOWN_PROFILE, "One or more requested profiles are not defined by "
                + context + "; name the IG that defines them with the ig parameter")
                .withExtension("unresolvedProfiles", new io.vertx.core.json.JsonArray(java.util.List.copyOf(unresolved)));
    }

    /** The {@code profile} list exceeds the fixed limits (FR-006a); the URLs are deliberately not echoed. */
    public static ProblemException profileLimits() {
        return new ProblemException(400, "invalid-request",
                "At most 10 profiles may be requested, each at most 1024 characters");
    }

    /** Spec 014: the problem type of a request over its key's or organisation's per-minute cap (429). */
    public static final String TYPE_RATE_LIMITED = "rate-limited";

    /**
     * Spec 014 FR-008–FR-010 (contracts/http-api.md §3): 429 {@code rate-limited}, naming which cap was reached and
     * when to retry. Nothing about other keys or organisations is included.
     */
    public static ProblemException rateLimited(nzi.fhir.validator.core.throttle.ThrottleDecision d) {
        String who = d.scope() == nzi.fhir.validator.core.throttle.ThrottleDecision.Scope.ORGANISATION
                ? "This organisation's" : "This API key's";
        return new ProblemException(429, TYPE_RATE_LIMITED, who + " rate limit of " + d.limit()
                + " validation requests per minute was reached; retry after " + d.retryAfterSeconds() + " s")
                .withExtension("scope", d.scope().label())
                .withExtension("limit", d.limit())
                .withExtension("retryAfterSeconds", d.retryAfterSeconds())
                .withHeader("Retry-After", String.valueOf(d.retryAfterSeconds()));
    }

    public static final String TYPE_UNKNOWN_PROFILE = "unknown-profile";
    public static final String TYPE_PACKAGE_NOT_FOUND = "package-not-found";
    public static final String TYPE_DEPENDENCY_NOT_FOUND = "dependency-not-found";
    public static final String TYPE_CONFLICT = "conflict";
    /** Spec 007 FR-010: a terminology server the official registry doesn't list for the FHIR version. */
    public static final String TYPE_TX_SERVER_NOT_REGISTERED = "tx-server-not-registered";
    /** Spec 007 FR-012a: no registry list was ever obtained, and the server is not on the built-in fallback list. */
    public static final String TYPE_TX_REGISTRY_UNAVAILABLE = "tx-registry-unavailable";
    /** The official HL7 terminology registry, named in {@link #txServerNotRegistered} (spec 007 FR-006). */
    public static final String TX_REGISTRY = "https://ecosystem.hl7.org/tx-reg";

    /**
     * A validation request names an IG package version that is stored and usable but not included for the FHIR version
     * (spec 007 FR-022, clarification Q1): 400 {@code invalid-request}. Only answered when the caller may see the
     * package, so it discloses nothing.
     *
     * @param key always a concrete {@code name#version}
     */
    public static ProblemException igNotIncluded(String key, nzi.fhir.validator.core.enums.SupportedFhirVersion version) {
        return new ProblemException(400, "invalid-request", "IG package " + key + " is not included for " + version
                + "; include it first (POST /" + version + "/validator)");
    }

    /** Spec 007 FR-010 (a): the terminology server is not on the registry's list for {@code version}. */
    public static ProblemException txServerNotRegistered(String url, nzi.fhir.validator.core.enums.SupportedFhirVersion version) {
        return new ProblemException(400, TYPE_TX_SERVER_NOT_REGISTERED, "Terminology server " + url
                + " is not listed as an open server for " + version + " by the official HL7 terminology registry")
                .withExtension("registry", TX_REGISTRY)
                .withExtension("fhirVersion", version.name());
    }

    /** Spec 007 FR-012a: the registry's list has never been obtained and the server isn't built in. */
    public static ProblemException txRegistryUnavailable(nzi.fhir.validator.core.enums.SupportedFhirVersion version) {
        return new ProblemException(503, TYPE_TX_REGISTRY_UNAVAILABLE, "The list of terminology servers for " + version
                + " has not been obtained from the official HL7 terminology registry yet; retry later, or use mode none")
                .withExtension("registry", TX_REGISTRY)
                .withHeader("Retry-After", "60");
    }

    /** The {@code ig} package of a validation request is not stored (spec 004 FR-003). The name is client input. */
    public static ProblemException igNotStored(String label) {
        return new ProblemException(404, TYPE_PACKAGE_NOT_FOUND, "IG package " + label
                + " is not stored. Register or upload it first via /igs/register or /igs/upload");
    }

    /** A stored package that isn't stored, or that the caller may not see (spec 005: the same answer). */
    public static ProblemException packageNotStored(String key) {
        return new ProblemException(404, TYPE_PACKAGE_NOT_FOUND, "IG package " + key + " is not stored");
    }

    /** A transfer of ownership by a caller that isn't the system organisation (spec 005 FR-019). */
    public static ProblemException transferForbidden() {
        return new ProblemException(403, "forbidden", "Only the system organisation can transfer ownership");
    }

    /**
     * A dependency of the chosen IG package is not stored, so its validator context cannot be built (spec 004 FR-017).
     */
    public static ProblemException dependencyNotFound(String missing) {
        return new ProblemException(424, TYPE_DEPENDENCY_NOT_FOUND, "A dependency of the requested IG package is not stored: "
                + missing + ". Register or upload it via /igs/register or /igs/upload");
    }

    /**
     * A dependency of the chosen IG package exists but isn't visible to the caller (spec 005 FR-012, research R5). The
     * text names no package, so the refusal reveals nothing about content the caller may not use.
     */
    public static ProblemException dependencyUnavailable() {
        return new ProblemException(424, TYPE_DEPENDENCY_NOT_FOUND, "A dependency of the requested IG package is not "
                + "available. Register or upload it via /igs/register or /igs/upload");
    }

    /** Spec 012 FR-006: the two IGs of an include need different versions of the same package. */
    public static final String TYPE_DEPENDENCY_CONFLICT = "dependency-conflict";
    /** Spec 012 FR-012: another two-IG context for the FHIR version already has the same first IG. */
    public static final String TYPE_ALIAS_CONFLICT = "alias-conflict";

    /**
     * The two IGs of an include need different versions of one or more packages that are not exempt (spec 012 FR-006,
     * contracts §1). Only raised when the caller may use every version named.
     *
     * @param conflicts {@code {package, versions: {"A#a": "x", "B#b": "y"}}} per conflicting package, sorted by package
     */
    public static ProblemException dependencyConflict(java.util.List<io.vertx.core.json.JsonObject> conflicts) {
        String names = conflicts.stream().map(c -> c.getString("package")).collect(java.util.stream.Collectors.joining(", "));
        return new ProblemException(400, TYPE_DEPENDENCY_CONFLICT, "The two IG packages need different versions of "
                + names + "; include versions that agree")
                .withExtension("conflicts", new io.vertx.core.json.JsonArray(java.util.List.copyOf(conflicts)));
    }

    /**
     * Another two-IG context for {@code version} already has {@code firstIg} as its first IG (spec 012 FR-012).
     *
     * @param existingKey the other context's key when the caller may use it, otherwise {@code null} (not named)
     */
    public static ProblemException aliasConflict(String firstIg, String existingKey,
                                                 nzi.fhir.validator.core.enums.SupportedFhirVersion version) {
        return new ProblemException(409, TYPE_ALIAS_CONFLICT, "IG package " + firstIg + " is already the first IG of "
                + (existingKey == null ? "another two-IG context" : "the two-IG context " + existingKey) + " for "
                + version + "; a first IG can start only one two-IG context. Put the other IG first, or exclude that "
                + "context");
    }

    /** Spec 015 FR-014: a package delete refused while validator contexts use the package. */
    public static final String TYPE_PACKAGE_IN_USE = "package-in-use";

    /**
     * A stored package that validator contexts still use, directly, as one IG of a two-IG context or as a resolved
     * dependency (spec 015 FR-014).
     *
     * @param usedBy {@code {fhirVersion, context}} per using context, sorted by FHIR version, then context key
     */
    public static ProblemException packageInUse(String key, java.util.List<io.vertx.core.json.JsonObject> usedBy) {
        return new ProblemException(409, TYPE_PACKAGE_IN_USE, "IG package " + key + " is used by " + usedBy.size()
                + " validator context(s); exclude them first")
                .withExtension("usedBy", new io.vertx.core.json.JsonArray(java.util.List.copyOf(usedBy)));
    }

    /** Upload or download of a {@code name#version} another organisation stored (spec 005 FR-017, research R7). */
    public static ProblemException conflictOwnedElsewhere(String key) {
        return new ProblemException(409, TYPE_CONFLICT, "IG package " + key + " is already stored by another organisation");
    }

    public ProblemException withExtension(String name, Object value) {
        extensions.put(name, value);
        return this;
    }

    public ProblemException withHeader(String name, String value) {
        headers.put(name, value);
        return this;
    }

    public int status() {
        return status;
    }

    public String type() {
        return type;
    }

    public String detail() {
        return detail;
    }

    public JsonObject extensions() {
        return extensions;
    }

    public Map<String, String> headers() {
        return headers;
    }
}
