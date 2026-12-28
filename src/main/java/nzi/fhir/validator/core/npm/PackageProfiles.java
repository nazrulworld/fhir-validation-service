package nzi.fhir.validator.core.npm;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import org.hl7.fhir.utilities.npm.NpmPackage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * The StructureDefinitions of one IG package, read from the resources themselves (spec 016). Pure: no I/O beyond the
 * already parsed package; call it on a worker thread, as scanning a large package takes a while.
 *
 * <p>Only the {@code .json} files directly in the package's {@code package} folder are read, the set the validator
 * loads ({@code CustomNpmPackageValidationSupport}); examples, other folders and dependencies are not. Each file is
 * scanned with a streaming parser that keeps the top-level scalars and skips nested trees such as the snapshot, so it
 * works for every FHIR release and allocates little (research R2, R3).
 */
public final class PackageProfiles {

    private static final JsonFactory JSON = JsonFactory.builder().build();

    private static final Comparator<ProfileSummary> ORDER = Comparator.comparing(ProfileSummary::url)
            .thenComparing(ProfileSummary::version, Comparator.nullsFirst(Comparator.naturalOrder()));

    /**
     * One StructureDefinition; every field but {@code url} is {@code null} when the resource does not carry it (or
     * carries it with the wrong JSON type).
     */
    public record ProfileSummary(String url, String version, String name, String type, String kind, String derivation,
                                 Boolean abstractFlag) {
    }

    /**
     * @param profiles   sorted by url, then version (absent first)
     * @param unreadable names of the files that are not a well-formed JSON object, sorted
     */
    public record Result(List<ProfileSummary> profiles, List<String> unreadable) {
    }

    private PackageProfiles() {
    }

    public static Result extract(NpmPackage pkg) throws IOException {
        NpmPackage.NpmPackageFolder folder = pkg.getFolders().get("package");
        if (folder == null) {
            return new Result(List.of(), List.of());
        }
        List<ProfileSummary> profiles = new ArrayList<>();
        List<String> unreadable = new ArrayList<>();
        // listFiles() leaves out package.json, .index.json and HAPI's other bookkeeping files.
        for (String file : folder.listFiles()) {
            if (!file.toLowerCase(Locale.ROOT).endsWith(".json")) {
                continue;
            }
            byte[] content = folder.fetchFile(file);
            if (content == null) {
                continue;
            }
            try {
                Fields fields = scan(content);
                if ("StructureDefinition".equals(fields.resourceType) && fields.url != null) {
                    profiles.add(new ProfileSummary(fields.url, fields.version, fields.name, fields.type, fields.kind,
                            fields.derivation, fields.abstractFlag));
                }
            } catch (IOException e) {
                unreadable.add(file);
            }
        }
        profiles.sort(ORDER);
        unreadable.sort(Comparator.naturalOrder());
        return new Result(List.copyOf(profiles), List.copyOf(unreadable));
    }

    /** Top-level scalars of one JSON document; fails unless it is exactly one well-formed JSON object. */
    private static Fields scan(byte[] content) throws IOException {
        Fields fields = new Fields();
        try (JsonParser parser = JSON.createParser(content)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IOException("not a JSON object");
            }
            JsonToken token;
            while ((token = parser.nextToken()) == JsonToken.FIELD_NAME) {
                String field = parser.currentName();
                JsonToken value = parser.nextToken();
                if (value == JsonToken.START_OBJECT || value == JsonToken.START_ARRAY) {
                    parser.skipChildren();
                    continue;
                }
                if (value == JsonToken.VALUE_STRING) {
                    String text = parser.getText();
                    switch (field) {
                        case "resourceType" -> fields.resourceType = text;
                        case "url" -> fields.url = text;
                        case "version" -> fields.version = text;
                        case "name" -> fields.name = text;
                        case "type" -> fields.type = text;
                        case "kind" -> fields.kind = text;
                        case "derivation" -> fields.derivation = text;
                        default -> { }
                    }
                } else if ((value == JsonToken.VALUE_TRUE || value == JsonToken.VALUE_FALSE) && "abstract".equals(field)) {
                    fields.abstractFlag = value == JsonToken.VALUE_TRUE;
                }
            }
            if (token != JsonToken.END_OBJECT || parser.nextToken() != null) {
                throw new IOException("not exactly one JSON object");
            }
        }
        return fields;
    }

    private static final class Fields {
        String resourceType;
        String url;
        String version;
        String name;
        String type;
        String kind;
        String derivation;
        Boolean abstractFlag;
    }
}
