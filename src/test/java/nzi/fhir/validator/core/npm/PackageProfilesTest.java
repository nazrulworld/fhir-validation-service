package nzi.fhir.validator.core.npm;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import nzi.fhir.validator.testsupport.TestPackages;
import org.hl7.fhir.utilities.npm.NpmPackage;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Spec 016: which files of a package count, what is read from them, and in which order (research R2–R4).
 */
class PackageProfilesTest {

    private static final String BASE = "http://example.org/fhir/StructureDefinition/";

    private static JsonObject sd(String url) {
        JsonObject sd = new JsonObject().put("resourceType", "StructureDefinition").put("id", "x");
        return url == null ? sd : sd.put("url", url);
    }

    private static PackageProfiles.Result extract(Map<String, String> files) throws IOException {
        byte[] tgz = TestPackages.rawPackage("test.profiles", "1.0.0", files);
        NpmPackage pkg = NpmPackage.fromPackage(new ByteArrayInputStream(tgz));
        return PackageProfiles.extract(pkg);
    }

    private static List<String> urls(PackageProfiles.Result result) {
        return result.profiles().stream().map(PackageProfiles.ProfileSummary::url).toList();
    }

    @Test
    void theCanonicalUrlComesFromTheResourceNotTheFileName() throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("package/StructureDefinition-foo.json", sd(BASE + "bar-profile").encode());
        PackageProfiles.Result result = extract(files);
        assertEquals(List.of(BASE + "bar-profile"), urls(result));
        assertEquals(List.of(), result.unreadable());
    }

    @Test
    void allSevenFieldsAreCopiedUnchanged() throws IOException {
        JsonObject full = sd(BASE + "full").put("version", "1.2.3").put("name", "FullProfile").put("type", "Patient")
                .put("kind", "resource").put("derivation", "constraint").put("abstract", false)
                .put("baseDefinition", "http://hl7.org/fhir/StructureDefinition/Patient");
        PackageProfiles.Result result = extract(Map.of("package/StructureDefinition-full.json", full.encode()));
        assertEquals(List.of(new PackageProfiles.ProfileSummary(BASE + "full", "1.2.3", "FullProfile", "Patient",
                "resource", "constraint", false)), result.profiles());
    }

    @Test
    void absentFieldsAndFieldsOfTheWrongTypeAreNull() throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("package/a.json", sd(BASE + "minimal").put("type", "Extension").encode());
        files.put("package/b.json", sd(BASE + "wrong-types").put("version", 2).put("abstract", "true")
                .put("name", new JsonObject().put("x", 1)).put("kind", new JsonArray().add("resource")).encode());
        PackageProfiles.Result result = extract(files);
        assertEquals(List.of(
                new PackageProfiles.ProfileSummary(BASE + "minimal", null, null, "Extension", null, null, null),
                new PackageProfiles.ProfileSummary(BASE + "wrong-types", null, null, null, null, null, null)),
                result.profiles());
    }

    @Test
    void structureDefinitionsWithoutAStringUrlAreNotListed() throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("package/no-url.json", sd(null).encode());
        files.put("package/numeric-url.json", sd(null).put("url", 42).encode());
        PackageProfiles.Result result = extract(files);
        assertEquals(List.of(), result.profiles());
        assertEquals(List.of(), result.unreadable());
    }

    @Test
    void otherJsonIsIgnoredAndNotUnreadable() throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("package/ValueSet-v.json", new JsonObject().put("resourceType", "ValueSet").put("url", BASE + "vs").encode());
        files.put("package/ig-r4.json", new JsonObject().put("something", "else").encode());
        files.put("package/numeric-type.json", new JsonObject().put("resourceType", 5).put("url", BASE + "n").encode());
        files.put("package/StructureDefinition-p.json", sd(BASE + "p").encode());
        PackageProfiles.Result result = extract(files);
        assertEquals(List.of(BASE + "p"), urls(result));
        assertEquals(List.of(), result.unreadable());
    }

    @Test
    void unreadableFilesAreReportedSortedAndTheRestIsStillListed() throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("package/zz-truncated.json", "{\"resourceType\": \"StructureDefinition\", \"url\": ");
        files.put("package/array.json", "[1]");
        files.put("package/garbage.json", "\u0000\u0001not json at all");
        files.put("package/trailing.json", sd(BASE + "t").encode() + " {}");
        files.put("package/StructureDefinition-ok.json", sd(BASE + "ok").encode());
        // HAPI drops an unparsable file whose name contains "openapi" (research R2): in neither list.
        files.put("package/openapi-broken.json", "{");
        PackageProfiles.Result result = extract(files);
        assertEquals(List.of(BASE + "ok"), urls(result));
        assertEquals(List.of("array.json", "garbage.json", "trailing.json", "zz-truncated.json"), result.unreadable());
    }

    @Test
    void onlyJsonFilesDirectlyInThePackageFolderAreRead() throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("package/example/StructureDefinition-ex.json", sd(BASE + "example").encode());
        files.put("package/example/broken.json", "{");
        files.put("other/StructureDefinition-other.json", sd(BASE + "other").encode());
        files.put("package/StructureDefinition-x.xml", "<StructureDefinition/>");
        files.put("package/notes.txt", "{");
        files.put("package/UPPER.JSON", sd(BASE + "upper").encode());
        PackageProfiles.Result result = extract(files);
        assertEquals(List.of(BASE + "upper"), urls(result));
        assertEquals(List.of(), result.unreadable());
    }

    @Test
    void sortedByUrlThenVersionWithAbsentVersionFirstAndDuplicatesKept() throws IOException {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("package/1.json", sd(BASE + "b").put("version", "2.0.0").encode());
        files.put("package/2.json", sd(BASE + "b").put("version", "1.0.0").encode());
        files.put("package/3.json", sd(BASE + "b").encode());
        files.put("package/4.json", sd(BASE + "a").encode());
        files.put("package/5.json", sd(BASE + "B").encode());
        PackageProfiles.Result result = extract(files);
        assertEquals(List.of(BASE + "B", BASE + "a", BASE + "b", BASE + "b", BASE + "b"), urls(result));
        assertEquals(java.util.Arrays.asList(null, null, null, "1.0.0", "2.0.0"),
                result.profiles().stream().map(PackageProfiles.ProfileSummary::version).toList());
    }

    @Test
    void aPackageWithoutStructureDefinitionsGivesEmptyLists() throws IOException {
        PackageProfiles.Result result = extract(Map.of());
        assertEquals(List.of(), result.profiles());
        assertEquals(List.of(), result.unreadable());
    }

    @Test
    void nestedTreesAreSkipped() throws IOException {
        JsonArray elements = new JsonArray();
        for (int i = 0; i < 200; i++) {
            // Nested fields named like the top-level ones must not leak into the summary.
            elements.add(new JsonObject().put("id", "Patient.e" + i).put("url", "http://nested/" + i)
                    .put("type", new JsonArray().add(new JsonObject().put("code", "string"))));
        }
        JsonObject big = sd(BASE + "big").put("snapshot", new JsonObject().put("element", elements))
                .put("differential", new JsonObject().put("element", elements)).put("name", "Big");
        PackageProfiles.Result result = extract(Map.of("package/big.json", big.encode()));
        assertEquals(List.of(new PackageProfiles.ProfileSummary(BASE + "big", null, "Big", null, null, null, null)),
                result.profiles());
    }

    @Test
    void stu3StructureDefinitionsAreReadTheSameWay() throws IOException {
        JsonObject stu3 = sd(BASE + "stu3").put("fhirVersion", "3.0.2").put("kind", "resource").put("abstract", true)
                .put("type", "Patient").put("derivation", "constraint");
        PackageProfiles.Result result = extract(Map.of("package/stu3.json", stu3.encode()));
        assertEquals(List.of(new PackageProfiles.ProfileSummary(BASE + "stu3", null, null, "Patient", "resource",
                "constraint", true)), result.profiles());
    }
}
