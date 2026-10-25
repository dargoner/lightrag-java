package io.github.lightrag.rdf;

import io.github.lightrag.ontology.AttributeValues;
import io.github.lightrag.ontology.Identity;
import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyCardinality;
import io.github.lightrag.ontology.OntologyConflictPolicy;
import io.github.lightrag.ontology.OntologyEntityType;
import io.github.lightrag.ontology.OntologyPattern;
import io.github.lightrag.ontology.OntologyProperty;
import io.github.lightrag.ontology.OntologyPropertyType;
import io.github.lightrag.ontology.OntologyRelationContract;
import io.github.lightrag.ontology.OntologyRelationType;
import io.github.lightrag.ontology.OntologyRoleConstraint;
import io.github.lightrag.ontology.OntologyStructureValidator;
import io.github.lightrag.ontology.PropertyConstraints;
import io.github.lightrag.ontology.SourceBinding;
import io.github.lightrag.ontology.rdf.ShaclPatternPortability;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValidityRequirement;
import io.github.lightrag.temporal.ValiditySource;
import jakarta.json.Json;
import jakarta.json.JsonArray;
import jakarta.json.JsonException;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.JsonString;
import jakarta.json.JsonStructure;
import jakarta.json.JsonValue;
import org.eclipse.rdf4j.model.BNode;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Literal;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.Triple;
import org.eclipse.rdf4j.model.Value;
import org.eclipse.rdf4j.model.ValueFactory;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.vocabulary.OWL;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.model.vocabulary.RDFS;
import org.eclipse.rdf4j.rio.RDFHandlerException;
import org.eclipse.rdf4j.rio.RDFParseException;
import org.eclipse.rdf4j.rio.RDFParser;
import org.eclipse.rdf4j.rio.Rio;
import org.eclipse.rdf4j.rio.RioSetting;
import org.eclipse.rdf4j.rio.helpers.XMLParserSettings;
import org.eclipse.rdf4j.rio.jsonld.JSONLDSettings;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * RDF4J-based importer for Turtle, RDF/XML and JSON-LD ontology documents.
 *
 * <p>The importer maps the supported RDF subset onto the dependency-free
 * {@link Ontology} model used by {@code lightrag-core}:
 *
 * <ul>
 *   <li>{@code owl:Class}/{@code rdfs:Class} become entity types;</li>
 *   <li>{@code owl:ObjectProperty} becomes a relation type with
 *       {@code rdfs:domain}/{@code rdfs:range} or {@code lg:relationPattern}
 *       patterns;</li>
 *   <li>{@code owl:DatatypeProperty} becomes an owner-scoped entity property
 *       ({@code lg:owner}, falling back to {@code rdfs:domain});</li>
 *   <li>{@code lg:RelationAttribute} becomes an owner-scoped relation property;</li>
 *   <li>{@code lg:SourceBinding}, {@code lg:version} and
 *       {@code lg:definitionHash} are imported when present;</li>
 *   <li>{@code rdfs:subClassOf} and {@code lg:abstract} populate entity
 *       inheritance and abstraction;</li>
 *   <li>{@code owl:SymmetricProperty} and the {@code lg:} relation contract
 *       vocabulary populate directionality, roles, domains/ranges, cardinality,
 *       temporal profile and conflict policy;</li>
 *   <li>SHACL {@code sh:datatype}/{@code sh:class} hints are used when the
 *       core vocabulary is absent; other SHACL constraints are reported.</li>
 * </ul>
 *
 * <p>Unsupported constructs (OWL restrictions, {@code owl:imports},
 * SHACL-SPARQL, external shapes, ...) are reported as
 * {@code UNSUPPORTED_CONSTRUCT} warnings and never silently dropped. Unknown
 * axioms additionally produce deterministic warnings when
 * {@link RdfImportOptions#allowUnknownAxioms()} is enabled. No reasoner is
 * used, no remote document is fetched, and the result is a draft: the importer
 * never assigns a version or applies governance changes.
 */
public final class OntologyRdfImporter {

    /** Base IRI used to resolve relative IRIs when no explicit base is supplied. */
    static final String DEFAULT_BASE_IRI = "https://lightrag.invalid/rdf/import/";

    private static final ValueFactory VALUE_FACTORY = SimpleValueFactory.getInstance();

    private OntologyRdfImporter() {}

    /**
     * Imports an ontology from RDF content.
     *
     * @param content the RDF document; must not be {@code null}
     * @param options import options; must not be {@code null}
     * @return the imported ontology, sorted warnings and statement counts
     * @throws OntologyImportException when the document is malformed, exceeds a
     *                                 limit, uses a rejected security feature,
     *                                 or contains conflicting declarations
     */
    public static ImportResult importOntology(String content, RdfImportOptions options) {
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(options, "options");
        content = stripBom(content);

        enforceMaxBytes(content, options.maxBytes());
        RdfImportFormat format = options.format() == RdfImportFormat.AUTO
            ? detectFormat(content)
            : options.format();

        if (format == RdfImportFormat.JSONLD) {
            preflightJsonLd(content);
        }

        BoundedRdfHandler handler = new BoundedRdfHandler(
            options.maxTriples(),
            options.maxLiteralBytes(),
            options.maxIriBytes()
        );
        RDFParser parser = createConfiguredParser(format, options);
        parser.setRDFHandler(handler);

        String baseIri = options.baseIri() == null ? DEFAULT_BASE_IRI : options.baseIri();
        try {
            parser.parse(new StringReader(content), baseIri);
        } catch (OntologyImportException e) {
            throw e;
        } catch (RDFParseException | RDFHandlerException e) {
            throw unwrapImportException(e)
                .orElseGet(() -> new OntologyImportException(
                    "Failed to parse " + format + " document: " + e.getMessage(), e
                ));
        } catch (IOException e) {
            throw new OntologyImportException("Failed to read RDF document: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            throw unwrapImportException(e)
                .orElseGet(() -> new OntologyImportException(
                    "Failed to parse " + format + " document: " + e.getMessage(), e
                ));
        }

        SortedSet<String> warnings = new TreeSet<>();
        Mapper mapper = new Mapper(
            handler.model(),
            handler.statementCount(),
            options,
            warnings
        );
        return mapper.map();
    }

    /**
     * Imports an ontology from a local RDF file, aborting once the configured
     * byte limit is exceeded instead of reading the whole file first.
     *
     * @param path    the RDF document path; must not be {@code null}
     * @param options import options; must not be {@code null}
     * @return the imported ontology, sorted warnings and statement counts
     * @throws OntologyImportException when the file cannot be read, exceeds the
     *                                 byte limit, or the content is invalid
     */
    public static ImportResult importOntology(Path path, RdfImportOptions options) {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(options, "options");
        return importOntology(readBounded(path, options.maxBytes()), options);
    }

    private static String readBounded(Path path, long maxBytes) {
        try (InputStream input = Files.newInputStream(path)) {
            return readBounded(input, maxBytes, path);
        } catch (IOException e) {
            throw new OntologyImportException(
                "Failed to read RDF document " + path + ": " + e.getMessage(), e
            );
        }
    }

    static String readBounded(InputStream input, long maxBytes, Path source) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        long total = 0;
        int read;
        while ((read = input.read(chunk)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new OntologyImportException(
                    "RDF input exceeds the maximum of " + maxBytes
                        + " UTF-8 bytes: " + source
                );
            }
            buffer.write(chunk, 0, read);
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * Imports an ontology using {@link RdfImportOptions#defaults()}.
     */
    public static ImportResult importOntology(String content) {
        return importOntology(content, RdfImportOptions.defaults());
    }

    /**
     * Creates a parser with the security settings required by the plan.
     *
     * <p>Package-private so the security read-back assertions can be tested
     * without exposing RDF4J in the public API. Every setting is applied and
     * then read back; if a setting is unsupported or ignored, the format is
     * rejected (fail-closed).
     */
    static RDFParser createConfiguredParser(RdfImportFormat format, RdfImportOptions options) {
        Objects.requireNonNull(format, "format");
        Objects.requireNonNull(options, "options");
        if (format == RdfImportFormat.AUTO || format.rdf4jFormat() == null) {
            throw new OntologyImportException("AUTO is not a concrete RDF parser format");
        }

        RDFParser parser;
        try {
            parser = Rio.createParser(format.rdf4jFormat());
        } catch (RuntimeException e) {
            throw new OntologyImportException(
                "RDF4J parser for " + format + " is not available: " + e.getMessage(), e
            );
        }

        switch (format) {
            case RDFXML -> configureXmlSecurity(parser);
            case JSONLD -> configureJsonLdSecurity(parser, options);
            case TURTLE, AUTO -> {
                // Turtle has no DTD or remote-context mechanism.
            }
        }
        return parser;
    }

    private static void configureXmlSecurity(RDFParser parser) {
        setAndVerify(parser, XMLParserSettings.SECURE_PROCESSING, Boolean.TRUE);
        setAndVerify(parser, XMLParserSettings.DISALLOW_DOCTYPE_DECL, Boolean.TRUE);
        setAndVerify(parser, XMLParserSettings.LOAD_EXTERNAL_DTD, Boolean.FALSE);
        setAndVerify(parser, XMLParserSettings.EXTERNAL_GENERAL_ENTITIES, Boolean.FALSE);
        setAndVerify(parser, XMLParserSettings.EXTERNAL_PARAMETER_ENTITIES, Boolean.FALSE);
        setAndVerify(parser, XMLParserSettings.FAIL_ON_SAX_NON_FATAL_ERRORS, Boolean.TRUE);
    }

    private static void configureJsonLdSecurity(RDFParser parser, RdfImportOptions options) {
        setAndVerify(parser, JSONLDSettings.SECURE_MODE, Boolean.TRUE);
        setAndVerify(parser, JSONLDSettings.WHITELIST, Set.of());
        setAndVerify(parser, JSONLDSettings.DOCUMENT_LOADER_CACHE, Boolean.FALSE);
        setAndVerify(parser, JSONLDSettings.EXCEPTION_ON_WARNING, Boolean.TRUE);

        setAndVerify(parser, JSONLDSettings.DOCUMENT_LOADER, new SecureDocumentLoader());
    }

    private static <T> void setAndVerify(RDFParser parser, RioSetting<T> setting, T expected) {
        if (!parser.getSupportedSettings().contains(setting)) {
            throw new OntologyImportException(
                "RDF parser does not support the required security setting "
                    + setting.getKey() + "; the format is rejected"
            );
        }
        try {
            parser.set(setting, expected);
        } catch (RuntimeException e) {
            throw new OntologyImportException(
                "Failed to apply security setting " + setting.getKey() + ": " + e.getMessage(), e
            );
        }
        T actual;
        try {
            actual = parser.getParserConfig().get(setting);
        } catch (RuntimeException e) {
            throw new OntologyImportException(
                "Failed to read back security setting " + setting.getKey() + ": " + e.getMessage(), e
            );
        }
        if (!Objects.equals(expected, actual)) {
            throw new OntologyImportException(
                "Security setting " + setting.getKey() + " was not applied as requested (expected "
                    + expected + ", actual " + actual + "); the format is rejected"
            );
        }
    }

    private static String stripBom(String content) {
        return content.startsWith("\uFEFF") ? content.substring(1) : content;
    }

    private static void enforceMaxBytes(String content, long maxBytes) {
        long bytes = RdfIriSupport.utf8Length(content);
        if (bytes > maxBytes) {
            throw new OntologyImportException(
                "RDF input exceeds the maximum of " + maxBytes + " UTF-8 bytes (" + bytes + ")"
            );
        }
    }

    private static RdfImportFormat detectFormat(String content) {
        String trimmed = content.stripLeading();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            return RdfImportFormat.JSONLD;
        }
        if (trimmed.startsWith("<?xml")
            || trimmed.contains("<rdf:RDF")
            || (trimmed.startsWith("<") && trimmed.contains("xmlns"))) {
            return RdfImportFormat.RDFXML;
        }
        return RdfImportFormat.TURTLE;
    }

    /**
     * Rejects remote JSON-LD contexts and any {@code @import} before RDF4J is
     * invoked. Inline context objects remain supported; term mappings do not
     * trigger document loading.
     */
    private static void preflightJsonLd(String content) {
        JsonStructure root;
        try (JsonReader reader = Json.createReader(new StringReader(content))) {
            root = reader.read();
        } catch (JsonException | IllegalStateException e) {
            throw new OntologyImportException("Invalid JSON-LD document: " + e.getMessage(), e);
        }
        scanJson(root);
    }

    private static void scanJson(JsonValue value) {
        switch (value.getValueType()) {
            case OBJECT -> {
                JsonObject object = value.asJsonObject();
                for (Map.Entry<String, JsonValue> entry : object.entrySet()) {
                    String key = entry.getKey();
                    JsonValue child = entry.getValue();
                    if ("@import".equals(key)) {
                        throw new OntologyImportException(
                            "JSON-LD @import is not allowed: the importer is offline-only"
                        );
                    }
                    if ("@context".equals(key)) {
                        checkContext(child);
                    } else {
                        scanJson(child);
                    }
                }
            }
            case ARRAY -> value.asJsonArray().forEach(OntologyRdfImporter::scanJson);
            default -> {
                // scalars carry no context references
            }
        }
    }

    private static void checkContext(JsonValue context) {
        switch (context.getValueType()) {
            case STRING -> checkContextString(((JsonString) context).getString());
            case ARRAY -> {
                JsonArray array = context.asJsonArray();
                for (JsonValue item : array) {
                    if (item.getValueType() == JsonValue.ValueType.STRING) {
                        checkContextString(((JsonString) item).getString());
                    } else {
                        scanJson(item);
                    }
                }
            }
            default -> scanJson(context);
        }
    }

    private static void checkContextString(String value) {
        String trimmed = value == null ? "" : value.strip();
        if (trimmed.isEmpty()) {
            return;
        }
        if (RdfIriSupport.isRemoteUrl(trimmed)) {
            throw new OntologyImportException(
                "Remote JSON-LD @context is not allowed (offline import): " + abbreviate(trimmed)
            );
        }
        throw new OntologyImportException(
            "Local or relative JSON-LD @context is not allowed (offline import): " + abbreviate(trimmed)
        );
    }

    private static Optional<OntologyImportException> unwrapImportException(Throwable throwable) {
        Throwable current = throwable;
        int depth = 0;
        while (current != null && depth++ < 16) {
            if (current instanceof OntologyImportException importException) {
                return Optional.of(importException);
            }
            current = current.getCause();
        }
        return Optional.empty();
    }

    private static String abbreviate(String value) {
        return value.length() <= 120 ? value : value.substring(0, 120) + "...";
    }

    // ------------------------------------------------------------------
    // Model mapping
    // ------------------------------------------------------------------

    private enum NodeKind {
        CLASS,
        OBJECT_PROPERTY,
        DATATYPE_PROPERTY,
        RELATION_ATTRIBUTE,
        SOURCE_BINDING,
        RELATION_PATTERN
    }

    private enum PropertyKind {
        ENTITY,
        RELATION
    }

    private record PropertyKey(
        PropertyKind kind,
        String ownerIdentity,
        String propertyIdentity
    ) implements Comparable<PropertyKey> {
        @Override
        public int compareTo(PropertyKey other) {
            int result = kind.compareTo(other.kind);
            if (result != 0) {
                return result;
            }
            result = ownerIdentity.compareTo(other.ownerIdentity);
            return result != 0 ? result : propertyIdentity.compareTo(other.propertyIdentity);
        }
    }

    private record PropertyDeclaration(
        PropertyKind kind,
        String ownerIdentity,
        String propertyIdentity,
        String displayName,
        OntologyPropertyType type,
        String description,
        PropertyConstraints constraints,
        SourceBinding sourceBinding
    ) {
        boolean sameFields(PropertyDeclaration other) {
            return displayName.equals(other.displayName)
                && type == other.type
                && Objects.equals(description, other.description)
                && Objects.equals(constraints, other.constraints)
                && Objects.equals(sourceBinding, other.sourceBinding);
        }

        List<String> differences(PropertyDeclaration other) {
            List<String> result = new ArrayList<>();
            if (!displayName.equals(other.displayName)) {
                result.add("display name");
            }
            if (type != other.type) {
                result.add("valueType");
            }
            if (!Objects.equals(description, other.description)) {
                result.add("description");
            }
            if (!Objects.equals(constraints, other.constraints)) {
                result.add("constraints");
            }
            if (!Objects.equals(sourceBinding, other.sourceBinding)) {
                result.add("sourceBinding");
            }
            return result;
        }
    }

    private record ClassInfo(String iri, String label, String description, SourceBinding binding) {}

    private record RelationInfo(
        String iri,
        String label,
        String description,
        List<OntologyPattern> patterns,
        SourceBinding binding
    ) {}

    private static final class Mapper {

        private final Model model;
        private final int statementCount;
        private final RdfImportOptions options;
        private final SortedSet<String> warnings;
        private final RdfListWalker listWalker;
        private final String extensionNamespace;

        private final Map<String, EnumSet<NodeKind>> kindsByIri = new HashMap<>();
        private final SortedSet<String> classIris = new TreeSet<>();
        private final SortedSet<String> objectPropertyIris = new TreeSet<>();
        private final SortedSet<String> datatypePropertyIris = new TreeSet<>();
        private final SortedSet<String> relationAttributeIris = new TreeSet<>();

        private final Map<String, ClassInfo> classes = new TreeMap<>();
        private final Map<String, String> classLabelByIri = new TreeMap<>();
        private final Map<String, String> classIdentityToIri = new TreeMap<>();
        private final Map<String, RelationInfo> relations = new TreeMap<>();
        private final Map<String, String> relationLabelByIri = new TreeMap<>();
        private final Map<String, String> relationIdentityToIri = new TreeMap<>();
        private final Map<PropertyKey, PropertyDeclaration> declarations = new TreeMap<>();
        private final Map<String, Integer> ignoredPredicates = new TreeMap<>();
        private final Map<String, Integer> ignoredTypes = new TreeMap<>();
        private final Map<String, Integer> unsupportedConstructs = new TreeMap<>();

        private final Map<String, List<String>> parentsByClassIri = new TreeMap<>();
        private final Map<String, Boolean> abstractByClassIri = new TreeMap<>();
        private final Map<String, OntologyRelationContract> contractsByRelationIri = new TreeMap<>();
        private final Map<String, OntologyPropertyType> shaclDatatypesByPropertyIri = new TreeMap<>();
        private final Map<String, Set<String>> shaclDatatypeIrisByPropertyIri = new TreeMap<>();
        private final Map<String, String> rangeDatatypeIrisByPropertyIri = new TreeMap<>();
        private final Map<String, List<EnumDatatypeCheck>> shaclEnumChecksByPropertyIri =
            new TreeMap<>();
        private final Map<String, List<OntologyPattern>> shaclPatternsByRelationIri = new TreeMap<>();
        private final Map<String, List<PropertyConstraints>> shaclConstraintsByPropertyIri =
            new TreeMap<>();

        private int sourceBindingCount;

        Mapper(Model model, int statementCount, RdfImportOptions options, SortedSet<String> warnings) {
            this.model = model;
            this.statementCount = statementCount;
            this.options = options;
            this.warnings = warnings;
            this.listWalker = new RdfListWalker(model, options.maxDepth(), options.maxNodes(), warnings);
            this.extensionNamespace = resolveExtensionNamespace();
        }

        ImportResult map() {
            collectNodeKinds();
            buildClasses();
            readShaclShapes();
            buildRelations();
            importInheritance();
            importDatatypeProperties();
            importRelationAttributes();
            importContracts();
            collectUnsupportedConstructs();
            collectUnknownAxioms();
            flushUnsupportedConstructs();

            if (statementCount == 0) {
                warnings.add("The RDF document contained no statements.");
            }

            String version = readVersion();
            Map<String, String> metadata = readMetadata();
            List<OntologyEntityType> entityTypes = buildEntityTypes();
            List<OntologyRelationType> relationTypes = buildRelationTypes();

            try {
                Ontology ontology = new Ontology(entityTypes, relationTypes, version, metadata);
                // Imported declarations must satisfy the same invariants as hand-built
                // ontologies; otherwise an invalid regex or contradictory range would
                // only surface at write time.
                OntologyStructureValidator.validate(ontology);
                ImportResult.ImportStats stats = new ImportResult.ImportStats(
                    statementCount,
                    entityTypes.size(),
                    relationTypes.size(),
                    declarations.size(),
                    relationTypes.stream().mapToInt(type -> type.patterns().size()).sum(),
                    sourceBindingCount,
                    ignoredPredicates.values().stream().mapToInt(Integer::intValue).sum()
                        + ignoredTypes.values().stream().mapToInt(Integer::intValue).sum()
                );
                return new ImportResult(ontology, List.copyOf(warnings), stats);
            } catch (OntologyImportException e) {
                throw e;
            } catch (IllegalArgumentException e) {
                throw new OntologyImportException("Imported ontology is invalid: " + e.getMessage(), e);
            }
        }

        // --------------------------------------------------------------
        // Extension namespace discovery
        // --------------------------------------------------------------

        private String resolveExtensionNamespace() {
            if (options.extensionNamespace() != null) {
                return options.extensionNamespace();
            }

            Map<String, Integer> scores = new TreeMap<>();
            Set<String> eligible = new HashSet<>();

            for (Statement statement : model) {
                String predicate = statement.getPredicate().stringValue();
                String local = RdfIriSupport.localName(predicate);
                if (RdfVocabulary.EXTENSION_LOCAL_NAMES.contains(local)
                    && !RdfIriSupport.isStandardVocabulary(predicate)) {
                    String namespace = RdfIriSupport.namespaceOf(predicate);
                    scores.merge(namespace, 1, Integer::sum);
                    if (local.equals(RdfVocabulary.OWNER)
                        || local.equals(RdfVocabulary.RELATION_PATTERN)
                        || local.equals(RdfVocabulary.ATTRIBUTE_NAME)
                        || local.equals(RdfVocabulary.VALUE_TYPE)
                        || local.equals(RdfVocabulary.SOURCE_BINDING)
                        || local.equals(RdfVocabulary.DEFINITION_HASH)
                        || local.equals(RdfVocabulary.VERSION)) {
                        eligible.add(namespace);
                    }
                }
                if (statement.getPredicate().equals(RDF.TYPE)
                    && statement.getObject() instanceof IRI typeIri) {
                    String typeLocal = RdfIriSupport.localName(typeIri.stringValue());
                    if (typeLocal.equals(RdfVocabulary.RELATION_ATTRIBUTE_TYPE)
                        || typeLocal.equals(RdfVocabulary.SOURCE_BINDING_TYPE)
                        || typeLocal.equals(RdfVocabulary.RELATION_PATTERN_TYPE)) {
                        String namespace = RdfIriSupport.namespaceOf(typeIri.stringValue());
                        if (!RdfIriSupport.isStandardVocabulary(typeIri.stringValue())) {
                            scores.merge(namespace, 3, Integer::sum);
                            eligible.add(namespace);
                        }
                    }
                }
            }

            if (eligible.isEmpty()) {
                return null;
            }

            String best = null;
            int bestScore = Integer.MIN_VALUE;
            for (String namespace : eligible) {
                int score = scores.getOrDefault(namespace, 0);
                if (score > bestScore || (score == bestScore && best != null && namespace.compareTo(best) < 0)) {
                    best = namespace;
                    bestScore = score;
                }
            }
            if (eligible.size() > 1) {
                warnings.add(
                    "Multiple LightRAG extension namespaces detected; using '" + best + "'"
                );
            }
            return best;
        }

        private IRI extensionIri(String localName) {
            if (extensionNamespace == null) {
                throw new IllegalStateException("No extension namespace resolved");
            }
            return VALUE_FACTORY.createIRI(extensionNamespace + localName);
        }

        // --------------------------------------------------------------
        // Node classification
        // --------------------------------------------------------------

        private void collectNodeKinds() {
            for (Statement statement : model.filter(null, RDF.TYPE, null)) {
                Resource subject = statement.getSubject();
                Value typeValue = statement.getObject();
                if (!(typeValue instanceof IRI typeIri)) {
                    continue;
                }
                String type = typeIri.stringValue();

                if (type.equals(OWL.CLASS.stringValue()) || type.equals(RDFS.CLASS.stringValue())) {
                    registerClass(subject);
                } else if (type.equals(OWL.OBJECTPROPERTY.stringValue())
                    || type.equals(OWL.SYMMETRICPROPERTY.stringValue())) {
                    registerObjectProperty(subject);
                } else if (type.equals(OWL.DATATYPEPROPERTY.stringValue())) {
                    registerDatatypeProperty(subject);
                } else if (type.equals(OWL.ONTOLOGY.stringValue())) {
                    // Ontology header is metadata only; nothing to import from the header itself.
                } else if (extensionNamespace != null
                    && type.equals(extensionIri(RdfVocabulary.RELATION_ATTRIBUTE_TYPE).stringValue())) {
                    registerRelationAttribute(subject);
                } else if (extensionNamespace != null
                    && type.equals(extensionIri(RdfVocabulary.SOURCE_BINDING_TYPE).stringValue())) {
                    // Binding nodes are normally blank nodes referenced from lg:sourceBinding.
                    if (subject instanceof IRI) {
                        registerKind(subject, NodeKind.SOURCE_BINDING, "source binding");
                    }
                } else if (extensionNamespace != null
                    && type.equals(extensionIri(RdfVocabulary.RELATION_PATTERN_TYPE).stringValue())) {
                    // Pattern nodes are normally blank nodes referenced from lg:relationPattern.
                    if (subject instanceof IRI) {
                        registerKind(subject, NodeKind.RELATION_PATTERN, "relation pattern");
                    }
                }
                // Remaining types are counted as ignored axioms by collectUnknownAxioms().
            }
        }

        private void registerClass(Resource subject) {
            if (!(subject instanceof IRI iri)) {
                warnings.add("Anonymous owl:Class/rdfs:Class declarations are not imported.");
                return;
            }
            String value = iri.stringValue();
            if (RdfIriSupport.isStandardVocabulary(value)) {
                return;
            }
            registerKind(iri, NodeKind.CLASS, "class");
            classIris.add(value);
        }

        private void registerObjectProperty(Resource subject) {
            if (!(subject instanceof IRI iri)) {
                warnings.add("Anonymous owl:ObjectProperty declarations are not imported.");
                return;
            }
            String value = iri.stringValue();
            if (RdfIriSupport.isStandardVocabulary(value)) {
                return;
            }
            registerKind(iri, NodeKind.OBJECT_PROPERTY, "object property");
            objectPropertyIris.add(value);
        }

        private void registerDatatypeProperty(Resource subject) {
            if (!(subject instanceof IRI iri)) {
                warnings.add("Anonymous owl:DatatypeProperty declarations are not imported.");
                return;
            }
            String value = iri.stringValue();
            if (RdfIriSupport.isStandardVocabulary(value)) {
                return;
            }
            registerKind(iri, NodeKind.DATATYPE_PROPERTY, "datatype property");
            datatypePropertyIris.add(value);
        }

        private void registerRelationAttribute(Resource subject) {
            if (!(subject instanceof IRI iri)) {
                warnings.add("Anonymous lg:RelationAttribute declarations are not imported.");
                return;
            }
            String value = iri.stringValue();
            if (RdfIriSupport.isStandardVocabulary(value)) {
                return;
            }
            registerKind(iri, NodeKind.RELATION_ATTRIBUTE, "relation attribute");
            relationAttributeIris.add(value);
        }

        private void registerKind(Resource subject, NodeKind kind, String label) {
            if (!(subject instanceof IRI iri)) {
                warnings.add("Anonymous " + label + " declarations are not imported.");
                return;
            }
            String value = iri.stringValue();
            EnumSet<NodeKind> kinds = kindsByIri.computeIfAbsent(value, key -> EnumSet.noneOf(NodeKind.class));
            if (!kinds.isEmpty() && !kinds.contains(kind)) {
                throw new OntologyImportException(
                    "IRI '" + value + "' is declared as both " + kinds + " and " + kind
                );
            }
            kinds.add(kind);
        }

        // --------------------------------------------------------------
        // Classes and relations
        // --------------------------------------------------------------

        private void buildClasses() {
            for (String iriString : classIris) {
                IRI subject = VALUE_FACTORY.createIRI(iriString);
                String label = labelOrLocalName(subject, iriString, "class");
                String description = singleLiteral(
                    subject, RDFS.COMMENT, "rdfs:comment of " + iriString);
                SourceBinding binding = sourceBinding(subject);
                String identity = identityOf(label, "class");

                String previous = classIdentityToIri.putIfAbsent(identity, iriString);
                if (previous != null) {
                    throw new OntologyImportException(
                        "Duplicate entity identity '" + identity + "' for class IRIs "
                            + previous + " and " + iriString
                    );
                }
                classes.put(iriString, new ClassInfo(iriString, label, description, binding));
                classLabelByIri.put(iriString, label);
            }
        }

        private void buildRelations() {
            for (String iriString : objectPropertyIris) {
                IRI subject = VALUE_FACTORY.createIRI(iriString);
                String label = labelOrLocalName(subject, iriString, "object property");
                String description = singleLiteral(
                    subject, RDFS.COMMENT, "rdfs:comment of " + iriString);
                SourceBinding binding = sourceBinding(subject);
                List<OntologyPattern> patterns = mergeShaclPatterns(
                    iriString, readPatterns(subject, iriString)
                );
                String identity = identityOf(label, "relation");

                String previous = relationIdentityToIri.putIfAbsent(identity, iriString);
                if (previous != null) {
                    throw new OntologyImportException(
                        "Duplicate relation identity '" + identity + "' for object property IRIs "
                            + previous + " and " + iriString
                    );
                }
                relations.put(iriString, new RelationInfo(
                    iriString, label, description, patterns, binding
                ));
                relationLabelByIri.put(iriString, label);
            }
        }

        private List<OntologyPattern> mergeShaclPatterns(
            String relationIri,
            List<OntologyPattern> patterns
        ) {
            List<OntologyPattern> hints = shaclPatternsByRelationIri.get(relationIri);
            if (hints == null || hints.isEmpty()) {
                return patterns;
            }
            Map<String, OntologyPattern> merged = new TreeMap<>();
            for (OntologyPattern pattern : patterns) {
                merged.put(pattern.identityId(), pattern);
            }
            for (OntologyPattern pattern : hints) {
                merged.putIfAbsent(pattern.identityId(), pattern);
            }
            return List.copyOf(merged.values());
        }

        private List<OntologyPattern> readPatterns(Resource subject, String iriString) {
            Map<String, OntologyPattern> result = new TreeMap<>();

            if (extensionNamespace != null) {
                List<Value> patternNodes = objects(subject, extensionIri(RdfVocabulary.RELATION_PATTERN));
                if (!patternNodes.isEmpty()) {
                    if (!objects(subject, RDFS.DOMAIN).isEmpty()
                        || !objects(subject, RDFS.RANGE).isEmpty()) {
                        warnings.add(
                            "Relation '" + iriString + "' declares both lg:relationPattern and "
                                + "rdfs:domain/rdfs:range; the latter are ignored."
                        );
                    }
                    for (Value node : patternNodes) {
                        if (!(node instanceof Resource resource)) {
                            warnings.add("lg:relationPattern of " + iriString + " is not a resource; skipped.");
                            continue;
                        }
                        Value source = patternEndpoint(
                            resource,
                            extensionIri(RdfVocabulary.SOURCE_CLASS),
                            RDFS.DOMAIN,
                            "lg:sourceClass of " + iriString,
                            "rdfs:domain of " + iriString
                        );
                        Value target = patternEndpoint(
                            resource,
                            extensionIri(RdfVocabulary.TARGET_CLASS),
                            RDFS.RANGE,
                            "lg:targetClass of " + iriString,
                            "rdfs:range of " + iriString
                        );
                        addPattern(result, source, target, "lg:relationPattern of " + iriString);
                    }
                    return List.copyOf(result.values());
                }
            }

            List<Value> domains = objects(subject, RDFS.DOMAIN);
            List<Value> ranges = objects(subject, RDFS.RANGE);
            if (domains.isEmpty() && ranges.isEmpty()) {
                return List.of();
            }
            if (domains.size() != 1 || ranges.size() != 1) {
                warnings.add(
                    "Relation '" + iriString
                        + "' has multiple or incomplete rdfs:domain/rdfs:range declarations; "
                        + "patterns are omitted."
                );
                return List.of();
            }
            addPattern(result, domains.get(0), ranges.get(0), "rdfs:domain/rdfs:range of " + iriString);
            return List.copyOf(result.values());
        }

        /**
         * Resolves one pattern endpoint with an explicit priority: the
         * extension predicate wins when present, and the fallback predicate
         * is used only when the extension predicate is absent. Each
         * predicate must still be internally unique; priority between
         * fields never hides a conflict within one field.
         */
        private Value patternEndpoint(
            Resource resource,
            IRI extensionPredicate,
            IRI fallbackPredicate,
            String extensionField,
            String fallbackField
        ) {
            List<Value> extensionValues = objects(resource, extensionPredicate);
            IRI extension = uniqueIriEndpoint(extensionValues, extensionField);
            IRI fallback = uniqueIriEndpoint(objects(resource, fallbackPredicate), fallbackField);
            return extensionValues.isEmpty() ? fallback : extension;
        }

        private static IRI uniqueIriEndpoint(List<Value> values, String field) {
            Map<String, IRI> iris = new TreeMap<>();
            boolean anonymous = false;
            for (Value value : values) {
                if (value instanceof IRI iri) {
                    iris.putIfAbsent(iri.stringValue(), iri);
                } else {
                    anonymous = true;
                }
            }
            if (iris.size() > 1) {
                throw new OntologyImportException(
                    field + " has conflicting values: " + iris.keySet()
                );
            }
            if (!iris.isEmpty() && anonymous) {
                throw new OntologyImportException(
                    field + " mixes IRI and anonymous endpoint values"
                );
            }
            return iris.isEmpty() ? null : iris.values().iterator().next();
        }

        private void addPattern(
            Map<String, OntologyPattern> result,
            Value sourceValue,
            Value targetValue,
            String context
        ) {
            if (!(sourceValue instanceof IRI source) || !(targetValue instanceof IRI target)) {
                warnings.add("Anonymous or missing endpoint class in " + context + "; pattern skipped.");
                return;
            }
            String sourceLabel = classLabelByIri.get(source.stringValue());
            String targetLabel = classLabelByIri.get(target.stringValue());
            if (sourceLabel == null || targetLabel == null) {
                warnings.add(
                    context + " references an undeclared class ("
                        + source.stringValue() + " -> " + target.stringValue()
                        + "); pattern skipped."
                );
                return;
            }
            OntologyPattern pattern = new OntologyPattern(sourceLabel, targetLabel);
            result.putIfAbsent(pattern.identityId(), pattern);
        }

        // --------------------------------------------------------------
        // Datatype properties
        // --------------------------------------------------------------

        private void importDatatypeProperties() {
            for (String iriString : datatypePropertyIris) {
                IRI subject = VALUE_FACTORY.createIRI(iriString);
                List<Value> ownerValues = extensionNamespace == null
                    ? List.of()
                    : objects(subject, extensionIri(RdfVocabulary.OWNER));
                List<IRI> explicitOwners = distinctIris(ownerValues, "lg:owner of " + iriString);
                if (explicitOwners.size() > 1) {
                    throw new OntologyImportException(
                        "Datatype property '" + iriString + "' has multiple lg:owner values"
                    );
                }

                List<Value> domains = objects(subject, RDFS.DOMAIN);
                List<IRI> owners;
                if (explicitOwners.size() == 1) {
                    IRI owner = explicitOwners.get(0);
                    String ownerIri = owner.stringValue();
                    if (!classLabelByIri.containsKey(ownerIri)) {
                        throw new OntologyImportException(
                            "lg:owner '" + ownerIri + "' of datatype property '" + iriString
                                + "' is not a declared owl:Class"
                        );
                    }
                    for (Value domain : domains) {
                        if (isUnionExpression(domain)) {
                            warnings.add(
                                "Datatype property '" + iriString
                                    + "' declares both lg:owner and a union rdfs:domain; "
                                    + "lg:owner takes precedence and the union is ignored."
                            );
                            continue;
                        }
                        if (domain instanceof IRI domainIri
                            && domainIri.stringValue().equals(ownerIri)) {
                            continue;
                        }
                        throw new OntologyImportException(
                            "Datatype property '" + iriString + "' declares lg:owner '" + ownerIri
                                + "' but rdfs:domain '" + describe(domain) + "'"
                        );
                    }
                    owners = List.of(owner);
                } else {
                    if (domains.isEmpty()) {
                        warnings.add(
                            "Datatype property '" + iriString
                                + "' has neither lg:owner nor rdfs:domain; skipped."
                        );
                        continue;
                    }
                    if (domains.size() > 1) {
                        throw new OntologyImportException(
                            "Datatype property '" + iriString
                                + "' has multiple rdfs:domain values; ownership is ambiguous"
                        );
                    }
                    owners = resolveOwners(domains.get(0), iriString);
                    if (owners.isEmpty()) {
                        continue;
                    }
                }

                String name = labelOrLocalName(subject, iriString, "entity property");
                OntologyPropertyType type = resolvePropertyType(subject, iriString);
                String description = singleLiteral(
                    subject, RDFS.COMMENT, "rdfs:comment of " + iriString);
                SourceBinding binding = sourceBinding(subject);

                for (IRI owner : owners) {
                    String ownerLabel = classLabelByIri.get(owner.stringValue());
                    addDeclaration(
                        PropertyKind.ENTITY,
                        ownerLabel,
                        name,
                        type,
                        description,
                        constraintsFor(subject, iriString, type),
                        binding
                    );
                }
            }
        }

        private List<IRI> resolveOwners(Value domain, String propertyIri) {
            if (domain instanceof IRI iri) {
                if (isUnionExpression(iri)) {
                    return unionMembers(iri, "rdfs:domain of " + propertyIri);
                }
                if (classLabelByIri.containsKey(iri.stringValue())) {
                    return List.of(iri);
                }
                warnings.add(
                    "Datatype property '" + propertyIri + "' has rdfs:domain '"
                        + iri.stringValue() + "' which is not a declared owl:Class; skipped."
                );
                return List.of();
            }
            if (domain instanceof BNode) {
                if (isUnionExpression(domain)) {
                    return unionMembers(domain, "rdfs:domain of " + propertyIri);
                }
                warnings.add(
                    "Datatype property '" + propertyIri
                        + "' has an anonymous rdfs:domain class expression; skipped."
                );
                return List.of();
            }
            warnings.add(
                "Datatype property '" + propertyIri
                    + "' has a non-resource rdfs:domain; skipped."
            );
            return List.of();
        }

        private List<IRI> unionMembers(Value unionHead, String context) {
            if (!(unionHead instanceof Resource head)) {
                warnings.add(context + " has an invalid owl:unionOf head; skipped.");
                return List.of();
            }
            List<Value> unionLists = objects(head, OWL.UNIONOF);
            if (unionLists.size() != 1) {
                warnings.add(
                    context + " must contain exactly one owl:unionOf, found " + unionLists.size() + "; skipped."
                );
                return List.of();
            }
            RdfListWalker.ReadResult read = listWalker.read(unionLists.get(0), context);
            if (!read.complete()) {
                warnings.add(context + " is incomplete or cyclic; the union is ignored.");
                return List.of();
            }
            if (read.values().isEmpty()) {
                warnings.add(context + " contains an empty owl:unionOf; skipped.");
                return List.of();
            }

            Set<String> seen = new LinkedHashSet<>();
            List<IRI> members = new ArrayList<>();
            for (Value member : read.values()) {
                if (!(member instanceof IRI iri) || isUnionExpression(member)) {
                    warnings.add(
                        context + " contains an anonymous or nested class expression; the union is skipped."
                    );
                    return List.of();
                }
                String value = iri.stringValue();
                if (!classLabelByIri.containsKey(value)) {
                    warnings.add(
                        context + " references an undeclared class '" + value + "'; the union is skipped."
                    );
                    return List.of();
                }
                if (seen.add(value)) {
                    members.add(iri);
                }
            }
            return List.copyOf(members);
        }

        private boolean isUnionExpression(Value value) {
            return value instanceof Resource resource
                && !objects(resource, OWL.UNIONOF).isEmpty();
        }

        // --------------------------------------------------------------
        // Relation attributes
        // --------------------------------------------------------------

        private void importRelationAttributes() {
            for (String iriString : relationAttributeIris) {
                IRI subject = VALUE_FACTORY.createIRI(iriString);
                List<Value> ownerValues = extensionNamespace == null
                    ? List.of()
                    : objects(subject, extensionIri(RdfVocabulary.OWNER));
                List<IRI> owners = distinctIris(ownerValues, "lg:owner of " + iriString);
                if (owners.size() != 1) {
                    throw new OntologyImportException(
                        "Relation attribute '" + iriString + "' requires exactly one lg:owner"
                    );
                }
                String ownerIri = owners.get(0).stringValue();
                String ownerLabel = relationLabelByIri.get(ownerIri);
                if (ownerLabel == null) {
                    throw new OntologyImportException(
                        "lg:owner '" + ownerIri + "' of relation attribute '" + iriString
                            + "' is not a declared owl:ObjectProperty"
                    );
                }

                String name = relationAttributeName(subject, iriString);
                OntologyPropertyType type = resolvePropertyType(subject, iriString);
                String description = extensionNamespace == null
                    ? null
                    : singleLiteral(
                        subject,
                        extensionIri(RdfVocabulary.DESCRIPTION),
                        "lg:description of " + iriString
                    );
                // The comment is validated even when lg:description wins, so
                // conflicting comments cannot hide behind the preferred field.
                String comment = singleLiteral(
                    subject, RDFS.COMMENT, "rdfs:comment of " + iriString);
                if (description == null) {
                    description = comment;
                }
                SourceBinding binding = sourceBinding(subject);
                addDeclaration(
                    PropertyKind.RELATION,
                    ownerLabel,
                    name,
                    type,
                    description,
                    constraintsFor(subject, iriString, type),
                    binding
                );
            }
        }

        private String relationAttributeName(Resource subject, String iriString) {
            // The label is validated even when lg:attributeName wins, so
            // conflicting labels cannot hide behind the preferred field.
            String label = singleLiteral(
                subject, RDFS.LABEL, "rdfs:label of " + iriString);
            if (extensionNamespace != null) {
                String attributeName = singleLiteral(
                    subject,
                    extensionIri(RdfVocabulary.ATTRIBUTE_NAME),
                    "lg:attributeName of " + iriString
                );
                if (attributeName != null) {
                    return attributeName;
                }
            }
            if (label != null) {
                return label;
            }
            String decoded = RdfIriSupport.percentDecode(RdfIriSupport.localName(iriString));
            if (decoded.isBlank()) {
                throw new OntologyImportException(
                    "Cannot derive a name for relation attribute '" + iriString + "'"
                );
            }
            return decoded.strip();
        }

        // --------------------------------------------------------------
        // Inheritance and abstraction
        // --------------------------------------------------------------

        private void importInheritance() {
            Map<String, List<String>> graphByChildIri = new TreeMap<>();
            for (String iriString : classIris) {
                IRI subject = VALUE_FACTORY.createIRI(iriString);
                List<String> parentIris = new ArrayList<>();
                for (Value value : objects(subject, RDFS.SUBCLASSOF)) {
                    if (!(value instanceof IRI parent)) {
                        warnings.add(
                            "rdfs:subClassOf of class '" + iriString
                                + "' is not an IRI; parent ignored."
                        );
                        continue;
                    }
                    if (parent.stringValue().equals(iriString)) {
                        warnings.add(
                            "Class '" + iriString
                                + "' declares itself as a parent type; edge ignored."
                        );
                        continue;
                    }
                    if (!classLabelByIri.containsKey(parent.stringValue())) {
                        warnings.add(
                            "rdfs:subClassOf of class '" + iriString
                                + "' references undeclared parent '" + parent.stringValue()
                                + "'; parent ignored."
                        );
                        continue;
                    }
                    if (!parentIris.contains(parent.stringValue())) {
                        parentIris.add(parent.stringValue());
                    }
                }
                parentIris.sort(Comparator.naturalOrder());
                graphByChildIri.put(iriString, parentIris);

                String abstractLexical = extensionNamespace == null
                    ? null
                    : singleLiteral(
                        subject,
                        extensionIri(RdfVocabulary.ABSTRACT),
                        "lg:abstract of " + iriString
                    );
                if (abstractLexical != null) {
                    Boolean abstractValue = parseBoolean(
                        abstractLexical, "lg:abstract of " + iriString
                    );
                    if (abstractValue != null) {
                        abstractByClassIri.put(iriString, abstractValue);
                    }
                }
            }

            for (String iriString : graphByChildIri.keySet()) {
                detectInheritanceCycle(
                    graphByChildIri, iriString, new LinkedHashSet<>(), new HashSet<>()
                );
            }

            for (Map.Entry<String, List<String>> entry : graphByChildIri.entrySet()) {
                List<String> parentLabels = new ArrayList<>();
                for (String parentIri : entry.getValue()) {
                    parentLabels.add(classLabelByIri.get(parentIri));
                }
                parentLabels.sort(Comparator.comparing(Identity::identityId));
                if (!parentLabels.isEmpty()) {
                    parentsByClassIri.put(entry.getKey(), List.copyOf(parentLabels));
                }
            }
        }

        private void detectInheritanceCycle(
            Map<String, List<String>> graph,
            String node,
            LinkedHashSet<String> stack,
            Set<String> done
        ) {
            if (done.contains(node) || !stack.add(node)) {
                return;
            }
            List<String> parents = graph.get(node);
            if (parents != null) {
                java.util.Iterator<String> iterator = parents.iterator();
                while (iterator.hasNext()) {
                    String parent = iterator.next();
                    if (stack.contains(parent)) {
                        iterator.remove();
                        warnings.add(
                            "Inheritance cycle detected via rdfs:subClassOf: '"
                                + parent + "' -> '" + node + "'; edge ignored."
                        );
                    } else {
                        detectInheritanceCycle(graph, parent, stack, done);
                    }
                }
            }
            stack.remove(node);
            done.add(node);
        }

        // --------------------------------------------------------------
        // Relation contracts
        // --------------------------------------------------------------

        private void importContracts() {
            for (String iriString : objectPropertyIris) {
                IRI subject = VALUE_FACTORY.createIRI(iriString);

                Directionality directionality = null;
                String directionalityLexical = extensionNamespace == null
                    ? null
                    : singleLiteral(
                        subject,
                        extensionIri(RdfVocabulary.DIRECTIONALITY),
                        "lg:directionality of " + iriString
                    );
                if (directionalityLexical != null) {
                    directionality = enumValue(
                        Directionality.class,
                        directionalityLexical,
                        "lg:directionality of " + iriString
                    );
                }
                if (model.contains(subject, RDF.TYPE, OWL.SYMMETRICPROPERTY)) {
                    if (directionality != null && directionality != Directionality.SYMMETRIC) {
                        throw new OntologyImportException(
                            "Relation '" + iriString + "' declares owl:SymmetricProperty but "
                                + "lg:directionality '" + directionality + "'"
                        );
                    }
                    directionality = Directionality.SYMMETRIC;
                }

                List<String> domainTypes = extensionClassLabels(
                    subject,
                    RdfVocabulary.DOMAIN_TYPE,
                    "lg:domainType of " + iriString
                );
                List<String> rangeTypes = extensionClassLabels(
                    subject,
                    RdfVocabulary.RANGE_TYPE,
                    "lg:rangeType of " + iriString
                );
                List<OntologyRoleConstraint> roles = importRoles(subject, iriString);
                OntologyCardinality cardinality = importCardinality(subject, iriString);
                TemporalProfile temporalProfile = importTemporalProfile(subject, iriString);
                String conflictPolicyLexical = extensionNamespace == null
                    ? null
                    : singleLiteral(
                        subject,
                        extensionIri(RdfVocabulary.CONFLICT_POLICY),
                        "lg:conflictPolicy of " + iriString
                    );
                OntologyConflictPolicy conflictPolicy = conflictPolicyLexical == null
                    ? null
                    : enumValue(
                        OntologyConflictPolicy.class,
                        conflictPolicyLexical,
                        "lg:conflictPolicy of " + iriString
                    );

                boolean hasContract = directionality != null
                    || !roles.isEmpty()
                    || !domainTypes.isEmpty()
                    || !rangeTypes.isEmpty()
                    || cardinality != null
                    || temporalProfile != null
                    || conflictPolicy != null;
                if (!hasContract) {
                    continue;
                }

                contractsByRelationIri.put(iriString, new OntologyRelationContract(
                    directionality == null ? Directionality.UNDIRECTED : directionality,
                    roles.isEmpty() ? null : roles,
                    domainTypes,
                    rangeTypes,
                    cardinality,
                    temporalProfile,
                    conflictPolicy == null ? OntologyConflictPolicy.NONE : conflictPolicy
                ));
            }
        }

        private List<String> extensionClassLabels(
            Resource subject,
            String localName,
            String field
        ) {
            if (extensionNamespace == null) {
                return List.of();
            }
            List<Value> values = objects(subject, extensionIri(localName));
            if (values.isEmpty()) {
                return List.of();
            }
            Set<String> labels = new TreeSet<>();
            for (Value value : values) {
                if (!(value instanceof IRI iri)) {
                    warnings.add(field + " must be an IRI; value ignored.");
                    continue;
                }
                String label = classLabelByIri.get(iri.stringValue());
                if (label == null) {
                    warnings.add(
                        field + " references undeclared class '" + iri.stringValue()
                            + "'; value ignored."
                    );
                    continue;
                }
                labels.add(label);
            }
            return List.copyOf(labels);
        }

        private List<OntologyRoleConstraint> importRoles(Resource subject, String iriString) {
            if (extensionNamespace == null) {
                return List.of();
            }
            List<OntologyRoleConstraint> roles = new ArrayList<>();
            Set<String> seen = new TreeSet<>();
            for (Value value : objects(subject, extensionIri(RdfVocabulary.ROLE))) {
                if (!(value instanceof Resource node)) {
                    warnings.add("lg:role of '" + iriString + "' is not a resource; skipped.");
                    continue;
                }
                String roleName = singleLiteral(
                    node,
                    extensionIri(RdfVocabulary.ROLE_NAME),
                    "lg:roleName of relation '" + iriString + "'"
                );
                if (roleName == null) {
                    warnings.add(
                        "lg:role node of '" + iriString + "' has no lg:roleName; skipped."
                    );
                    continue;
                }
                String normalizedRole = roleName.strip().toUpperCase(Locale.ROOT);
                if (!seen.add(normalizedRole)) {
                    throw new OntologyImportException(
                        "Relation '" + iriString + "' declares duplicate role '"
                            + normalizedRole + "'"
                    );
                }
                int minCount = intField(
                    node,
                    extensionIri(RdfVocabulary.MIN_COUNT),
                    0,
                    "lg:minCount of role '" + normalizedRole + "'"
                );
                int maxCount = intField(
                    node,
                    extensionIri(RdfVocabulary.MAX_COUNT),
                    -1,
                    "lg:maxCount of role '" + normalizedRole + "'"
                );
                List<String> allowedTypes = extensionClassLabels(
                    node,
                    RdfVocabulary.ALLOWED_TYPE,
                    "lg:allowedType of role '" + normalizedRole + "'"
                );
                roles.add(new OntologyRoleConstraint(
                    normalizedRole, allowedTypes, minCount, maxCount
                ));
            }
            roles.sort(Comparator.comparing(OntologyRoleConstraint::role));
            return List.copyOf(roles);
        }

        private OntologyCardinality importCardinality(Resource subject, String iriString) {
            if (extensionNamespace == null) {
                return null;
            }
            List<Value> values = objects(subject, extensionIri(RdfVocabulary.CARDINALITY));
            if (values.isEmpty()) {
                return null;
            }
            Value value = uniqueResource(values, "lg:cardinality of '" + iriString + "'");
            if (!(value instanceof Resource node)) {
                return null;
            }
            Set<String> keyRoles = new TreeSet<>();
            List<Value> keyRoleValues = objects(node, extensionIri(RdfVocabulary.KEY_ROLE));
            if (!keyRoleValues.isEmpty()) {
                for (String keyRole : literalValues(
                    keyRoleValues, "lg:keyRole of relation '" + iriString + "'")) {
                    if (!keyRole.isBlank()) {
                        keyRoles.add(keyRole.strip().toUpperCase(Locale.ROOT));
                    }
                }
            }
            int maxCount = intField(
                node,
                extensionIri(RdfVocabulary.MAX_COUNT),
                1,
                "lg:maxCount of lg:cardinality for '" + iriString + "'"
            );
            boolean perTimePoint = booleanField(
                node,
                extensionIri(RdfVocabulary.PER_TIME_POINT),
                false,
                "lg:perTimePoint of lg:cardinality for '" + iriString + "'"
            );
            return new OntologyCardinality(keyRoles, maxCount, perTimePoint);
        }

        private TemporalProfile importTemporalProfile(Resource subject, String iriString) {
            if (extensionNamespace == null) {
                return null;
            }
            List<Value> values = objects(subject, extensionIri(RdfVocabulary.TEMPORAL_PROFILE));
            if (values.isEmpty()) {
                return null;
            }
            Value value = uniqueResource(
                values, "lg:temporalProfile of '" + iriString + "'"
            );
            if (!(value instanceof Resource node)) {
                return null;
            }
            String kindLexical = singleLiteral(
                node,
                extensionIri(RdfVocabulary.KIND),
                "lg:kind of lg:temporalProfile for '" + iriString + "'"
            );
            if (kindLexical == null) {
                warnings.add(
                    "lg:temporalProfile of '" + iriString
                        + "' has no lg:kind; profile ignored."
                );
                return null;
            }
            TemporalProfileKind kind = enumValue(
                TemporalProfileKind.class,
                kindLexical,
                "lg:kind of lg:temporalProfile for '" + iriString + "'"
            );
            String validityLexical = singleLiteral(
                node,
                extensionIri(RdfVocabulary.VALIDITY),
                "lg:validity of lg:temporalProfile for '" + iriString + "'"
            );
            ValidityRequirement validity = validityLexical == null
                ? ValidityRequirement.OPTIONAL
                : enumValue(
                    ValidityRequirement.class,
                    validityLexical,
                    "lg:validity of lg:temporalProfile for '" + iriString + "'"
                );
            String precisionLexical = singleLiteral(
                node,
                extensionIri(RdfVocabulary.DEFAULT_PRECISION),
                "lg:defaultPrecision of lg:temporalProfile for '" + iriString + "'"
            );
            TimePrecision precision = precisionLexical == null
                ? TimePrecision.UNKNOWN
                : enumValue(
                    TimePrecision.class,
                    precisionLexical,
                    "lg:defaultPrecision of lg:temporalProfile for '" + iriString + "'"
                );
            String validitySourceLexical = singleLiteral(
                node,
                extensionIri(RdfVocabulary.VALIDITY_SOURCE),
                "lg:validitySource of lg:temporalProfile for '" + iriString + "'"
            );
            ValiditySource validitySource = validitySourceLexical == null
                ? ValiditySource.ASSERTION_ONLY
                : enumValue(
                    ValiditySource.class,
                    validitySourceLexical,
                    "lg:validitySource of lg:temporalProfile for '" + iriString + "'"
                );
            boolean openEndedAllowed = booleanField(
                node,
                extensionIri(RdfVocabulary.OPEN_ENDED_ALLOWED),
                false,
                "lg:openEndedAllowed of lg:temporalProfile for '" + iriString + "'"
            );
            boolean unknownAllowed = booleanField(
                node,
                extensionIri(RdfVocabulary.UNKNOWN_ALLOWED),
                false,
                "lg:unknownAllowed of lg:temporalProfile for '" + iriString + "'"
            );
            Set<DocumentType> documentTypes = new TreeSet<>();
            for (Value documentTypeValue : objects(
                node, extensionIri(RdfVocabulary.DOCUMENT_TYPE))) {
                if (!(documentTypeValue instanceof Literal literal)) {
                    warnings.add(
                        "lg:documentType of lg:temporalProfile for '" + iriString
                            + "' is not a literal; value ignored."
                    );
                    continue;
                }
                documentTypes.add(enumValue(
                    DocumentType.class,
                    literal.getLabel(),
                    "lg:documentType of lg:temporalProfile for '" + iriString + "'"
                ));
            }
            try {
                return new TemporalProfile(
                    kind,
                    validity,
                    precision,
                    openEndedAllowed,
                    unknownAllowed,
                    validitySource,
                    documentTypes
                );
            } catch (TemporalValidationException e) {
                throw new OntologyImportException(
                    "Invalid temporal profile for relation '" + iriString + "': "
                        + e.getMessage(), e
                );
            }
        }

        private <E extends Enum<E>> E enumValue(
            Class<E> enumType,
            String lexical,
            String field
        ) {
            String normalized = lexical == null ? "" : lexical.strip().toUpperCase(Locale.ROOT);
            try {
                return Enum.valueOf(enumType, normalized);
            } catch (IllegalArgumentException e) {
                throw new OntologyImportException(
                    field + " has unsupported value '" + lexical + "'", e
                );
            }
        }

        private int intField(Resource subject, IRI predicate, int defaultValue, String field) {
            String lexical = singleLiteral(subject, predicate, field);
            if (lexical == null) {
                return defaultValue;
            }
            try {
                return Integer.parseInt(lexical.strip());
            } catch (NumberFormatException e) {
                throw new OntologyImportException(
                    field + " is not an integer: '" + lexical + "'", e
                );
            }
        }

        private boolean booleanField(
            Resource subject,
            IRI predicate,
            boolean defaultValue,
            String field
        ) {
            String lexical = singleLiteral(subject, predicate, field);
            if (lexical == null) {
                return defaultValue;
            }
            Boolean parsed = parseBoolean(lexical, field);
            if (parsed == null) {
                throw new OntologyImportException(
                    field + " is not a boolean: '" + lexical + "'"
                );
            }
            return parsed;
        }

        private Boolean parseBoolean(String lexical, String field) {
            String normalized = lexical.strip().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "true", "1" -> Boolean.TRUE;
                case "false", "0" -> Boolean.FALSE;
                default -> {
                    warnings.add(field + " has unsupported boolean value '" + lexical + "'; ignored.");
                    yield null;
                }
            };
        }

        private Value uniqueResource(List<Value> values, String field) {
            if (values.size() > 1) {
                throw new OntologyImportException(field + " must have exactly one value");
            }
            Value value = values.get(0);
            if (!(value instanceof Resource)) {
                throw new OntologyImportException(field + " must be a resource");
            }
            return value;
        }

        // --------------------------------------------------------------
        // SHACL shapes
        // --------------------------------------------------------------

        private void readShaclShapes() {
            record ShapeRead(Resource shape, String sourceLabel) {
            }
            Set<Resource> nodeShapes = new LinkedHashSet<>();
            for (Statement statement : model.filter(null, RDF.TYPE, shacl("NodeShape"))) {
                nodeShapes.add(statement.getSubject());
            }
            // sh:targetClass makes a shape a node shape even without an explicit rdf:type,
            // unless it also has sh:path, in which case it is a property shape with an
            // implicit class target.
            for (Statement statement : model.filter(null, shacl("targetClass"), null)) {
                if (objects(statement.getSubject(), shacl("path")).isEmpty()) {
                    nodeShapes.add(statement.getSubject());
                }
            }
            Set<ShapeRead> pendingReads = new LinkedHashSet<>();
            Set<Resource> referencedPropertyShapes = new LinkedHashSet<>();
            for (Resource nodeShape : nodeShapes) {
                List<Value> targets = objects(nodeShape, shacl("targetClass"));
                List<String> sourceLabels = new ArrayList<>();
                Set<String> unknownTargets = new TreeSet<>();
                for (Value target : targets) {
                    if (target instanceof IRI iri
                        && classLabelByIri.containsKey(iri.stringValue())) {
                        sourceLabels.add(classLabelByIri.get(iri.stringValue()));
                    } else {
                        unknownTargets.add(target.stringValue());
                    }
                }
                if (targets.isEmpty()) {
                    recordUnsupported("SHACL NodeShape without sh:targetClass");
                } else if (!unknownTargets.isEmpty()) {
                    recordUnsupported(
                        "SHACL NodeShape targeting a class that is not an imported "
                            + "owl:Class: " + String.join(", ", unknownTargets)
                    );
                }
                if (sourceLabels.isEmpty()) {
                    continue;
                }
                // Every target is its own constraint context: a shape that targets both
                // Person and Org produces both relation patterns instead of only the first.
                for (Value propertyValue : objects(nodeShape, shacl("property"))) {
                    if (!(propertyValue instanceof Resource propertyShape)) {
                        recordUnsupported("SHACL sh:property value that is not a shape node");
                        continue;
                    }
                    referencedPropertyShapes.add(propertyShape);
                    for (String sourceLabel : sourceLabels) {
                        pendingReads.add(new ShapeRead(propertyShape, sourceLabel));
                    }
                }
                reportNodeShapeConstraints(nodeShape);
                if (!objects(nodeShape, shacl("or")).isEmpty()
                    || !objects(nodeShape, shacl("and")).isEmpty()
                    || !objects(nodeShape, shacl("not")).isEmpty()
                    || !objects(nodeShape, shacl("xone")).isEmpty()) {
                    recordUnsupported("SHACL logical constraint on a NodeShape");
                }
            }
            // A shape with both sh:path and sh:targetClass constrains every target context,
            // even when a NodeShape already references it; the reference does not replace
            // the shape's own targets.
            for (Statement statement : model.filter(null, shacl("path"), null)) {
                Resource shape = statement.getSubject();
                List<Value> targets = objects(shape, shacl("targetClass"));
                if (targets.isEmpty()) {
                    continue;
                }
                boolean knownTarget = false;
                for (Value target : targets) {
                    if (target instanceof IRI iri
                        && classLabelByIri.containsKey(iri.stringValue())) {
                        pendingReads.add(
                            new ShapeRead(shape, classLabelByIri.get(iri.stringValue()))
                        );
                        knownTarget = true;
                    }
                }
                if (!knownTarget) {
                    recordUnsupported(
                        "SHACL PropertyShape targeting a class that is not an imported owl:Class"
                    );
                }
            }
            for (ShapeRead read : pendingReads) {
                readPropertyShape(read.shape(), read.sourceLabel());
            }
            for (Statement statement : model.filter(null, RDF.TYPE, shacl("PropertyShape"))) {
                Resource shape = statement.getSubject();
                if (!referencedPropertyShapes.contains(shape)
                    && objects(shape, shacl("targetClass")).isEmpty()) {
                    recordUnsupported(
                        "standalone SHACL PropertyShape not referenced by any NodeShape"
                    );
                }
            }
        }

        private void reportNodeShapeConstraints(Resource nodeShape) {
            for (String constraint : List.of(
                "closed", "ignoredProperties", "nodeKind", "class", "datatype",
                "hasValue", "minCount", "maxCount", "pattern", "in", "minInclusive",
                "maxInclusive", "uniqueLang", "languageIn", "minLength", "maxLength",
                "equals", "disjoint", "node")) {
                if (!objects(nodeShape, shacl(constraint)).isEmpty()) {
                    recordUnsupported("SHACL sh:" + constraint + " on a NodeShape");
                }
            }
        }

        private void readPropertyShape(Resource shape, String sourceLabel) {
            List<Value> pathValues = objects(shape, shacl("path"));
            if (pathValues.size() != 1 || !(pathValues.get(0) instanceof IRI path)) {
                recordUnsupported("SHACL PropertyShape without a single IRI sh:path");
                return;
            }
            String pathIri = path.stringValue();
            boolean objectPath = objectPropertyIris.contains(pathIri);
            boolean datatypePath = datatypePropertyIris.contains(pathIri)
                || relationAttributeIris.contains(pathIri);
            if (!objectPath && !datatypePath) {
                recordUnsupported(
                    "SHACL PropertyShape whose sh:path is not an imported property"
                );
                return;
            }

            for (Value datatypeValue : objects(shape, shacl("datatype"))) {
                if (!(datatypeValue instanceof IRI datatypeIri)) {
                    recordUnsupported("SHACL sh:datatype that is not an IRI");
                    continue;
                }
                Optional<OntologyPropertyType> mapped =
                    RdfFormatValue.fromXsdDatatype(datatypeIri.stringValue());
                if (mapped.isEmpty()) {
                    recordUnsupported("SHACL sh:datatype with an unsupported XSD datatype");
                    continue;
                }
                if (!datatypePath) {
                    recordUnsupported("SHACL sh:datatype on an object property path");
                    continue;
                }
                OntologyPropertyType previous = shaclDatatypesByPropertyIri.putIfAbsent(
                    pathIri, mapped.get()
                );
                if (previous != null && previous != mapped.get()) {
                    throw new OntologyImportException(
                        "SHACL sh:datatype conflicts with another declaration for property '"
                            + pathIri + "'"
                    );
                }
                shaclDatatypeIrisByPropertyIri
                    .computeIfAbsent(pathIri, key -> new TreeSet<>())
                    .add(datatypeIri.stringValue());
            }

            for (Value classValue : objects(shape, shacl("class"))) {
                if (!objectPath || sourceLabel == null) {
                    recordUnsupported("SHACL sh:class on a datatype property path");
                    continue;
                }
                if (!(classValue instanceof IRI classIri)
                    || !classLabelByIri.containsKey(classIri.stringValue())) {
                    recordUnsupported("SHACL sh:class referencing an undeclared class");
                    continue;
                }
                OntologyPattern pattern = new OntologyPattern(
                    sourceLabel, classLabelByIri.get(classIri.stringValue())
                );
                shaclPatternsByRelationIri
                    .computeIfAbsent(pathIri, key -> new ArrayList<>())
                    .add(pattern);
            }

            for (Value nodeKind : objects(shape, shacl("nodeKind"))) {
                if (!(nodeKind instanceof IRI kindIri)) {
                    recordUnsupported("SHACL sh:nodeKind that is not an IRI");
                    continue;
                }
                String lexical = kindIri.stringValue();
                boolean supported = (objectPath && lexical.equals(shacl("IRI").stringValue()))
                    || (datatypePath && lexical.equals(shacl("Literal").stringValue()));
                if (!supported) {
                    recordUnsupported("SHACL sh:nodeKind value");
                }
            }

            readValueConstraints(shape, pathIri, datatypePath);

            for (String constraint : List.of(
                "lessThan", "lessThanOrEquals", "hasValue", "qualifiedValueShape",
                "qualifiedMinCount", "qualifiedMaxCount", "uniqueLang", "minLength",
                "maxLength", "languageIn", "equals", "disjoint", "closed",
                "ignoredProperties", "node", "or", "and", "not", "xone")) {
                if (!objects(shape, shacl(constraint)).isEmpty()) {
                    recordUnsupported("SHACL sh:" + constraint + " constraint");
                }
            }
        }

        private void readValueConstraints(Resource shape, String pathIri, boolean datatypePath) {
            if (!objects(shape, shacl("flags")).isEmpty()) {
                throw new OntologyImportException(
                    "SHACL sh:flags for '" + pathIri + "' cannot be represented: "
                        + "property constraint patterns carry no regex flags"
                );
            }
            List<String> mapped = List.of(
                "minCount", "maxCount", "pattern", "in", "minInclusive", "maxInclusive");
            boolean present = false;
            for (String name : mapped) {
                if (!objects(shape, shacl(name)).isEmpty()) {
                    present = true;
                    break;
                }
            }
            if (!present) {
                return;
            }
            if (!datatypePath) {
                for (String name : mapped) {
                    List<Value> values = objects(shape, shacl(name));
                    if (values.isEmpty()
                        || (name.equals("minCount") && isZeroCount(values))
                        || (name.equals("maxCount") && isUnboundedCount(values))) {
                        continue;
                    }
                    recordUnsupported("SHACL sh:" + name + " constraint");
                }
                return;
            }

            Integer minCount = integerConstraint(shape, "minCount");
            if (minCount != null && minCount < 0) {
                throw new OntologyImportException(
                    "SHACL sh:minCount for '" + pathIri + "' must not be negative: " + minCount
                );
            }
            Integer maxCount = integerConstraint(shape, "maxCount");
            List<String> patterns = patternConstraints(shape, pathIri);
            List<String> enumValues = enumConstraint(shape, pathIri);
            boolean unsatisfiable = enumValues != null && enumValues.isEmpty();
            if (unsatisfiable) {
                // sh:in () admits no value at all; there is no member list to store.
                enumValues = null;
            }
            Object minInclusive = rangeConstraint(shape, "minInclusive");
            Object maxInclusive = rangeConstraint(shape, "maxInclusive");

            boolean required = minCount != null && minCount >= 1;
            Integer effectiveMin = required && minCount > 1 ? minCount : null;
            Integer effectiveMax = maxCount;
            if (maxCount != null && maxCount < 0) {
                effectiveMax = -1;
            }
            if (maxCount != null && maxCount == 0) {
                // "no value allowed" has no representation in PropertyConstraints; importing it
                // as unconstrained would silently accept values the source forbids.
                throw new OntologyImportException(
                    "SHACL sh:maxCount 0 for '" + pathIri + "' cannot be represented"
                );
            }
            BigDecimal minValue = minInclusive instanceof BigDecimal value ? value : null;
            BigDecimal maxValue = maxInclusive instanceof BigDecimal value ? value : null;
            LocalDate minDate = minInclusive instanceof LocalDate value ? value : null;
            LocalDate maxDate = maxInclusive instanceof LocalDate value ? value : null;

            PropertyConstraints constraints = new PropertyConstraints(
                required,
                effectiveMin,
                effectiveMax,
                false,
                enumValues,
                patterns.isEmpty() ? null : patterns.get(0),
                minValue,
                maxValue,
                minDate,
                maxDate,
                null,
                patterns.size() <= 1 ? null : List.copyOf(patterns.subList(1, patterns.size())),
                unsatisfiable
            );
            if (constraints.isEmpty()) {
                return;
            }
            // Merging needs the property type (numeric enums compare by value, strings by
            // exact text), which is only known once the property declaration is built.
            shaclConstraintsByPropertyIri
                .computeIfAbsent(pathIri, key -> new ArrayList<>())
                .add(constraints);
        }

        private List<String> patternConstraints(Resource shape, String pathIri) {
            List<Value> values = objects(shape, shacl("pattern"));
            if (values.isEmpty()) {
                return List.of();
            }
            List<String> patterns = new ArrayList<>(values.size());
            for (Value value : values) {
                if (!(value instanceof Literal literal)) {
                    throw new OntologyImportException(
                        "SHACL sh:pattern for '" + pathIri + "' must be a literal"
                    );
                }
                String pattern = toJavaFullMatch(literal.getLabel());
                requireValidRegex(pattern, pathIri);
                patterns.add(pattern);
            }
            return List.copyOf(patterns);
        }

        /**
         * SHACL {@code sh:pattern} is SPARQL REGEX and searches anywhere in the lexical
         * form, while constraint execution uses {@link java.util.regex.Matcher#matches()}.
         * The wrapper makes a match anywhere satisfy the full-match call, and keeps DOTALL
         * scoped to the wrapper so the source pattern's {@code .} still refuses line breaks.
         *
         * <p>The source is translated to Java semantics first: XPath {@code $} anchors at the
         * absolute end of the string, while Java {@code $} also matches before a trailing line
         * terminator (which the wrapper suffix would then consume), and the XML Schema
         * shorthand classes differ from Java's ASCII-oriented ones. Keeping the raw XPath text
         * would widen or narrow the constraint.
         */
        private static String toJavaFullMatch(String pattern) {
            return "(?s:.*)(?:" + translateXPathPattern(pattern) + ")(?s:.*)";
        }

        private static String translateXPathPattern(String pattern) {
            StringBuilder translated = new StringBuilder(pattern.length() + 8);
            boolean inClass = false;
            for (int index = 0; index < pattern.length(); index++) {
                char current = pattern.charAt(index);
                if (current == '\\' && index + 1 < pattern.length()) {
                    char escaped = pattern.charAt(++index);
                    if (escaped == 'Q') {
                        throw new OntologyImportException(
                            "SHACL sh:pattern uses Java \\Q...\\E quoting, which is not "
                                + "XPath regex: " + pattern);
                    }
                    switch (escaped) {
                        case 'd' -> translated.append("\\p{Nd}");
                        case 'D' -> translated.append("\\P{Nd}");
                        case 's' -> translated.append(inClass ? " \\t\\n\\r" : "[ \\t\\n\\r]");
                        case 'S' -> translated.append("[^ \\t\\n\\r]");
                        case 'w' -> translated.append("[^\\p{P}\\p{Z}\\p{C}]");
                        case 'W' -> translated.append("[\\p{P}\\p{Z}\\p{C}]");
                        default -> translated.append('\\').append(escaped);
                    }
                    continue;
                }
                if (inClass) {
                    if (current == '[') {
                        throw new OntologyImportException(
                            "SHACL sh:pattern uses a nested character class, which is not "
                                + "XPath regex: " + pattern);
                    }
                    if (current == ']') {
                        inClass = false;
                    }
                    translated.append(current);
                    continue;
                }
                switch (current) {
                    case '[' -> {
                        inClass = true;
                        translated.append(current);
                    }
                    case '$' -> translated.append("\\z");
                    default -> translated.append(current);
                }
            }
            return translated.toString();
        }

        private Integer integerConstraint(Resource shape, String name) {
            List<Value> values = objects(shape, shacl(name));
            if (values.isEmpty()) {
                return null;
            }
            if (values.size() > 1) {
                throw new OntologyImportException(
                    "SHACL sh:" + name + " must have exactly one value"
                );
            }
            if (!(values.get(0) instanceof Literal literal)) {
                throw new OntologyImportException(
                    "SHACL sh:" + name + " value must be a literal"
                );
            }
            try {
                int parsed = Integer.parseInt(literal.getLabel().strip());
                if (parsed < -1) {
                    throw new OntologyImportException(
                        "SHACL sh:" + name + " value below -1 is invalid: " + parsed
                    );
                }
                return parsed;
            } catch (NumberFormatException exception) {
                throw new OntologyImportException(
                    "SHACL sh:" + name + " value is not an integer: " + literal.getLabel(),
                    exception
                );
            }
        }

        /**
         * The imported pattern is executed with Java full-match semantics, so a
         * pattern Java cannot compile would otherwise become a broken constraint.
         */
        private static void requireValidRegex(String pattern, String pathIri) {
            if (pattern == null) {
                return;
            }
            try {
                Pattern.compile(pattern);
            } catch (PatternSyntaxException exception) {
                throw new OntologyImportException(
                    "SHACL sh:pattern for '" + pathIri + "' is not a valid regular expression: "
                        + pattern,
                    exception
                );
            }
        }

        /**
         * Reads {@code sh:in}. Returns {@code null} when the constraint is absent and an
         * empty list for {@code sh:in ()}, which admits no value (the caller turns that
         * into the explicit unsatisfiable state). Members are stored as their exact
         * lexical text; language-tagged members and members whose datatype contradicts
         * the declared datatype cannot be represented and are rejected instead of being
         * silently coerced.
         */
        private List<String> enumConstraint(Resource shape, String pathIri) {
            List<Value> values = objects(shape, shacl("in"));
            if (values.isEmpty()) {
                return null;
            }
            if (values.size() > 1) {
                throw new OntologyImportException(
                    "SHACL sh:in must have exactly one list value"
                );
            }
            RdfListWalker.ReadResult read = listWalker.read(values.get(0), "SHACL sh:in list");
            if (!read.complete()) {
                throw new OntologyImportException(
                    "SHACL sh:in list is incomplete or cyclic"
                );
            }
            OntologyPropertyType declared = shaclDatatypesByPropertyIri.get(pathIri);
            String declaredDatatype = declaredDatatypeIri(shape, pathIri);
            String memberDatatype = null;
            List<String> members = new ArrayList<>(read.values().size());
            for (Value member : read.values()) {
                if (!(member instanceof Literal literal)) {
                    throw new OntologyImportException(
                        "SHACL sh:in member must be a literal: " + member
                    );
                }
                if (literal.getLanguage().isPresent()) {
                    throw new OntologyImportException(
                        "SHACL sh:in member for '" + pathIri
                            + "' is language-tagged and cannot be represented: " + member
                    );
                }
                OntologyPropertyType current = enumMemberType(literal, pathIri);
                String currentDatatype = literal.getDatatype() == null
                    ? RdfVocabulary.XSD_NS + "string"
                    : literal.getDatatype().stringValue();
                // SHACL matches RDF terms exactly: collapsing xsd:decimal and xsd:double to a
                // Java number would import a shape whose terms no value can ever satisfy.
                if (declaredDatatype != null && !declaredDatatype.equals(currentDatatype)) {
                    throw new OntologyImportException(
                        "SHACL sh:in member for '" + pathIri + "' has datatype "
                            + currentDatatype + " but the shape declares " + declaredDatatype
                            + ": " + member
                    );
                }
                if (memberDatatype == null) {
                    memberDatatype = currentDatatype;
                } else if (!memberDatatype.equals(currentDatatype)) {
                    throw new OntologyImportException(
                        "SHACL sh:in members for '" + pathIri
                            + "' declare different datatypes: " + memberDatatype
                            + " and " + currentDatatype
                    );
                }
                if (declared != null && declared != current) {
                    throw new OntologyImportException(
                        "SHACL sh:in member for '" + pathIri + "' does not match the "
                            + "declared datatype: " + member
                    );
                }
                members.add(literal.getLabel());
            }
            shaclEnumChecksByPropertyIri
                .computeIfAbsent(pathIri, key -> new ArrayList<>())
                .add(new EnumDatatypeCheck(memberDatatype));
            return List.copyOf(members);
        }

        /** The datatype the same property shape declares, so enum members compare RDF terms. */
        private String declaredDatatypeIri(Resource shape, String pathIri) {
            List<Value> values = objects(shape, shacl("datatype"));
            if (values.isEmpty()) {
                return null;
            }
            if (values.size() > 1) {
                throw new OntologyImportException(
                    "SHACL sh:datatype for '" + pathIri + "' must have exactly one value"
                );
            }
            if (!(values.get(0) instanceof IRI datatype)) {
                throw new OntologyImportException(
                    "SHACL sh:datatype for '" + pathIri + "' must be an IRI"
                );
            }
            return datatype.stringValue();
        }

        private OntologyPropertyType enumMemberType(Literal literal, String pathIri) {
            IRI datatype = literal.getDatatype();
            if (datatype == null) {
                return OntologyPropertyType.STRING;
            }
            Optional<OntologyPropertyType> mapped =
                RdfFormatValue.fromXsdDatatype(datatype.stringValue());
            if (mapped.isEmpty()) {
                throw new OntologyImportException(
                    "SHACL sh:in member for '" + pathIri
                        + "' has an unsupported datatype: " + literal
                );
            }
            return mapped.get();
        }

        private Object rangeConstraint(Resource shape, String name) {
            List<Value> values = objects(shape, shacl(name));
            if (values.isEmpty()) {
                return null;
            }
            if (values.size() > 1) {
                throw new OntologyImportException(
                    "SHACL sh:" + name + " must have exactly one value"
                );
            }
            if (!(values.get(0) instanceof Literal literal)) {
                throw new OntologyImportException(
                    "SHACL sh:" + name + " value must be a literal"
                );
            }
            IRI datatype = literal.getDatatype();
            boolean date = datatype != null
                && RdfFormatValue.fromXsdDatatype(datatype.stringValue())
                    .filter(type -> type == OntologyPropertyType.DATE)
                    .isPresent();
            if (date) {
                try {
                    return LocalDate.parse(literal.getLabel().strip());
                } catch (DateTimeParseException exception) {
                    throw new OntologyImportException(
                        "SHACL sh:" + name + " value is not an xsd:date: "
                            + literal.getLabel(), exception
                    );
                }
            }
            try {
                return new BigDecimal(literal.getLabel().strip());
            } catch (NumberFormatException exception) {
                throw new OntologyImportException(
                    "SHACL sh:" + name + " value is not numeric: " + literal.getLabel(),
                    exception
                );
            }
        }

        private boolean isZeroCount(List<Value> values) {
            return values.stream().allMatch(value ->
                value instanceof Literal literal && "0".equals(literal.getLabel().strip()));
        }

        private boolean isUnboundedCount(List<Value> values) {
            return values.stream().allMatch(value ->
                value instanceof Literal literal && "-1".equals(literal.getLabel().strip()));
        }

        private IRI shacl(String localName) {
            return VALUE_FACTORY.createIRI(RdfVocabulary.SH_NS + localName);
        }

        // --------------------------------------------------------------
        // Unsupported constructs
        // --------------------------------------------------------------

        private void collectUnsupportedConstructs() {
            for (Statement statement : model) {
                IRI predicate = statement.getPredicate();
                String value = predicate.stringValue();

                if (predicate.equals(OWL.IMPORTS)) {
                    warnings.add(
                        "UNSUPPORTED_CONSTRUCT: owl:imports <"
                            + statement.getObject().stringValue() + "> is never followed."
                    );
                } else if (predicate.equals(OWL.INVERSEOF)) {
                    recordUnsupported("owl:inverseOf");
                } else if (predicate.equals(OWL.MINCARDINALITY)) {
                    recordUnsupported("OWL restriction owl:minCardinality");
                } else if (predicate.equals(OWL.MAXCARDINALITY)) {
                    recordUnsupported("OWL restriction owl:maxCardinality");
                } else if (predicate.equals(OWL.CARDINALITY)) {
                    recordUnsupported("OWL restriction owl:cardinality");
                } else if (predicate.equals(OWL.MINQUALIFIEDCARDINALITY)
                    || predicate.equals(OWL.MAXQUALIFIEDCARDINALITY)
                    || predicate.equals(OWL.QUALIFIEDCARDINALITY)) {
                    recordUnsupported("OWL qualified cardinality restriction");
                } else if (value.equals(RdfVocabulary.OWL_NS + "equivalentClass")
                    || value.equals(RdfVocabulary.OWL_NS + "disjointWith")
                    || value.equals(RdfVocabulary.OWL_NS + "complementOf")
                    || value.equals(RdfVocabulary.OWL_NS + "oneOf")) {
                    recordUnsupported("OWL class axiom " + RdfIriSupport.localName(value));
                } else if (predicate.equals(shacl("sparql"))) {
                    recordUnsupported("SHACL-SPARQL constraint");
                } else if (predicate.equals(shacl("node"))) {
                    if (!(statement.getObject() instanceof Resource shape)
                        || !model.contains(shape, RDF.TYPE, shacl("NodeShape"))) {
                        recordUnsupported("external SHACL sh:node shape reference");
                    }
                }
            }
            for (Statement statement : model.filter(null, RDF.TYPE, OWL.RESTRICTION)) {
                recordUnsupported("OWL restriction (owl:Restriction)");
            }
            for (Statement statement : model.filter(null, RDF.TYPE, shacl("SPARQLConstraint"))) {
                recordUnsupported("SHACL-SPARQL constraint");
            }
            if (!model.filter(null, shacl("qualifiedValueShape"), null).isEmpty()) {
                recordUnsupported("SHACL qualified value shape");
            }
        }

        private void recordUnsupported(String detail) {
            unsupportedConstructs.merge(detail, 1, Integer::sum);
        }

        private void flushUnsupportedConstructs() {
            for (Map.Entry<String, Integer> entry : unsupportedConstructs.entrySet()) {
                String count = entry.getValue() > 1
                    ? " (" + entry.getValue() + " occurrences)"
                    : "";
                warnings.add(
                    "UNSUPPORTED_CONSTRUCT: " + entry.getKey() + count
                        + "; not represented in the imported ontology."
                );
            }
        }

        // --------------------------------------------------------------
        // Shared property helpers
        // --------------------------------------------------------------

        private OntologyPropertyType resolvePropertyType(Resource subject, String iriString) {
            List<Value> ranges = objects(subject, RDFS.RANGE);
            Set<String> rangeIris = new TreeSet<>();
            boolean nonIriRange = false;
            for (Value value : ranges) {
                if (value instanceof IRI iri) {
                    rangeIris.add(iri.stringValue());
                } else {
                    nonIriRange = true;
                }
            }
            if (rangeIris.size() > 1) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has conflicting rdfs:range values: " + rangeIris
                );
            }

            OntologyPropertyType rangeType = null;
            if (!rangeIris.isEmpty()) {
                String range = rangeIris.iterator().next();
                Optional<OntologyPropertyType> mapped = RdfFormatValue.fromXsdDatatype(range);
                if (mapped.isEmpty()) {
                    warnings.add(
                        "Property '" + iriString + "' has unsupported rdfs:range '" + range
                            + "'; the declaration does not constrain the imported type."
                    );
                } else {
                    rangeType = mapped.get();
                    rangeDatatypeIrisByPropertyIri.put(iriString, range);
                }
            }

            // Every type source is parsed and cross-checked: silent precedence would
            // hide a contradiction such as rdfs:range xsd:string + sh:datatype xsd:integer.
            OntologyPropertyType resolved = rangeType;
            String resolvedBy = rangeType == null ? null : "rdfs:range";
            OntologyPropertyType extensionType = extensionPropertyType(subject, iriString);
            if (extensionType != null) {
                resolved = reconcileType(resolved, resolvedBy, extensionType, "lg:valueType", iriString);
                resolvedBy = "lg:valueType";
            }
            OntologyPropertyType shaclType = shaclDatatypesByPropertyIri.get(iriString);
            if (shaclType != null) {
                resolved = reconcileType(resolved, resolvedBy, shaclType, "sh:datatype", iriString);
            }
            if (resolved != null) {
                return resolved;
            }
            if (nonIriRange) {
                warnings.add("Property '" + iriString + "' has a non-IRI rdfs:range; using STRING.");
            }
            return OntologyPropertyType.STRING;
        }

        private OntologyPropertyType reconcileType(
            OntologyPropertyType resolved,
            String resolvedBy,
            OntologyPropertyType candidate,
            String candidateBy,
            String iriString
        ) {
            if (resolved == null || resolved == candidate) {
                return candidate;
            }
            throw new OntologyImportException(
                "Property '" + iriString + "' declares conflicting types: "
                    + resolvedBy + " implies " + resolved
                    + " but " + candidateBy + " implies " + candidate
            );
        }

        private OntologyPropertyType extensionPropertyType(Resource subject, String iriString) {
            if (extensionNamespace == null) {
                return null;
            }
            List<Value> valueTypeValues = objects(subject, extensionIri(RdfVocabulary.VALUE_TYPE));
            if (valueTypeValues.isEmpty()) {
                return null;
            }
            Set<String> lexicalValues = literalValues(valueTypeValues, "lg:valueType of " + iriString);
            if (lexicalValues.size() > 1) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has conflicting lg:valueType values: " + lexicalValues
                );
            }
            String lexical = lexicalValues.iterator().next();
            if (lexical.isBlank()) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has a blank lg:valueType"
                );
            }
            Optional<OntologyPropertyType> parsed;
            try {
                parsed = RdfFormatValue.fromValueType(lexical);
            } catch (IllegalArgumentException e) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has an unsupported lg:valueType '"
                        + lexical + "'", e
                );
            }
            if (parsed.isEmpty()) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has an unsupported lg:valueType '"
                        + lexical + "'"
                );
            }
            return parsed.get();
        }

        private PropertyConstraints constraintsFor(
            Resource subject,
            String iriString,
            OntologyPropertyType type
        ) {
            validateEnumDatatypes(iriString);
            List<PropertyConstraints> shacl = shaclConstraintsByPropertyIri.get(iriString);
            if (shacl != null && type == OntologyPropertyType.STRING) {
                rejectPaddedStringEnums(shacl, iriString);
            }
            PropertyConstraints merged = extensionConstraints(subject, iriString, type);
            if (shacl != null) {
                for (PropertyConstraints constraints : shacl) {
                    PropertyConstraints effective = dropRedundantShaclPatterns(
                        constraints, merged == null ? List.of() : merged.patterns());
                    if (effective.isEmpty()) {
                        continue;
                    }
                    merged = PropertyConstraints.merge(merged, effective, type);
                }
            }
            return merged;
        }

        /**
         * The exporter writes every pattern twice: as the original Java pattern in the
         * {@code lg:pattern} extension and, for portable ones, as an anchored
         * {@code sh:pattern} that carries the same full-match meaning. Dropping the
         * SHACL copy removes the duplicate without changing which values pass.
         */
        private static PropertyConstraints dropRedundantShaclPatterns(
            PropertyConstraints constraints,
            List<String> extensionPatterns
        ) {
            if (constraints.patterns().isEmpty() || extensionPatterns.isEmpty()) {
                return constraints;
            }
            Set<String> redundant = new HashSet<>();
            for (String pattern : extensionPatterns) {
                // Only the portable subset can have an exported SHACL twin; translating other
                // patterns would merge constraints that mean different things in the two
                // regular-expression dialects (e.g. Java \w vs XPath \w).
                if (!ShaclPatternPortability.isPortable(pattern)) {
                    continue;
                }
                redundant.add(
                    "(?s:.*)(?:^(" + translateXPathPattern(pattern) + ")\\z)(?s:.*)");
            }
            List<String> remaining = new ArrayList<>();
            for (String pattern : constraints.patterns()) {
                if (!redundant.contains(pattern)) {
                    remaining.add(pattern);
                }
            }
            return remaining.size() == constraints.patterns().size()
                ? constraints
                : constraints.withPatterns(remaining);
        }

        /**
         * STRING scalars are trimmed before validation, so an RDF member such as {@code " a "}
         * would silently admit {@code "a"} and change the source document's allowed set.
         */
        private void rejectPaddedStringEnums(
            List<PropertyConstraints> shacl,
            String iriString
        ) {
            for (PropertyConstraints constraints : shacl) {
                if (constraints.enumValues() == null) {
                    continue;
                }
                for (String value : constraints.enumValues()) {
                    if (!value.equals(value.strip())) {
                        throw new OntologyImportException(
                            "SHACL sh:in member for '" + iriString + "' cannot be represented: "
                                + "STRING values are trimmed at execution time, so '"
                                + value + "' would also admit '" + value.strip() + "'"
                        );
                    }
                }
            }
        }

        /**
         * SHACL matches RDF terms exactly, so an {@code sh:in} member is only compatible with
         * the property when its datatype equals every datatype declared for that property,
         * including declarations that live on a different property shape or on
         * {@code rdfs:range}. Datatype information is collected across shapes, so a shape
         * that declares only {@code sh:in} cannot dodge the check by omitting
         * {@code sh:datatype}.
         */
        private void validateEnumDatatypes(String iriString) {
            Set<String> shapeDatatypes = shaclDatatypeIrisByPropertyIri.get(iriString);
            if (shapeDatatypes != null && shapeDatatypes.size() > 1) {
                throw new OntologyImportException(
                    "SHACL property shapes for '" + iriString
                        + "' declare different RDF datatypes: " + shapeDatatypes
                );
            }
            List<EnumDatatypeCheck> checks = shaclEnumChecksByPropertyIri.get(iriString);
            if (checks == null) {
                return;
            }
            Set<String> expected = new TreeSet<>();
            if (shapeDatatypes != null) {
                expected.addAll(shapeDatatypes);
            }
            String rangeDatatype = rangeDatatypeIrisByPropertyIri.get(iriString);
            if (rangeDatatype != null) {
                expected.add(rangeDatatype);
            }
            for (EnumDatatypeCheck check : checks) {
                if (check.memberDatatype() == null) {
                    continue;
                }
                for (String datatype : expected) {
                    if (!datatype.equals(check.memberDatatype())) {
                        throw new OntologyImportException(
                            "SHACL sh:in member for '" + iriString + "' has datatype "
                                + check.memberDatatype()
                                + " but the property declares " + datatype
                        );
                    }
                }
            }
        }

        private record EnumDatatypeCheck(String memberDatatype) {
        }

        private PropertyConstraints extensionConstraints(
            Resource subject,
            String iriString,
            OntologyPropertyType type
        ) {
            if (extensionNamespace == null) {
                return null;
            }
            List<String> enumValues = extensionLiteralList(
                subject, RdfVocabulary.ENUM_VALUE, iriString);
            List<String> patterns = extensionLiteralList(
                subject, RdfVocabulary.PATTERN, iriString);
            if (patterns != null) {
                for (String pattern : patterns) {
                    requireValidRegex(pattern, iriString);
                }
            }
            BigDecimal minValue = decimalExtension(
                subject, RdfVocabulary.MIN_VALUE, iriString);
            BigDecimal maxValue = decimalExtension(
                subject, RdfVocabulary.MAX_VALUE, iriString);
            LocalDate minDate = dateExtension(subject, RdfVocabulary.MIN_DATE, iriString);
            LocalDate maxDate = dateExtension(subject, RdfVocabulary.MAX_DATE, iriString);
            Object defaultValue = defaultValueExtension(subject, iriString, type);
            boolean unsatisfiable = booleanExtension(
                subject, RdfVocabulary.UNSATISFIABLE, iriString);
            PropertyConstraints constraints = new PropertyConstraints(
                booleanExtension(subject, RdfVocabulary.REQUIRED, iriString),
                integerExtension(subject, RdfVocabulary.MIN_COUNT, iriString),
                integerExtension(subject, RdfVocabulary.MAX_COUNT, iriString),
                booleanExtension(subject, RdfVocabulary.UNIQUE, iriString),
                enumValues,
                patterns == null || patterns.isEmpty() ? null : patterns.get(0),
                minValue,
                maxValue,
                minDate,
                maxDate,
                defaultValue,
                patterns == null || patterns.size() <= 1
                    ? null
                    : List.copyOf(patterns.subList(1, patterns.size())),
                unsatisfiable
            );
            return constraints.isEmpty() ? null : constraints;
        }

        private boolean booleanExtension(Resource subject, String localName, String iriString) {
            List<Value> values = objects(subject, extensionIri(localName));
            if (values.isEmpty()) {
                return false;
            }
            if (values.size() > 1) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has multiple lg:" + localName + " values"
                );
            }
            if (!(values.get(0) instanceof Literal literal)) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has a non-literal lg:" + localName + " value"
                );
            }
            String lexical = literal.getLabel().strip().toLowerCase(Locale.ROOT);
            if (lexical.equals("true") || lexical.equals("1")) {
                return true;
            }
            if (lexical.equals("false") || lexical.equals("0")) {
                return false;
            }
            throw new OntologyImportException(
                "Property '" + iriString + "' has a non-boolean lg:" + localName + " value"
            );
        }

        private Integer integerExtension(Resource subject, String localName, String iriString) {
            List<Value> values = objects(subject, extensionIri(localName));
            if (values.isEmpty()) {
                return null;
            }
            if (values.size() > 1) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has multiple lg:" + localName + " values"
                );
            }
            if (!(values.get(0) instanceof Literal literal)) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has a non-literal lg:" + localName + " value"
                );
            }
            try {
                return Integer.valueOf(literal.getLabel().strip());
            } catch (NumberFormatException exception) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has a non-integer lg:" + localName + " value",
                    exception
                );
            }
        }

        private BigDecimal decimalExtension(
            Resource subject,
            String localName,
            String iriString
        ) {
            String lexical = singleLiteral(
                subject, extensionIri(localName), "lg:" + localName + " of " + iriString);
            if (lexical == null) {
                return null;
            }
            try {
                return new BigDecimal(lexical.strip());
            } catch (NumberFormatException exception) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has a non-numeric lg:" + localName + " value",
                    exception
                );
            }
        }

        private LocalDate dateExtension(Resource subject, String localName, String iriString) {
            String lexical = singleLiteral(
                subject, extensionIri(localName), "lg:" + localName + " of " + iriString);
            if (lexical == null) {
                return null;
            }
            try {
                return LocalDate.parse(lexical.strip());
            } catch (DateTimeParseException exception) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has a non-date lg:" + localName + " value",
                    exception
                );
            }
        }

        private List<String> extensionLiteralList(
            Resource subject,
            String localName,
            String iriString
        ) {
            List<Value> values = objects(subject, extensionIri(localName));
            if (values.isEmpty()) {
                return null;
            }
            List<String> result = new ArrayList<>(values.size());
            for (Value value : values) {
                if (!(value instanceof Literal literal)) {
                    throw new OntologyImportException(
                        "Property '" + iriString + "' has a non-literal lg:" + localName
                            + " value"
                    );
                }
                result.add(literal.getLabel());
            }
            return result;
        }

        private Object defaultValueExtension(
            Resource subject,
            String iriString,
            OntologyPropertyType type
        ) {
            String lexical = singleLiteral(
                subject,
                extensionIri(RdfVocabulary.DEFAULT_VALUE),
                "lg:defaultValue of " + iriString
            );
            if (lexical == null) {
                return null;
            }
            try {
                return AttributeValues.coerce(lexical, type);
            } catch (IllegalArgumentException exception) {
                throw new OntologyImportException(
                    "Property '" + iriString + "' has an lg:defaultValue that does not match "
                        + type,
                    exception
                );
            }
        }

        private void addDeclaration(
            PropertyKind kind,
            String ownerLabel,
            String propertyName,
            OntologyPropertyType type,
            String description,
            PropertyConstraints constraints,
            SourceBinding sourceBinding
        ) {
            String ownerIdentity = identityOf(ownerLabel, kind + " owner");
            String propertyIdentity = identityOf(propertyName, kind + " property");
            PropertyKey key = new PropertyKey(kind, ownerIdentity, propertyIdentity);
            PropertyDeclaration declaration = new PropertyDeclaration(
                kind,
                ownerIdentity,
                propertyIdentity,
                propertyName.strip(),
                type,
                normalize(description),
                constraints,
                sourceBinding
            );

            PropertyDeclaration previous = declarations.putIfAbsent(key, declaration);
            if (previous != null && !previous.sameFields(declaration)) {
                throw new OntologyImportException(
                    "Conflicting " + kind.name().toLowerCase(Locale.ROOT) + " property declaration for owner '"
                        + ownerIdentity + "' and property '" + propertyIdentity + "': "
                        + String.join(", ", previous.differences(declaration)) + " differ"
                );
            }
        }

        private SourceBinding sourceBinding(Resource subject) {
            if (!options.includeSourceBindings() || extensionNamespace == null) {
                return null;
            }
            List<Value> nodes = objects(subject, extensionIri(RdfVocabulary.SOURCE_BINDING));
            if (nodes.isEmpty()) {
                return null;
            }
            Set<SourceBinding> bindings = new LinkedHashSet<>();
            for (Value node : nodes) {
                if (!(node instanceof Resource resource)) {
                    throw new OntologyImportException(
                        "lg:sourceBinding of '" + describe(subject) + "' is not a resource"
                    );
                }
                bindings.add(parseSourceBinding(resource));
            }
            if (bindings.size() > 1) {
                throw new OntologyImportException(
                    "Subject '" + describe(subject) + "' has conflicting lg:SourceBinding values"
                );
            }
            SourceBinding binding = bindings.iterator().next();
            sourceBindingCount++;
            return binding;
        }

        private SourceBinding parseSourceBinding(Resource node) {
            String tableName = singleLiteral(node, extensionIri(RdfVocabulary.TABLE_NAME));
            String column = singleLiteral(node, extensionIri(RdfVocabulary.COLUMN));
            String refTableName = singleLiteral(node, extensionIri(RdfVocabulary.REF_TABLE_NAME));
            String refColumn = singleLiteral(node, extensionIri(RdfVocabulary.REF_COLUMN));
            Boolean nullable = nullable(node);
            try {
                return new SourceBinding(tableName, column, refTableName, refColumn, nullable);
            } catch (IllegalArgumentException e) {
                throw new OntologyImportException(
                    "Invalid lg:SourceBinding at '" + describe(node) + "': " + e.getMessage(), e
                );
            }
        }

        private Boolean nullable(Resource node) {
            List<Value> values = objects(node, extensionIri(RdfVocabulary.NULLABLE));
            if (values.isEmpty()) {
                return null;
            }
            Set<String> lexicalValues = literalValues(values, "lg:nullable of " + describe(node));
            if (lexicalValues.size() > 1) {
                throw new OntologyImportException(
                    "lg:SourceBinding '" + describe(node) + "' has conflicting lg:nullable values"
                );
            }
            String lexical = lexicalValues.iterator().next().strip().toLowerCase(Locale.ROOT);
            return switch (lexical) {
                case "true", "1" -> Boolean.TRUE;
                case "false", "0" -> Boolean.FALSE;
                default -> {
                    warnings.add(
                        "lg:SourceBinding '" + describe(node)
                            + "' has an unsupported lg:nullable value '" + lexical + "'; ignored."
                    );
                    yield null;
                }
            };
        }

        private String singleLiteral(Resource subject, IRI predicate) {
            List<Value> values = objects(subject, predicate);
            if (values.isEmpty()) {
                return null;
            }
            Set<String> lexicalValues = literalValues(values, predicate.stringValue());
            if (lexicalValues.size() > 1) {
                throw new OntologyImportException(
                    "Subject '" + describe(subject) + "' has multiple values for " + predicate.stringValue()
                );
            }
            return lexicalValues.iterator().next();
        }

        // --------------------------------------------------------------
        // Version, metadata and unknown axioms
        // --------------------------------------------------------------

        private String readVersion() {
            Set<String> versions = new TreeSet<>();
            for (Statement statement : model.filter(null, OWL.VERSIONINFO, null)) {
                if (statement.getObject() instanceof Literal literal) {
                    String label = literal.getLabel().strip();
                    if (!label.isEmpty()) {
                        versions.add(label);
                    }
                }
            }
            if (extensionNamespace != null) {
                for (Statement statement : model.filter(null, extensionIri(RdfVocabulary.VERSION), null)) {
                    if (statement.getObject() instanceof Literal literal) {
                        String label = literal.getLabel().strip();
                        if (!label.isEmpty()) {
                            versions.add(label);
                        }
                    }
                }
            }
            if (versions.size() > 1) {
                throw new OntologyImportException(
                    "Conflicting ontology versions: " + versions
                );
            }
            return versions.isEmpty() ? null : versions.iterator().next();
        }

        private Map<String, String> readMetadata() {
            if (extensionNamespace == null) {
                return Map.of();
            }
            Set<String> hashes = new TreeSet<>();
            for (Statement statement : model.filter(null, extensionIri(RdfVocabulary.DEFINITION_HASH), null)) {
                if (statement.getObject() instanceof Literal literal) {
                    String label = literal.getLabel().strip();
                    if (!label.isEmpty()) {
                        hashes.add(label);
                    }
                }
            }
            if (hashes.size() > 1) {
                throw new OntologyImportException(
                    "Conflicting lg:definitionHash values: " + hashes
                );
            }
            return hashes.isEmpty()
                ? Map.of()
                : Map.of(RdfVocabulary.DEFINITION_HASH, hashes.iterator().next());
        }

        private void collectUnknownAxioms() {
            Set<String> recognizedPredicates = new HashSet<>(Set.of(
                RDF.TYPE.stringValue(),
                RDFS.LABEL.stringValue(),
                RDFS.COMMENT.stringValue(),
                RDFS.DOMAIN.stringValue(),
                RDFS.RANGE.stringValue(),
                RDFS.SUBCLASSOF.stringValue(),
                OWL.UNIONOF.stringValue(),
                OWL.VERSIONINFO.stringValue(),
                OWL.VERSIONIRI.stringValue(),
                OWL.IMPORTS.stringValue(),
                OWL.INVERSEOF.stringValue(),
                OWL.MINCARDINALITY.stringValue(),
                OWL.MAXCARDINALITY.stringValue(),
                OWL.CARDINALITY.stringValue(),
                OWL.MINQUALIFIEDCARDINALITY.stringValue(),
                OWL.MAXQUALIFIEDCARDINALITY.stringValue(),
                OWL.QUALIFIEDCARDINALITY.stringValue(),
                RDF.FIRST.stringValue(),
                RDF.REST.stringValue()
            ));
            for (String local : List.of(
                "targetClass", "property", "path", "datatype", "minCount", "maxCount",
                "pattern", "in", "class", "nodeKind", "minInclusive", "maxInclusive",
                "lessThan", "lessThanOrEquals", "hasValue", "qualifiedValueShape",
                "qualifiedMinCount", "qualifiedMaxCount", "uniqueLang", "minLength",
                "maxLength", "languageIn", "equals", "disjoint", "closed",
                "ignoredProperties", "node", "or", "and", "not", "xone", "sparql")) {
                recognizedPredicates.add(RdfVocabulary.SH_NS + local);
            }
            Set<String> recognizedTypes = new HashSet<>(Set.of(
                OWL.CLASS.stringValue(),
                RDFS.CLASS.stringValue(),
                OWL.OBJECTPROPERTY.stringValue(),
                OWL.SYMMETRICPROPERTY.stringValue(),
                OWL.DATATYPEPROPERTY.stringValue(),
                OWL.RESTRICTION.stringValue(),
                OWL.ONTOLOGY.stringValue(),
                RdfVocabulary.SH_NS + "NodeShape",
                RdfVocabulary.SH_NS + "PropertyShape",
                RdfVocabulary.SH_NS + "SPARQLConstraint"
            ));
            if (extensionNamespace != null) {
                for (String local : List.of(
                    RdfVocabulary.OWNER,
                    RdfVocabulary.VALUE_TYPE,
                    RdfVocabulary.RELATION_PATTERN,
                    RdfVocabulary.RELATION,
                    RdfVocabulary.SOURCE_CLASS,
                    RdfVocabulary.TARGET_CLASS,
                    RdfVocabulary.ATTRIBUTE_NAME,
                    RdfVocabulary.DESCRIPTION,
                    RdfVocabulary.SOURCE_BINDING,
                    RdfVocabulary.TABLE_NAME,
                    RdfVocabulary.COLUMN,
                    RdfVocabulary.REF_TABLE_NAME,
                    RdfVocabulary.REF_COLUMN,
                    RdfVocabulary.NULLABLE,
                    RdfVocabulary.DEFINITION_HASH,
                    RdfVocabulary.VERSION,
                    RdfVocabulary.ABSTRACT,
                    RdfVocabulary.DIRECTIONALITY,
                    RdfVocabulary.DOMAIN_TYPE,
                    RdfVocabulary.RANGE_TYPE,
                    RdfVocabulary.ROLE,
                    RdfVocabulary.ROLE_NAME,
                    RdfVocabulary.ALLOWED_TYPE,
                    RdfVocabulary.CARDINALITY,
                    RdfVocabulary.KEY_ROLE,
                    RdfVocabulary.PER_TIME_POINT,
                    RdfVocabulary.TEMPORAL_PROFILE,
                    RdfVocabulary.KIND,
                    RdfVocabulary.VALIDITY,
                    RdfVocabulary.VALIDITY_SOURCE,
                    RdfVocabulary.DEFAULT_PRECISION,
                    RdfVocabulary.OPEN_ENDED_ALLOWED,
                    RdfVocabulary.UNKNOWN_ALLOWED,
                    RdfVocabulary.DOCUMENT_TYPE,
                    RdfVocabulary.CONFLICT_POLICY,
                    RdfVocabulary.MIN_COUNT,
                    RdfVocabulary.MAX_COUNT,
                    RdfVocabulary.REQUIRED,
                    RdfVocabulary.UNIQUE,
                    RdfVocabulary.ENUM_VALUE,
                    RdfVocabulary.PATTERN,
                    RdfVocabulary.MIN_VALUE,
                    RdfVocabulary.MAX_VALUE,
                    RdfVocabulary.MIN_DATE,
                    RdfVocabulary.MAX_DATE,
                    RdfVocabulary.DEFAULT_VALUE
                )) {
                    recognizedPredicates.add(extensionIri(local).stringValue());
                }
                recognizedTypes.add(extensionIri(RdfVocabulary.RELATION_ATTRIBUTE_TYPE).stringValue());
                recognizedTypes.add(extensionIri(RdfVocabulary.SOURCE_BINDING_TYPE).stringValue());
                recognizedTypes.add(extensionIri(RdfVocabulary.RELATION_PATTERN_TYPE).stringValue());
                recognizedTypes.add(extensionIri(RdfVocabulary.ROLE_TYPE).stringValue());
                recognizedTypes.add(extensionIri(RdfVocabulary.CARDINALITY_TYPE).stringValue());
                recognizedTypes.add(extensionIri(RdfVocabulary.TEMPORAL_PROFILE_TYPE).stringValue());
            }

            for (Statement statement : model) {
                String predicate = statement.getPredicate().stringValue();
                if (!recognizedPredicates.contains(predicate)) {
                    ignoredPredicates.merge(predicate, 1, Integer::sum);
                } else if (statement.getPredicate().equals(RDF.TYPE)) {
                    if (statement.getObject() instanceof IRI type) {
                        if (!recognizedTypes.contains(type.stringValue())) {
                            recordIgnoredType(type.stringValue());
                        }
                    } else {
                        recordIgnoredType("(anonymous)");
                    }
                }
            }

            if (!options.allowUnknownAxioms()) {
                return;
            }
            for (Map.Entry<String, Integer> entry : ignoredPredicates.entrySet()) {
                String suffix = entry.getKey().equals(OWL.IMPORTS.stringValue())
                    ? "; owl:imports is never followed"
                    : "";
                warnings.add(
                    "Ignored unsupported RDF predicate " + entry.getKey()
                        + " (" + entry.getValue() + " statement(s)" + suffix + ")."
                );
            }
            for (Map.Entry<String, Integer> entry : ignoredTypes.entrySet()) {
                warnings.add(
                    "Ignored unsupported rdf:type " + entry.getKey()
                        + " (" + entry.getValue() + " statement(s))."
                );
            }
        }

        private void recordIgnoredType(String type) {
            ignoredTypes.merge(type, 1, Integer::sum);
        }

        // --------------------------------------------------------------
        // Assembly
        // --------------------------------------------------------------

        private List<OntologyEntityType> buildEntityTypes() {
            List<OntologyEntityType> result = new ArrayList<>(classes.size());
            for (ClassInfo info : classes.values()) {
                String identity = identityOf(info.label(), "class");
                result.add(new OntologyEntityType(
                    info.label(),
                    info.description(),
                    propertiesFor(PropertyKind.ENTITY, identity),
                    info.binding(),
                    parentsByClassIri.getOrDefault(info.iri(), List.of()),
                    abstractByClassIri.getOrDefault(info.iri(), false)
                ));
            }
            result.sort(Comparator.comparing(OntologyEntityType::identityId));
            return List.copyOf(result);
        }

        private List<OntologyRelationType> buildRelationTypes() {
            List<OntologyRelationType> result = new ArrayList<>(relations.size());
            for (RelationInfo info : relations.values()) {
                String identity = identityOf(info.label(), "relation");
                List<OntologyPattern> patterns = info.patterns().stream()
                    .sorted(Comparator.comparing(OntologyPattern::identityId))
                    .toList();
                result.add(new OntologyRelationType(
                    info.label(),
                    info.description(),
                    patterns,
                    propertiesFor(PropertyKind.RELATION, identity),
                    info.binding(),
                    contractsByRelationIri.get(info.iri())
                ));
            }
            result.sort(Comparator.comparing(OntologyRelationType::identityId));
            return List.copyOf(result);
        }

        private List<OntologyProperty> propertiesFor(PropertyKind kind, String ownerIdentity) {
            List<OntologyProperty> result = new ArrayList<>();
            for (PropertyDeclaration declaration : declarations.values()) {
                if (declaration.kind() != kind
                    || !declaration.ownerIdentity().equals(ownerIdentity)) {
                    continue;
                }
                result.add(new OntologyProperty(
                    declaration.displayName(),
                    declaration.type(),
                    declaration.description(),
                    declaration.constraints(),
                    declaration.sourceBinding()
                ));
            }
            result.sort(Comparator.comparing(OntologyProperty::identityId));
            return List.copyOf(result);
        }

        // --------------------------------------------------------------
        // Model helpers
        // --------------------------------------------------------------

        private List<Value> objects(Resource subject, IRI predicate) {
            List<Value> values = new ArrayList<>();
            for (Statement statement : model.filter(subject, predicate, null)) {
                values.add(statement.getObject());
            }
            values.sort(Comparator.comparing(Mapper::sortKey));
            return values;
        }

        private String labelOrLocalName(Resource subject, String iriString, String kind) {
            String label = singleLiteral(subject, RDFS.LABEL, "rdfs:label of " + iriString);
            if (label != null) {
                return label;
            }
            String decoded = RdfIriSupport.percentDecode(RdfIriSupport.localName(iriString));
            if (decoded.isBlank()) {
                throw new OntologyImportException(
                    "Cannot derive a " + kind + " label from IRI '" + iriString + "'"
                );
            }
            return decoded.strip();
        }

        /**
         * Returns the unique non-blank literal for a scalar field. Distinct
         * values for the same subject and predicate are a hard conflict;
         * duplicate spellings are deduplicated after trimming.
         */
        private String singleLiteral(Resource subject, IRI predicate, String field) {
            Set<String> values = new TreeSet<>();
            for (Value value : objects(subject, predicate)) {
                if (!(value instanceof Literal literal)) {
                    warnings.add(field + " has a non-literal value; ignored.");
                    continue;
                }
                String lexical = literal.getLabel().strip();
                if (!lexical.isEmpty()) {
                    values.add(lexical);
                }
            }
            if (values.size() > 1) {
                throw new OntologyImportException(
                    field + " has conflicting values: " + values
                );
            }
            return values.isEmpty() ? null : values.iterator().next();
        }

        private Set<String> literalValues(List<Value> values, String field) {
            Set<String> result = new TreeSet<>();
            for (Value value : values) {
                if (!(value instanceof Literal literal)) {
                    throw new OntologyImportException(
                        field + " must be a literal, found " + describe(value)
                    );
                }
                result.add(literal.getLabel().strip());
            }
            return result;
        }

        private List<IRI> distinctIris(List<Value> values, String field) {
            Map<String, IRI> result = new TreeMap<>();
            for (Value value : values) {
                if (!(value instanceof IRI iri)) {
                    throw new OntologyImportException(
                        field + " must be an IRI, found " + describe(value)
                    );
                }
                result.putIfAbsent(iri.stringValue(), iri);
            }
            return List.copyOf(result.values());
        }

        private static String identityOf(String label, String context) {
            if (label == null || label.isBlank()) {
                throw new OntologyImportException("Blank " + context + " label");
            }
            try {
                return Identity.identityId(label);
            } catch (IllegalArgumentException e) {
                throw new OntologyImportException(
                    "Invalid " + context + " label '" + label + "': " + e.getMessage(), e
                );
            }
        }

        private static String normalize(String value) {
            if (value == null) {
                return null;
            }
            String stripped = value.strip();
            return stripped.isEmpty() ? null : stripped;
        }

        private static String sortKey(Value value) {
            if (value instanceof BNode bNode) {
                return "_:" + bNode.getID();
            }
            if (value instanceof Triple triple) {
                return "<<" + sortKey(triple.getSubject()) + " "
                    + triple.getPredicate().stringValue() + " "
                    + sortKey(triple.getObject()) + ">>";
            }
            return value.stringValue();
        }

        private static String describe(Value value) {
            if (value == null) {
                return "null";
            }
            String text = sortKey(value);
            return text.length() <= 120 ? text : text.substring(0, 120) + "...";
        }
    }
}
