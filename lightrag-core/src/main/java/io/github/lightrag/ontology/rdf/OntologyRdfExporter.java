package io.github.lightrag.ontology.rdf;

import io.github.lightrag.ontology.Identity;
import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyCardinality;
import io.github.lightrag.ontology.OntologyEntityType;
import io.github.lightrag.ontology.OntologyPattern;
import io.github.lightrag.ontology.OntologyProperty;
import io.github.lightrag.ontology.OntologyPropertyType;
import io.github.lightrag.ontology.OntologyRelationContract;
import io.github.lightrag.ontology.OntologyRelationType;
import io.github.lightrag.ontology.OntologyRoleConstraint;
import io.github.lightrag.ontology.PropertyConstraints;
import io.github.lightrag.ontology.SourceBinding;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentEventType;
import io.github.lightrag.temporal.DocumentStatus;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.TemporalProfile;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Deterministic, dependency-free Turtle/OWL/SHACL exporter for
 * {@link Ontology} snapshots.
 *
 * <p>The export is intentionally lossless for the supported subset:
 *
 * <ul>
 *   <li>entity types become {@code owl:Class} with label/comment;</li>
 *   <li>relation types become {@code owl:ObjectProperty}; a single pattern is
 *       written as {@code rdfs:domain}/{@code rdfs:range}, multiple patterns
 *       become concrete {@code lg:RelationPattern} nodes;</li>
 *   <li>every entity property is owner-scoped as an
 *       {@code owl:DatatypeProperty} with both {@code lg:owner} and
 *       {@code rdfs:domain}; no shared or union domains are produced;</li>
 *   <li>every relation property is an owner-scoped
 *       {@code lg:RelationAttribute} node;</li>
 *   <li>source bindings and versions are emitted as LightRAG extension
 *       terms;</li>
 *   <li>SHACL shapes carry declared constraints only; counts are never
 *       invented for unconstrained or LIST properties, and uniqueness is
 *       annotated as application-layer enforcement.</li>
 * </ul>
 *
 * <p>All declarations are ordered by {@link Identity#identityId(String)}.
 * Identical duplicate property declarations are deduplicated; any differing
 * declaration for the same {@code (kind, ownerIdentity, propertyIdentity)}
 * raises {@link OntologyRdfExportException}. No timestamps, random identifiers,
 * or hash-based IRI fallbacks are produced.
 */
public final class OntologyRdfExporter {

    private static final String RDF_NS = "http://www.w3.org/1999/02/22-rdf-syntax-ns#";
    private static final String RDFS_NS = "http://www.w3.org/2000/01/rdf-schema#";
    private static final String OWL_NS = "http://www.w3.org/2002/07/owl#";
    private static final String XSD_NS = "http://www.w3.org/2001/XMLSchema#";
    private static final String SH_NS = "http://www.w3.org/ns/shacl#";

    private static final String XSD_INTEGER = XSD_NS + "integer";
    private static final String XSD_BOOLEAN = XSD_NS + "boolean";
    private static final String XSD_DECIMAL = XSD_NS + "decimal";
    private static final String XSD_DOUBLE = XSD_NS + "double";
    private static final String XSD_DATE = XSD_NS + "date";

    private static final String DEFINITION_HASH_KEY = "definitionHash";
    private static final int MAX_LITERAL_BYTES = 64 * 1024;

    /** Creates a stateless exporter. */
    public OntologyRdfExporter() {}

    /**
     * Exports the ontology as Turtle. SHACL shapes are appended when
     * {@link RdfExportOptions#includeShacl()} is enabled.
     */
    public String export(Ontology ontology, RdfExportOptions options) {
        Objects.requireNonNull(ontology, "ontology");
        Objects.requireNonNull(options, "options");

        RdfIriEncoder encoder = newEncoder(options);
        Set<String> generatedIris = new TreeSet<>();
        List<EntityView> entities = buildEntities(ontology, options, encoder, generatedIris);
        List<RelationView> relations = buildRelations(ontology, options, encoder, generatedIris);
        if (options.includeShacl()) {
            addDocumentShapeIris(encoder, generatedIris);
        }

        if (generatedIris.contains(options.ontologyIri())) {
            throw new OntologyRdfExportException(
                "ontologyIri collides with a generated vocabulary IRI: " + options.ontologyIri()
            );
        }

        TurtleWriter writer = newWriter(options);
        writeOntologyHeader(writer, ontology, options);
        writeEntities(writer, entities, options, encoder);
        writeRelations(writer, relations, options, encoder);
        if (options.includeShacl()) {
            addDocumentShapeIris(encoder, generatedIris);
            writeShacl(writer, entities, relations, options, encoder);
        }
        return writer.render();
    }

    /**
     * Exports only the SHACL shapes: entity and relation-attribute property
     * shapes plus the temporal document, event, and containment shapes. This
     * method always emits shapes; {@link RdfExportOptions#includeShacl()} only
     * controls whether {@link #export(Ontology, RdfExportOptions)} appends them.
     */
    public String exportShacl(Ontology ontology, RdfExportOptions options) {
        Objects.requireNonNull(ontology, "ontology");
        Objects.requireNonNull(options, "options");

        RdfIriEncoder encoder = newEncoder(options);
        Set<String> generatedIris = new TreeSet<>();
        List<EntityView> entities = buildEntities(ontology, options, encoder, generatedIris);
        List<RelationView> relations = buildRelations(ontology, options, encoder, generatedIris);
        addDocumentShapeIris(encoder, generatedIris);

        TurtleWriter writer = newWriter(options);
        writeShacl(writer, entities, relations, options, encoder);
        return writer.render();
    }

    private static void addDocumentShapeIris(RdfIriEncoder encoder, Set<String> generatedIris) {
        generatedIris.add(encoder.shaclDocumentShape());
        generatedIris.add(encoder.shaclDocumentEventShape());
        for (String name : List.of(
            "documentType", "documentStatus", "validityUnknown", "inForceWindow",
            "window", "windowFrom", "windowTo", "windowOrder",
            "draft", "effective", "notEffective", "hasWindow", "unknownTrue")) {
            generatedIris.add(encoder.shaclDocumentPropertyNode(name));
        }
        for (String name : List.of("draft", "effective", "unknownTrue")) {
            generatedIris.add(encoder.shaclDocumentPropertyNode(name) + "/property");
        }
        for (String name : List.of("eventType", "effectiveAt", "publish", "effective")) {
            generatedIris.add(encoder.shaclDocumentEventPropertyNode(name));
        }
        for (String name : List.of("publish", "effective")) {
            generatedIris.add(encoder.shaclDocumentEventPropertyNode(name) + "/property");
        }
    }

    /** Static convenience alias for {@link #export(Ontology, RdfExportOptions)}. */
    public static String exportTurtle(Ontology ontology, RdfExportOptions options) {
        return new OntologyRdfExporter().export(ontology, options);
    }

    /** Static convenience alias for {@link #exportShacl(Ontology, RdfExportOptions)}. */
    public static String exportShaclTurtle(Ontology ontology, RdfExportOptions options) {
        return new OntologyRdfExporter().exportShacl(ontology, options);
    }

    private static RdfIriEncoder newEncoder(RdfExportOptions options) {
        checkIri(options.ontologyIri(), "ontologyIri");
        checkIri(options.vocabularyBase(), "vocabularyBase");
        checkIri(options.shapesBase(), "shapesBase");
        return new RdfIriEncoder(options.vocabularyBase(), options.shapesBase());
    }

    private static TurtleWriter newWriter(RdfExportOptions options) {
        return new TurtleWriter()
            .prefix("rdf", RDF_NS)
            .prefix("rdfs", RDFS_NS)
            .prefix("owl", OWL_NS)
            .prefix("xsd", XSD_NS)
            .prefix("sh", SH_NS)
            .prefix(options.prefix(), options.vocabularyBase());
    }

    // ------------------------------------------------------------------
    // Model construction (sorted, conflict-checked)
    // ------------------------------------------------------------------

    private static List<EntityView> buildEntities(
        Ontology ontology,
        RdfExportOptions options,
        RdfIriEncoder encoder,
        Set<String> generatedIris
    ) {
        List<OntologyEntityType> sorted = new ArrayList<>(ontology.entityTypes());
        sorted.sort(Comparator.comparing(OntologyEntityType::identityId));

        List<EntityView> views = new ArrayList<>(sorted.size());
        for (OntologyEntityType entity : sorted) {
            String identity = entity.identityId();
            String iri = encoder.entityClass(identity);
            String shaclIri = encoder.shaclNode(identity);
            generatedIris.add(iri);
            generatedIris.add(shaclIri);
            addBindingIri(encoder, options, generatedIris, iri, entity.sourceBinding());

            List<EntityAttribute> attributes = buildEntityAttributes(
                identity, entity.properties(), options, encoder, generatedIris
            );
            views.add(new EntityView(identity, entity, iri, shaclIri, attributes));
        }
        return List.copyOf(views);
    }

    private static List<EntityAttribute> buildEntityAttributes(
        String ownerIdentity,
        List<OntologyProperty> properties,
        RdfExportOptions options,
        RdfIriEncoder encoder,
        Set<String> generatedIris
    ) {
        Map<String, OntologyProperty> unique = new TreeMap<>();
        for (OntologyProperty property : properties) {
            String identity = property.identityId();
            OntologyProperty previous = unique.get(identity);
            if (previous == null) {
                unique.put(identity, property);
            } else if (!sameProperty(previous, property)) {
                throw propertyConflict("entity attribute", ownerIdentity, identity, previous, property);
            }
        }

        List<EntityAttribute> attributes = new ArrayList<>(unique.size());
        for (Map.Entry<String, OntologyProperty> entry : unique.entrySet()) {
            String iri = encoder.entityAttribute(ownerIdentity, entry.getKey());
            String shaclIri = encoder.shaclPropertyNode(ownerIdentity, entry.getKey());
            generatedIris.add(iri);
            generatedIris.add(shaclIri);
            addBindingIri(encoder, options, generatedIris, iri, entry.getValue().sourceBinding());
            attributes.add(new EntityAttribute(
                ownerIdentity,
                entry.getKey(),
                entry.getValue(),
                iri,
                shaclIri
            ));
        }
        return List.copyOf(attributes);
    }

    private static List<RelationView> buildRelations(
        Ontology ontology,
        RdfExportOptions options,
        RdfIriEncoder encoder,
        Set<String> generatedIris
    ) {
        List<OntologyRelationType> sorted = new ArrayList<>(ontology.relationTypes());
        sorted.sort(Comparator.comparing(OntologyRelationType::identityId));

        List<RelationView> views = new ArrayList<>(sorted.size());
        for (OntologyRelationType relation : sorted) {
            String identity = relation.identityId();
            String iri = encoder.relationProperty(identity);
            generatedIris.add(iri);
            addBindingIri(encoder, options, generatedIris, iri, relation.sourceBinding());

            List<PatternView> patterns = buildPatterns(identity, relation.patterns(), encoder, generatedIris);
            List<RelationAttribute> attributes = buildRelationAttributes(
                identity, relation.properties(), options, encoder, generatedIris
            );
            addContractIris(identity, relation.contract(), encoder, generatedIris);
            for (PatternView pattern : patterns) {
                generatedIris.add(
                    encoder.shaclRelationNode(pattern.sourceIdentity(), identity)
                );
                generatedIris.add(encoder.shaclRelationTargetNode(
                    pattern.sourceIdentity(), identity, pattern.targetIdentity()
                ));
            }
            if (patterns.isEmpty() && relation.contract() != null
                && relation.contract().domainTypes().size() == 1) {
                generatedIris.add(encoder.shaclRelationNode(
                    Identity.identityId(relation.contract().domainTypes().get(0)), identity
                ));
            }
            views.add(new RelationView(identity, relation, iri, patterns, attributes));
        }
        return List.copyOf(views);
    }

    private static List<PatternView> buildPatterns(
        String relationIdentity,
        List<OntologyPattern> patterns,
        RdfIriEncoder encoder,
        Set<String> generatedIris
    ) {
        Map<String, OntologyPattern> unique = new TreeMap<>();
        for (OntologyPattern pattern : patterns) {
            unique.putIfAbsent(pattern.identityId(), pattern);
        }

        List<PatternView> views = new ArrayList<>(unique.size());
        for (OntologyPattern pattern : unique.values()) {
            String sourceIdentity = Identity.identityId(pattern.sourceLabel());
            String targetIdentity = Identity.identityId(pattern.targetLabel());
            String sourceClassIri = encoder.entityClass(sourceIdentity);
            String targetClassIri = encoder.entityClass(targetIdentity);
            String nodeIri = encoder.relationPatternNode(
                relationIdentity, sourceIdentity, targetIdentity
            );
            generatedIris.add(sourceClassIri);
            generatedIris.add(targetClassIri);
            generatedIris.add(nodeIri);
            views.add(new PatternView(
                sourceIdentity,
                targetIdentity,
                nodeIri,
                sourceClassIri,
                targetClassIri
            ));
        }
        return List.copyOf(views);
    }

    private static List<RelationAttribute> buildRelationAttributes(
        String ownerIdentity,
        List<OntologyProperty> properties,
        RdfExportOptions options,
        RdfIriEncoder encoder,
        Set<String> generatedIris
    ) {
        Map<String, OntologyProperty> unique = new TreeMap<>();
        for (OntologyProperty property : properties) {
            String identity = property.identityId();
            OntologyProperty previous = unique.get(identity);
            if (previous == null) {
                unique.put(identity, property);
            } else if (!sameProperty(previous, property)) {
                throw propertyConflict("relation attribute", ownerIdentity, identity, previous, property);
            }
        }

        List<RelationAttribute> attributes = new ArrayList<>(unique.size());
        for (Map.Entry<String, OntologyProperty> entry : unique.entrySet()) {
            String iri = encoder.relationAttribute(ownerIdentity, entry.getKey());
            generatedIris.add(iri);
            addBindingIri(encoder, options, generatedIris, iri, entry.getValue().sourceBinding());
            attributes.add(new RelationAttribute(
                ownerIdentity,
                entry.getKey(),
                entry.getValue(),
                iri
            ));
        }
        return List.copyOf(attributes);
    }

    private static void addContractIris(
        String relationIdentity,
        OntologyRelationContract contract,
        RdfIriEncoder encoder,
        Set<String> generatedIris
    ) {
        if (contract == null) {
            return;
        }
        for (OntologyRoleConstraint role : contract.roles()) {
            generatedIris.add(encoder.relationRoleNode(relationIdentity, role.role()));
        }
        if (contract.cardinality() != null) {
            generatedIris.add(encoder.relationCardinalityNode(relationIdentity));
        }
        if (contract.temporalProfile() != null) {
            generatedIris.add(encoder.relationTemporalProfileNode(relationIdentity));
        }
    }

    private static void addBindingIri(
        RdfIriEncoder encoder,
        RdfExportOptions options,
        Set<String> generatedIris,
        String subjectIri,
        SourceBinding binding
    ) {
        if (options.includeSourceBindings() && binding != null) {
            generatedIris.add(encoder.sourceBindingNode(subjectIri));
        }
    }

    private static boolean sameProperty(OntologyProperty a, OntologyProperty b) {
        return Objects.equals(a.name(), b.name())
            && a.type() == b.type()
            && Objects.equals(a.description(), b.description())
            && Objects.equals(a.constraints(), b.constraints())
            && Objects.equals(a.sourceBinding(), b.sourceBinding());
    }

    private static OntologyRdfExportException propertyConflict(
        String kind,
        String ownerIdentity,
        String propertyIdentity,
        OntologyProperty a,
        OntologyProperty b
    ) {
        List<String> differing = new ArrayList<>();
        if (!Objects.equals(a.name(), b.name())) {
            differing.add("display name");
        }
        if (a.type() != b.type()) {
            differing.add("valueType");
        }
        if (!Objects.equals(a.description(), b.description())) {
            differing.add("description");
        }
        if (!Objects.equals(a.constraints(), b.constraints())) {
            differing.add("constraints");
        }
        if (!Objects.equals(a.sourceBinding(), b.sourceBinding())) {
            differing.add("sourceBinding");
        }
        return new OntologyRdfExportException(
            "Conflicting " + kind + " declaration for owner '" + ownerIdentity
                + "' and property '" + propertyIdentity + "': "
                + String.join(", ", differing) + " differ"
        );
    }

    // ------------------------------------------------------------------
    // Turtle emission
    // ------------------------------------------------------------------

    private static void writeOntologyHeader(
        TurtleWriter writer,
        Ontology ontology,
        RdfExportOptions options
    ) {
        writer.triple(
            TurtleWriter.iri(options.ontologyIri()),
            TurtleWriter.prefixed("a"),
            TurtleWriter.prefixed("owl:Ontology")
        );
        if (!options.includeVersion()) {
            return;
        }
        if (ontology.version() != null && !ontology.version().isEmpty()) {
            writeLiteral(
                writer,
                options.ontologyIri(),
                "owl:versionInfo",
                ontology.version(),
                "ontology version"
            );
            writeLiteral(
                writer,
                options.ontologyIri(),
                options.prefix() + ":version",
                ontology.version(),
                "ontology version"
            );
            String versionIri = options.ontologyIri()
                + "/version/" + RdfIriEncoder.percentEncode(ontology.version());
            checkIri(versionIri, "owl:versionIRI");
            writeIri(writer, options.ontologyIri(), "owl:versionIRI", versionIri);
        }
        String definitionHash = ontology.metadata().get(DEFINITION_HASH_KEY);
        if (definitionHash != null && !definitionHash.isBlank()) {
            writeLiteral(
                writer,
                options.ontologyIri(),
                options.prefix() + ":definitionHash",
                definitionHash,
                "ontology definitionHash"
            );
        }
    }

    private static void writeEntities(
        TurtleWriter writer,
        List<EntityView> entities,
        RdfExportOptions options,
        RdfIriEncoder encoder
    ) {
        for (EntityView entity : entities) {
            writer.triple(
                TurtleWriter.iri(entity.iri()),
                TurtleWriter.prefixed("a"),
                TurtleWriter.prefixed("owl:Class")
            );
            for (String parentType : new TreeSet<>(entity.type().parentTypes())) {
                writeIri(
                    writer,
                    entity.iri(),
                    "rdfs:subClassOf",
                    encoder.entityClass(Identity.identityId(parentType))
                );
            }
            if (entity.type().abstractType()) {
                writer.typedLiteral(
                    entity.iri(),
                    TurtleWriter.prefixed(options.prefix() + ":abstract"),
                    "true",
                    XSD_BOOLEAN
                );
            }
            writeLiteral(writer, entity.iri(), "rdfs:label", entity.type().label(), "entity label");
            if (entity.type().description() != null) {
                writeLiteral(
                    writer,
                    entity.iri(),
                    "rdfs:comment",
                    entity.type().description(),
                    "entity description"
                );
            }
            writeBinding(writer, options, encoder, entity.iri(), entity.type().sourceBinding());

            for (EntityAttribute attribute : entity.attributes()) {
                writer.triple(
                    TurtleWriter.iri(attribute.iri()),
                    TurtleWriter.prefixed("a"),
                    TurtleWriter.prefixed("owl:DatatypeProperty")
                );
                writeLiteral(
                    writer,
                    attribute.iri(),
                    "rdfs:label",
                    attribute.property().name(),
                    "entity property label"
                );
                writeIri(writer, attribute.iri(), options.prefix() + ":owner", entity.iri());
                writeIri(writer, attribute.iri(), "rdfs:domain", entity.iri());
                writeLiteral(
                    writer,
                    attribute.iri(),
                    options.prefix() + ":valueType",
                    attribute.property().type().name(),
                    "entity property valueType"
                );
                String range = rangeType(attribute.property().type());
                if (range != null) {
                    writer.triple(
                        TurtleWriter.iri(attribute.iri()),
                        TurtleWriter.prefixed("rdfs:range"),
                        TurtleWriter.prefixed(range)
                    );
                }
                if (attribute.property().description() != null) {
                    writeLiteral(
                        writer,
                        attribute.iri(),
                        "rdfs:comment",
                        attribute.property().description(),
                        "entity property description"
                    );
                }
                writeBinding(
                    writer,
                    options,
                    encoder,
                    attribute.iri(),
                    attribute.property().sourceBinding()
                );
                writeConstraintExtensions(
                    writer, options.prefix(), attribute.iri(), attribute.property());
            }
        }
    }

    private static void writeRelations(
        TurtleWriter writer,
        List<RelationView> relations,
        RdfExportOptions options,
        RdfIriEncoder encoder
    ) {
        for (RelationView relation : relations) {
            writer.triple(
                TurtleWriter.iri(relation.iri()),
                TurtleWriter.prefixed("a"),
                TurtleWriter.prefixed("owl:ObjectProperty")
            );
            OntologyRelationContract contract = relation.type().contract();
            if (contract != null && contract.directionality() == Directionality.SYMMETRIC) {
                writer.triple(
                    TurtleWriter.iri(relation.iri()),
                    TurtleWriter.prefixed("a"),
                    TurtleWriter.prefixed("owl:SymmetricProperty")
                );
            }
            writeLiteral(writer, relation.iri(), "rdfs:label", relation.type().label(), "relation label");
            if (relation.type().description() != null) {
                writeLiteral(
                    writer,
                    relation.iri(),
                    "rdfs:comment",
                    relation.type().description(),
                    "relation description"
                );
            }

            if (relation.patterns().size() == 1) {
                PatternView pattern = relation.patterns().get(0);
                writeIri(writer, relation.iri(), "rdfs:domain", pattern.sourceClassIri());
                writeIri(writer, relation.iri(), "rdfs:range", pattern.targetClassIri());
            } else if (relation.patterns().size() > 1) {
                for (PatternView pattern : relation.patterns()) {
                    writeIri(
                        writer,
                        relation.iri(),
                        options.prefix() + ":relationPattern",
                        pattern.nodeIri()
                    );
                    writer.triple(
                        TurtleWriter.iri(pattern.nodeIri()),
                        TurtleWriter.prefixed("a"),
                        TurtleWriter.prefixed(options.prefix() + ":RelationPattern")
                    );
                    writeIri(
                        writer,
                        pattern.nodeIri(),
                        options.prefix() + ":relation",
                        relation.iri()
                    );
                    writeIri(
                        writer,
                        pattern.nodeIri(),
                        options.prefix() + ":sourceClass",
                        pattern.sourceClassIri()
                    );
                    writeIri(
                        writer,
                        pattern.nodeIri(),
                        options.prefix() + ":targetClass",
                        pattern.targetClassIri()
                    );
                }
            }

            if (contract != null) {
                writeContract(writer, relation, contract, options, encoder);
            }

            for (RelationAttribute attribute : relation.attributes()) {
                writer.triple(
                    TurtleWriter.iri(attribute.iri()),
                    TurtleWriter.prefixed("a"),
                    TurtleWriter.prefixed(options.prefix() + ":RelationAttribute")
                );
                writeIri(writer, attribute.iri(), options.prefix() + ":owner", relation.iri());
                writeLiteral(
                    writer,
                    attribute.iri(),
                    options.prefix() + ":attributeName",
                    attribute.property().name(),
                    "relation property name"
                );
                writeLiteral(
                    writer,
                    attribute.iri(),
                    options.prefix() + ":valueType",
                    attribute.property().type().name(),
                    "relation property valueType"
                );
                if (attribute.property().description() != null) {
                    writeLiteral(
                        writer,
                        attribute.iri(),
                        options.prefix() + ":description",
                        attribute.property().description(),
                        "relation property description"
                    );
                }
                writeBinding(
                    writer,
                    options,
                    encoder,
                    attribute.iri(),
                    attribute.property().sourceBinding()
                );
                writeConstraintExtensions(
                    writer, options.prefix(), attribute.iri(), attribute.property());
            }

            writeBinding(writer, options, encoder, relation.iri(), relation.type().sourceBinding());
        }
    }

    private static void writeContract(
        TurtleWriter writer,
        RelationView relation,
        OntologyRelationContract contract,
        RdfExportOptions options,
        RdfIriEncoder encoder
    ) {
        String relationIri = relation.iri();
        String prefix = options.prefix();

        writeLiteral(
            writer,
            relationIri,
            prefix + ":directionality",
            contract.directionality().name(),
            "relation directionality"
        );
        for (String domainType : new TreeSet<>(contract.domainTypes())) {
            writeIri(
                writer,
                relationIri,
                prefix + ":domainType",
                encoder.entityClass(Identity.identityId(domainType))
            );
        }
        for (String rangeType : new TreeSet<>(contract.rangeTypes())) {
            writeIri(
                writer,
                relationIri,
                prefix + ":rangeType",
                encoder.entityClass(Identity.identityId(rangeType))
            );
        }

        List<OntologyRoleConstraint> roles = new ArrayList<>(contract.roles());
        roles.sort(Comparator.comparing(OntologyRoleConstraint::role));
        for (OntologyRoleConstraint role : roles) {
            String roleIri = encoder.relationRoleNode(relation.identity(), role.role());
            writeIri(writer, relationIri, prefix + ":role", roleIri);
            writer.triple(
                TurtleWriter.iri(roleIri),
                TurtleWriter.prefixed("a"),
                TurtleWriter.prefixed(prefix + ":RoleConstraint")
            );
            writeLiteral(writer, roleIri, prefix + ":roleName", role.role(), "role name");
            writer.typedLiteral(
                roleIri,
                TurtleWriter.prefixed(prefix + ":minCount"),
                Integer.toString(role.minCount()),
                XSD_INTEGER
            );
            if (role.maxCount() >= 0) {
                writer.typedLiteral(
                    roleIri,
                    TurtleWriter.prefixed(prefix + ":maxCount"),
                    Integer.toString(role.maxCount()),
                    XSD_INTEGER
                );
            }
            for (String allowedType : new TreeSet<>(role.entityTypes())) {
                writeIri(
                    writer,
                    roleIri,
                    prefix + ":allowedType",
                    encoder.entityClass(Identity.identityId(allowedType))
                );
            }
        }

        OntologyCardinality cardinality = contract.cardinality();
        if (cardinality != null) {
            String cardinalityIri = encoder.relationCardinalityNode(relation.identity());
            writeIri(writer, relationIri, prefix + ":cardinality", cardinalityIri);
            writer.triple(
                TurtleWriter.iri(cardinalityIri),
                TurtleWriter.prefixed("a"),
                TurtleWriter.prefixed(prefix + ":Cardinality")
            );
            for (String keyRole : new TreeSet<>(cardinality.keyRoles())) {
                writeLiteral(writer, cardinalityIri, prefix + ":keyRole", keyRole, "cardinality key role");
            }
            writer.typedLiteral(
                cardinalityIri,
                TurtleWriter.prefixed(prefix + ":maxCount"),
                Integer.toString(cardinality.maxCount()),
                XSD_INTEGER
            );
            writer.typedLiteral(
                cardinalityIri,
                TurtleWriter.prefixed(prefix + ":perTimePoint"),
                Boolean.toString(cardinality.perTimePoint()),
                XSD_BOOLEAN
            );
        }

        TemporalProfile profile = contract.temporalProfile();
        if (profile != null) {
            String profileIri = encoder.relationTemporalProfileNode(relation.identity());
            writeIri(writer, relationIri, prefix + ":temporalProfile", profileIri);
            writer.triple(
                TurtleWriter.iri(profileIri),
                TurtleWriter.prefixed("a"),
                TurtleWriter.prefixed(prefix + ":TemporalProfile")
            );
            writeLiteral(writer, profileIri, prefix + ":kind", profile.kind().name(), "temporal kind");
            writeLiteral(
                writer, profileIri, prefix + ":validity", profile.validity().name(), "temporal validity"
            );
            writeLiteral(
                writer,
                profileIri,
                prefix + ":validitySource",
                profile.validitySource().name(),
                "temporal validity source"
            );
            writeLiteral(
                writer,
                profileIri,
                prefix + ":defaultPrecision",
                profile.defaultPrecision().name(),
                "temporal default precision"
            );
            writer.typedLiteral(
                profileIri,
                TurtleWriter.prefixed(prefix + ":openEndedAllowed"),
                Boolean.toString(profile.openEndedAllowed()),
                XSD_BOOLEAN
            );
            writer.typedLiteral(
                profileIri,
                TurtleWriter.prefixed(prefix + ":unknownAllowed"),
                Boolean.toString(profile.unknownAllowed()),
                XSD_BOOLEAN
            );
            List<DocumentType> documentTypes = new ArrayList<>(profile.documentTypes());
            documentTypes.sort(Comparator.comparing(Enum::name));
            for (DocumentType documentType : documentTypes) {
                writeLiteral(
                    writer,
                    profileIri,
                    prefix + ":documentType",
                    documentType.name(),
                    "temporal document type"
                );
            }
        }

        writeLiteral(
            writer,
            relationIri,
            prefix + ":conflictPolicy",
            contract.conflictPolicy().name(),
            "relation conflict policy"
        );
    }

    private static void writeShacl(
        TurtleWriter writer,
        List<EntityView> entities,
        List<RelationView> relations,
        RdfExportOptions options,
        RdfIriEncoder encoder
    ) {
        for (EntityView entity : entities) {
            writer.triple(
                TurtleWriter.iri(entity.shaclIri()),
                TurtleWriter.prefixed("a"),
                TurtleWriter.prefixed("sh:NodeShape")
            );
            writeIri(writer, entity.shaclIri(), "sh:targetClass", entity.iri());

            for (EntityAttribute attribute : entity.attributes()) {
                String propertyShape = attribute.shaclIri();
                writeIri(writer, entity.shaclIri(), "sh:property", propertyShape);
                writer.triple(
                    TurtleWriter.iri(propertyShape),
                    TurtleWriter.prefixed("a"),
                    TurtleWriter.prefixed("sh:PropertyShape")
                );
                writeIri(writer, propertyShape, "sh:path", attribute.iri());

                String datatype = rangeType(attribute.property().type());
                if (datatype == null) {
                    writer.comment(
                        "LIST property " + attribute.iri()
                            + " is exported as a JSON array; no SHACL datatype is asserted."
                    );
                } else {
                    writer.triple(
                        TurtleWriter.iri(propertyShape),
                        TurtleWriter.prefixed("sh:datatype"),
                        TurtleWriter.prefixed(datatype)
                    );
                }
                writeAttributeConstraints(writer, propertyShape, attribute.property());
            }
        }

        writeRelationShapes(writer, entities, relations, options, encoder);
        writeDocumentShapes(writer, options, encoder);
    }

    private static void writeRelationShapes(
        TurtleWriter writer,
        List<EntityView> entities,
        List<RelationView> relations,
        RdfExportOptions options,
        RdfIriEncoder encoder
    ) {
        Map<String, EntityView> entitiesByIdentity = new TreeMap<>();
        for (EntityView entity : entities) {
            entitiesByIdentity.put(entity.identity(), entity);
        }

        for (RelationView relation : relations) {
            Map<String, SortedTargets> targetsBySource = new TreeMap<>();
            for (PatternView pattern : relation.patterns()) {
                targetsBySource
                    .computeIfAbsent(pattern.sourceIdentity(), key -> new SortedTargets())
                    .targets.add(pattern.targetIdentity());
            }
            OntologyRelationContract contract = relation.type().contract();
            if (targetsBySource.isEmpty()
                && contract != null
                && contract.domainTypes().size() == 1
                && !contract.rangeTypes().isEmpty()) {
                String source = Identity.identityId(contract.domainTypes().get(0));
                SortedTargets targets = targetsBySource.computeIfAbsent(
                    source, key -> new SortedTargets()
                );
                for (String rangeType : contract.rangeTypes()) {
                    targets.targets.add(Identity.identityId(rangeType));
                }
            }

            for (Map.Entry<String, SortedTargets> entry : targetsBySource.entrySet()) {
                EntityView source = entitiesByIdentity.get(entry.getKey());
                if (source == null || entry.getValue().targets.isEmpty()) {
                    continue;
                }
                String relationShape = encoder.shaclRelationNode(
                    entry.getKey(), relation.identity()
                );
                writeIri(writer, source.shaclIri(), "sh:property", relationShape);
                writer.triple(
                    TurtleWriter.iri(relationShape),
                    TurtleWriter.prefixed("a"),
                    TurtleWriter.prefixed("sh:PropertyShape")
                );
                writeIri(writer, relationShape, "sh:path", relation.iri());
                writer.triple(
                    TurtleWriter.iri(relationShape),
                    TurtleWriter.prefixed("sh:nodeKind"),
                    TurtleWriter.prefixed("sh:IRI")
                );

                List<String> targets = List.copyOf(entry.getValue().targets);
                if (targets.size() == 1) {
                    writeIri(
                        writer,
                        relationShape,
                        "sh:class",
                        encoder.entityClass(targets.get(0))
                    );
                } else {
                    List<TurtleWriter.Term> alternatives = new ArrayList<>(targets.size());
                    for (String target : targets) {
                        String targetShape = encoder.shaclRelationTargetNode(
                            entry.getKey(), relation.identity(), target
                        );
                        alternatives.add(TurtleWriter.iri(targetShape));
                        writer.triple(
                            TurtleWriter.iri(targetShape),
                            TurtleWriter.prefixed("a"),
                            TurtleWriter.prefixed("sh:NodeShape")
                        );
                        writeIri(
                            writer,
                            targetShape,
                            "sh:class",
                            encoder.entityClass(target)
                        );
                    }
                    writer.triple(
                        TurtleWriter.iri(relationShape),
                        TurtleWriter.prefixed("sh:or"),
                        TurtleWriter.list(alternatives)
                    );
                }

                int minCount = requiredSubjectMinCount(contract);
                if (minCount > 0) {
                    writer.typedLiteral(
                        relationShape,
                        TurtleWriter.prefixed("sh:minCount"),
                        Integer.toString(minCount),
                        XSD_INTEGER
                    );
                }
            }
        }
    }

    private static int requiredSubjectMinCount(OntologyRelationContract contract) {
        if (contract == null) {
            return 0;
        }
        for (OntologyRoleConstraint role : contract.roles()) {
            if (role.role().equals("SUBJECT") && role.minCount() > 0) {
                return role.minCount();
            }
        }
        return 0;
    }

    private static void writeDocumentShapes(
        TurtleWriter writer,
        RdfExportOptions options,
        RdfIriEncoder encoder
    ) {
        String prefix = options.prefix();
        String document = prefix + ":Document";
        String documentShape = encoder.shaclDocumentShape();
        String typeShape = encoder.shaclDocumentPropertyNode("documentType");
        String statusShape = encoder.shaclDocumentPropertyNode("documentStatus");
        String unknownShape = encoder.shaclDocumentPropertyNode("validityUnknown");
        String windowPathShape = encoder.shaclDocumentPropertyNode("inForceWindow");
        String windowShape = encoder.shaclDocumentPropertyNode("window");
        String windowFromShape = encoder.shaclDocumentPropertyNode("windowFrom");
        String windowToShape = encoder.shaclDocumentPropertyNode("windowTo");
        String windowOrderShape = encoder.shaclDocumentPropertyNode("windowOrder");
        String draftShape = encoder.shaclDocumentPropertyNode("draft");
        String effectiveShape = encoder.shaclDocumentPropertyNode("effective");
        String notEffectiveShape = encoder.shaclDocumentPropertyNode("notEffective");
        String hasWindowShape = encoder.shaclDocumentPropertyNode("hasWindow");
        String unknownTrueShape = encoder.shaclDocumentPropertyNode("unknownTrue");

        nodeShape(writer, documentShape);
        writeIri(writer, documentShape, "sh:property", typeShape);
        writeIri(writer, documentShape, "sh:property", statusShape);
        writeIri(writer, documentShape, "sh:property", unknownShape);
        writeIri(writer, documentShape, "sh:property", windowPathShape);
        writePrefixedIri(writer, documentShape, "sh:targetClass", prefix + ":Document");
        writer.triple(
            TurtleWriter.iri(documentShape),
            TurtleWriter.prefixed("sh:or"),
            TurtleWriter.list(List.of(
                TurtleWriter.iri(draftShape),
                TurtleWriter.iri(notEffectiveShape),
                TurtleWriter.iri(hasWindowShape),
                TurtleWriter.iri(unknownTrueShape)
            ))
        );

        literalPropertyShape(
            writer, typeShape, TurtleWriter.prefixed(prefix + ":documentType"),
            "xsd:string", true, true, documentTypeValues()
        );
        literalPropertyShape(
            writer, statusShape, TurtleWriter.prefixed(prefix + ":documentStatus"),
            "xsd:string", false, true, documentStatusValues()
        );
        writer.triple(
            TurtleWriter.iri(unknownShape),
            TurtleWriter.prefixed("a"),
            TurtleWriter.prefixed("sh:PropertyShape")
        );
        writePrefixedIri(writer, unknownShape, "sh:path", prefix + ":validityUnknown");
        writer.triple(
            TurtleWriter.iri(unknownShape),
            TurtleWriter.prefixed("sh:datatype"),
            TurtleWriter.prefixed("xsd:boolean")
        );
        writer.typedLiteral(
            unknownShape,
            TurtleWriter.prefixed("sh:maxCount"),
            "1",
            XSD_INTEGER
        );

        writer.triple(
            TurtleWriter.iri(windowPathShape),
            TurtleWriter.prefixed("a"),
            TurtleWriter.prefixed("sh:PropertyShape")
        );
        writePrefixedIri(writer, windowPathShape, "sh:path", prefix + ":inForceWindow");
        writeIri(writer, windowPathShape, "sh:node", windowShape);

        nodeShape(writer, windowShape);
        writeIri(writer, windowShape, "sh:property", windowFromShape);
        writeIri(writer, windowShape, "sh:property", windowToShape);
        writeIri(writer, windowShape, "sh:property", windowOrderShape);
        literalPropertyShape(
            writer, windowFromShape, TurtleWriter.prefixed(prefix + ":from"),
            "xsd:date", true, true, null
        );
        literalPropertyShape(
            writer, windowToShape, TurtleWriter.prefixed(prefix + ":to"),
            "xsd:date", true, true, null
        );
        writer.triple(
            TurtleWriter.iri(windowOrderShape),
            TurtleWriter.prefixed("a"),
            TurtleWriter.prefixed("sh:PropertyShape")
        );
        writePrefixedIri(writer, windowOrderShape, "sh:path", prefix + ":from");
        writePrefixedIri(writer, windowOrderShape, "sh:lessThan", prefix + ":to");

        nodeShape(writer, draftShape);
        propertyHasValue(
            writer, draftShape, TurtleWriter.prefixed(prefix + ":documentStatus"), "DRAFT", null
        );
        nodeShape(writer, effectiveShape);
        propertyHasValue(
            writer, effectiveShape, TurtleWriter.prefixed(prefix + ":documentStatus"), "EFFECTIVE", null
        );
        nodeShape(writer, notEffectiveShape);
        writer.triple(
            TurtleWriter.iri(notEffectiveShape),
            TurtleWriter.prefixed("sh:not"),
            TurtleWriter.iri(effectiveShape)
        );
        nodeShape(writer, hasWindowShape);
        addRequiredWindowProperty(writer, hasWindowShape, prefix, windowShape);
        nodeShape(writer, unknownTrueShape);
        propertyHasValue(
            writer, unknownTrueShape, TurtleWriter.prefixed(prefix + ":validityUnknown"),
            "true", XSD_BOOLEAN
        );
        writer.comment(
            "Provision-level validity is enforced by the application layer: a provision window "
                + "must fall inside its document window unless lg:overrideDocumentWindow is true, "
                + "in which case the override is surfaced for review. Core SHACL cannot compare "
                + "window endpoints across nodes, so this export omits a provision shape."
        );

        String eventShape = encoder.shaclDocumentEventShape();
        String eventTypeShape = encoder.shaclDocumentEventPropertyNode("eventType");
        String effectiveAtShape = encoder.shaclDocumentEventPropertyNode("effectiveAt");
        String publishShape = encoder.shaclDocumentEventPropertyNode("publish");
        String effectiveEventShape = encoder.shaclDocumentEventPropertyNode("effective");
        nodeShape(writer, eventShape);
        writePrefixedIri(writer, eventShape, "sh:targetClass", prefix + ":DocumentEvent");
        writeIri(writer, eventShape, "sh:property", eventTypeShape);
        writeIri(writer, eventShape, "sh:property", effectiveAtShape);
        literalPropertyShape(
            writer, eventTypeShape, TurtleWriter.prefixed(prefix + ":eventType"),
            "xsd:string", true, true, documentEventTypeValues()
        );
        literalPropertyShape(
            writer, effectiveAtShape, TurtleWriter.prefixed(prefix + ":effectiveAt"),
            "xsd:date", false, true, null
        );
        writer.triple(
            TurtleWriter.iri(eventShape),
            TurtleWriter.prefixed("sh:or"),
            TurtleWriter.list(List.of(
                TurtleWriter.iri(publishShape),
                TurtleWriter.iri(effectiveEventShape)
            ))
        );
        nodeShape(writer, publishShape);
        propertyHasValue(
            writer, publishShape, TurtleWriter.prefixed(prefix + ":eventType"), "PUBLISH", null
        );
        nodeShape(writer, effectiveEventShape);
        requiredProperty(
            writer, effectiveEventShape, TurtleWriter.prefixed(prefix + ":effectiveAt"),
            "xsd:date"
        );
    }

    private static void addRequiredWindowProperty(
        TurtleWriter writer,
        String shapeIri,
        String prefix,
        String windowShape
    ) {
        String propertyShape = shapeIri + "/property";
        writer.triple(
            TurtleWriter.iri(shapeIri),
            TurtleWriter.prefixed("sh:property"),
            TurtleWriter.iri(propertyShape)
        );
        writer.triple(
            TurtleWriter.iri(propertyShape),
            TurtleWriter.prefixed("a"),
            TurtleWriter.prefixed("sh:PropertyShape")
        );
        writePrefixedIri(writer, propertyShape, "sh:path", prefix + ":inForceWindow");
        writeIri(writer, propertyShape, "sh:node", windowShape);
        writer.typedLiteral(
            propertyShape,
            TurtleWriter.prefixed("sh:minCount"),
            "1",
            XSD_INTEGER
        );
    }

    private static void requiredProperty(
        TurtleWriter writer,
        String shapeIri,
        TurtleWriter.Term path,
        String datatype
    ) {
        String propertyShape = shapeIri + "/property";
        writer.triple(
            TurtleWriter.iri(shapeIri),
            TurtleWriter.prefixed("sh:property"),
            TurtleWriter.iri(propertyShape)
        );
        writer.triple(
            TurtleWriter.iri(propertyShape),
            TurtleWriter.prefixed("a"),
            TurtleWriter.prefixed("sh:PropertyShape")
        );
        writer.triple(
            TurtleWriter.iri(propertyShape),
            TurtleWriter.prefixed("sh:path"),
            path
        );
        writer.triple(
            TurtleWriter.iri(propertyShape),
            TurtleWriter.prefixed("sh:datatype"),
            TurtleWriter.prefixed(datatype)
        );
        writer.typedLiteral(
            propertyShape,
            TurtleWriter.prefixed("sh:minCount"),
            "1",
            XSD_INTEGER
        );
    }

    private static void nodeShape(TurtleWriter writer, String iri) {
        writer.triple(
            TurtleWriter.iri(iri),
            TurtleWriter.prefixed("a"),
            TurtleWriter.prefixed("sh:NodeShape")
        );
    }

    private static void propertyHasValue(
        TurtleWriter writer,
        String shapeIri,
        TurtleWriter.Term path,
        String value,
        String datatype
    ) {
        String propertyShape = shapeIri + "/property";
        writer.triple(
            TurtleWriter.iri(shapeIri),
            TurtleWriter.prefixed("sh:property"),
            TurtleWriter.iri(propertyShape)
        );
        writer.triple(
            TurtleWriter.iri(propertyShape),
            TurtleWriter.prefixed("a"),
            TurtleWriter.prefixed("sh:PropertyShape")
        );
        writer.triple(
            TurtleWriter.iri(propertyShape),
            TurtleWriter.prefixed("sh:path"),
            path
        );
        TurtleWriter.Term literal = datatype == null
            ? TurtleWriter.literal(value)
            : TurtleWriter.typedLiteral(value, datatype);
        writer.triple(
            TurtleWriter.iri(propertyShape),
            TurtleWriter.prefixed("sh:hasValue"),
            literal
        );
    }

    private static void writeConstraintExtensions(
        TurtleWriter writer,
        String prefix,
        String subjectIri,
        OntologyProperty property
    ) {
        PropertyConstraints constraints = property.constraints();
        if (constraints == null) {
            return;
        }
        if (constraints.required()) {
            writer.typedLiteral(
                subjectIri,
                TurtleWriter.prefixed(prefix + ":required"),
                "true",
                XSD_BOOLEAN
            );
        }
        writeIntegerConstraint(writer, subjectIri, prefix + ":minCount", constraints.minCount());
        writeIntegerConstraint(writer, subjectIri, prefix + ":maxCount", constraints.maxCount());
        if (constraints.unique()) {
            writer.comment(
                "Property " + property.name()
                    + " declares unique; uniqueness is enforced by the application layer, "
                    + "not by SHACL and not by this exchange document."
            );
            writer.typedLiteral(
                subjectIri,
                TurtleWriter.prefixed(prefix + ":unique"),
                "true",
                XSD_BOOLEAN
            );
        }
        for (String value : shaclEnumValues(property)) {
            writeLiteral(
                writer, subjectIri, prefix + ":enumValue", value, "enum constraint value");
        }
        if (constraints.unsatisfiable()) {
            writer.comment(
                "Property " + property.name()
                    + " has contradictory declarations; no value can satisfy them."
            );
            writer.typedLiteral(
                subjectIri,
                TurtleWriter.prefixed(prefix + ":unsatisfiable"),
                "true",
                XSD_BOOLEAN
            );
        }
        for (String pattern : constraints.patterns()) {
            writeLiteral(
                writer, subjectIri, prefix + ":pattern", pattern, "pattern constraint");
        }
        if (constraints.minValue() != null) {
            writer.typedLiteral(
                subjectIri,
                TurtleWriter.prefixed(prefix + ":minValue"),
                constraints.minValue().toPlainString(),
                XSD_DECIMAL
            );
        }
        if (constraints.maxValue() != null) {
            writer.typedLiteral(
                subjectIri,
                TurtleWriter.prefixed(prefix + ":maxValue"),
                constraints.maxValue().toPlainString(),
                XSD_DECIMAL
            );
        }
        if (constraints.minDate() != null) {
            writer.typedLiteral(
                subjectIri,
                TurtleWriter.prefixed(prefix + ":minDate"),
                constraints.minDate().toString(),
                XSD_DATE
            );
        }
        if (constraints.maxDate() != null) {
            writer.typedLiteral(
                subjectIri,
                TurtleWriter.prefixed(prefix + ":maxDate"),
                constraints.maxDate().toString(),
                XSD_DATE
            );
        }
        writeDefaultValue(writer, prefix, subjectIri, property);
    }

    private static void writeIntegerConstraint(
        TurtleWriter writer,
        String subjectIri,
        String predicate,
        Integer value
    ) {
        if (value == null) {
            return;
        }
        writer.typedLiteral(
            subjectIri,
            TurtleWriter.prefixed(predicate),
            Integer.toString(value),
            XSD_INTEGER
        );
    }

    private static void writeDefaultValue(
        TurtleWriter writer,
        String prefix,
        String subjectIri,
        OntologyProperty property
    ) {
        Object value = property.constraints().defaultValue();
        if (value == null) {
            return;
        }
        if (property.type() == OntologyPropertyType.LIST) {
            writer.comment(
                "Default value of property " + property.name()
                    + " is not exported for value type " + property.type() + "."
            );
            return;
        }
        String datatype = switch (property.type()) {
            case STRING -> null;
            case INTEGER -> XSD_INTEGER;
            case FLOAT -> XSD_DECIMAL;
            case BOOLEAN -> XSD_BOOLEAN;
            case DATE -> XSD_DATE;
            case LIST -> throw new IllegalStateException("LIST defaults are not exported");
        };
        TurtleWriter.Term predicate = TurtleWriter.prefixed(prefix + ":defaultValue");
        String lexical = datatype == null
            ? String.valueOf(value)
            : xsdLexical(value, datatype);
        if (datatype == null) {
            writer.literal(subjectIri, predicate, lexical);
            return;
        }
        writer.typedLiteral(subjectIri, predicate, lexical, datatype);
    }

    /**
     * Formats a Java value as a valid lexical form for the given XSD datatype.
     * Doubles would otherwise print as e.g. {@code 1.0E10}, which is not an
     * {@code xsd:decimal} and cannot be re-imported as one.
     */
    private static String xsdLexical(Object value, String datatype) {
        String text = String.valueOf(value);
        if (!XSD_DECIMAL.equals(datatype) && !XSD_INTEGER.equals(datatype)) {
            return text;
        }
        try {
            BigDecimal decimal = new BigDecimal(text).stripTrailingZeros();
            return decimal.scale() < 0
                ? decimal.setScale(0).toPlainString()
                : decimal.toPlainString();
        } catch (NumberFormatException exception) {
            return text;
        }
    }

    private static void writeAttributeConstraints(
        TurtleWriter writer,
        String propertyShape,
        OntologyProperty property
    ) {
        PropertyConstraints constraints = property.constraints();
        if (constraints == null) {
            return;
        }
        if (property.type() == OntologyPropertyType.LIST) {
            writer.comment(
                "LIST property " + property.name()
                    + " is a JSON array; SHACL value counts and patterns do not apply to array "
                    + "elements, so declared constraints are exported only as lg: extension terms."
            );
            return;
        }

        Integer minCount = constraints.minCount();
        if (minCount == null && constraints.required()) {
            minCount = 1;
        }
        if (minCount != null) {
            writer.typedLiteral(
                propertyShape,
                TurtleWriter.prefixed("sh:minCount"),
                Integer.toString(minCount),
                XSD_INTEGER
            );
        }
        if (constraints.maxCount() != null && constraints.maxCount() >= 0) {
            writer.typedLiteral(
                propertyShape,
                TurtleWriter.prefixed("sh:maxCount"),
                Integer.toString(constraints.maxCount()),
                XSD_INTEGER
            );
        }
        if (constraints.unsatisfiable()) {
            writer.comment(
                "Property " + property.name()
                    + " has contradictory declarations; sh:in () forbids every value."
            );
            writer.triple(
                TurtleWriter.iri(propertyShape),
                TurtleWriter.prefixed("sh:in"),
                writer.list(List.of())
            );
        }
        for (String pattern : constraints.patterns()) {
            String shaclPattern = shaclPattern(pattern);
            if (shaclPattern == null) {
                writer.comment(
                    "Pattern for property " + property.name()
                        + " uses Java-only regex syntax; it is exported only as an "
                        + "lg:pattern extension and omitted from sh:pattern."
                );
                continue;
            }
            writer.literal(
                propertyShape, TurtleWriter.prefixed("sh:pattern"), shaclPattern);
        }
        List<String> enumValues = shaclEnumValues(property);
        if (!enumValues.isEmpty()) {
            List<TurtleWriter.Term> values = new ArrayList<>(enumValues.size());
            for (String value : enumValues) {
                values.add(enumLiteral(value, property.type()));
            }
            writer.triple(
                TurtleWriter.iri(propertyShape),
                TurtleWriter.prefixed("sh:in"),
                TurtleWriter.list(values)
            );
        }
        if (constraints.minValue() != null) {
            writer.typedLiteral(
                propertyShape,
                TurtleWriter.prefixed("sh:minInclusive"),
                constraints.minValue().toPlainString(),
                XSD_DECIMAL
            );
        }
        if (constraints.maxValue() != null) {
            writer.typedLiteral(
                propertyShape,
                TurtleWriter.prefixed("sh:maxInclusive"),
                constraints.maxValue().toPlainString(),
                XSD_DECIMAL
            );
        }
        if (constraints.minDate() != null) {
            writer.typedLiteral(
                propertyShape,
                TurtleWriter.prefixed("sh:minInclusive"),
                constraints.minDate().toString(),
                XSD_DATE
            );
        }
        if (constraints.maxDate() != null) {
            writer.typedLiteral(
                propertyShape,
                TurtleWriter.prefixed("sh:maxInclusive"),
                constraints.maxDate().toString(),
                XSD_DATE
            );
        }
    }

    /**
     * Java enforces regex constraints with {@link java.util.regex.Matcher#matches()} (full match),
     * while SHACL {@code sh:pattern} uses SPARQL REGEX, which searches anywhere in the literal.
     * Anchoring keeps the two semantics aligned without changing the stored pattern. Every stored
     * pattern becomes its own {@code sh:pattern} triple: SHACL evaluates each declared parameter,
     * so all of them must match, which is exactly the constraint-set semantics of the model.
     *
     * <p>Returns {@code null} when the pattern uses syntax that is valid in Java but not in
     * SPARQL (XPath) regular expressions or would not mean the same there: group modifiers,
     * lookarounds, backreferences, possessive quantifiers, character-class operations and
     * Java-only escapes such as {@code \b}, {@code \Q} or {@code \z}, and the shorthand
     * classes whose Java and XML Schema definitions differ. Such patterns stay in
     * the {@code lg:pattern} extension so a round-trip through this exporter and importer
     * still enforces them.
     */
    private static String shaclPattern(String pattern) {
        if (!ShaclPatternPortability.isPortable(pattern)) {
            return null;
        }
        // XPath regex has no non-capturing groups; a plain group is equivalent here because
        // backreferences are rejected above, so no member can observe the capture.
        return "^(" + pattern + ")$";
    }

    /**
     * STRING values are trimmed before validation, so exporting the raw text would publish
     * {@code sh:in} members that admit a different set when the document is imported again.
     * Stripping keeps the exported RDF identical to the set the Java model enforces.
     */
    private static List<String> shaclEnumValues(OntologyProperty property) {
        PropertyConstraints constraints = property.constraints();
        if (constraints == null || constraints.enumValues() == null) {
            return List.of();
        }
        if (property.type() != OntologyPropertyType.STRING) {
            return constraints.enumValues();
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String value : constraints.enumValues()) {
            normalized.add(value.strip());
        }
        return List.copyOf(normalized);
    }

    private static TurtleWriter.Term enumLiteral(String value, OntologyPropertyType type) {
        return switch (type) {
            case STRING -> TurtleWriter.literal(value);
            case INTEGER -> TurtleWriter.typedLiteral(xsdLexical(value, XSD_INTEGER), XSD_INTEGER);
            case FLOAT -> TurtleWriter.typedLiteral(value, XSD_DOUBLE);
            case BOOLEAN -> TurtleWriter.typedLiteral(value, XSD_BOOLEAN);
            case DATE -> TurtleWriter.typedLiteral(value, XSD_DATE);
            case LIST -> throw new IllegalStateException("LIST enums are not exported as SHACL");
        };
    }

    private static void literalPropertyShape(
        TurtleWriter writer,
        String shapeIri,
        TurtleWriter.Term path,
        String datatype,
        boolean required,
        boolean single,
        List<String> allowedValues
    ) {
        writer.triple(
            TurtleWriter.iri(shapeIri),
            TurtleWriter.prefixed("a"),
            TurtleWriter.prefixed("sh:PropertyShape")
        );
        writer.triple(TurtleWriter.iri(shapeIri), TurtleWriter.prefixed("sh:path"), path);
        writer.triple(
            TurtleWriter.iri(shapeIri),
            TurtleWriter.prefixed("sh:datatype"),
            TurtleWriter.prefixed(datatype)
        );
        if (required) {
            writer.typedLiteral(
                shapeIri,
                TurtleWriter.prefixed("sh:minCount"),
                "1",
                XSD_INTEGER
            );
        }
        if (single) {
            writer.typedLiteral(
                shapeIri,
                TurtleWriter.prefixed("sh:maxCount"),
                "1",
                XSD_INTEGER
            );
        }
        if (allowedValues != null && !allowedValues.isEmpty()) {
            List<TurtleWriter.Term> values = new ArrayList<>(allowedValues.size());
            for (String value : allowedValues) {
                values.add(TurtleWriter.literal(value));
            }
            writer.triple(
                TurtleWriter.iri(shapeIri),
                TurtleWriter.prefixed("sh:in"),
                TurtleWriter.list(values)
            );
        }
    }

    private static List<String> documentTypeValues() {
        List<String> values = new ArrayList<>();
        for (DocumentType type : DocumentType.values()) {
            values.add(type.name());
        }
        return values;
    }

    private static List<String> documentStatusValues() {
        List<String> values = new ArrayList<>();
        for (DocumentStatus status : DocumentStatus.values()) {
            values.add(status.name());
        }
        return values;
    }

    private static List<String> documentEventTypeValues() {
        List<String> values = new ArrayList<>();
        for (DocumentEventType type : DocumentEventType.values()) {
            values.add(type.name());
        }
        return values;
    }

    private static final class SortedTargets {
        private final Set<String> targets = new TreeSet<>();
    }

    private static void writeBinding(
        TurtleWriter writer,
        RdfExportOptions options,
        RdfIriEncoder encoder,
        String ownerIri,
        SourceBinding binding
    ) {
        if (!options.includeSourceBindings() || binding == null) {
            return;
        }
        String node = encoder.sourceBindingNode(ownerIri);
        writeIri(writer, ownerIri, options.prefix() + ":sourceBinding", node);
        writer.triple(
            TurtleWriter.iri(node),
            TurtleWriter.prefixed("a"),
            TurtleWriter.prefixed(options.prefix() + ":SourceBinding")
        );
        if (binding.tableName() != null) {
            writeLiteral(
                writer, node, options.prefix() + ":tableName", binding.tableName(), "source tableName"
            );
        }
        if (binding.column() != null) {
            writeLiteral(
                writer, node, options.prefix() + ":column", binding.column(), "source column"
            );
        }
        if (binding.refTableName() != null) {
            writeLiteral(
                writer,
                node,
                options.prefix() + ":refTableName",
                binding.refTableName(),
                "source refTableName"
            );
        }
        if (binding.refColumn() != null) {
            writeLiteral(
                writer,
                node,
                options.prefix() + ":refColumn",
                binding.refColumn(),
                "source refColumn"
            );
        }
        if (binding.nullable() != null) {
            writer.typedLiteral(
                node,
                TurtleWriter.prefixed(options.prefix() + ":nullable"),
                binding.nullable().toString(),
                XSD_BOOLEAN
            );
        }
    }

    private static void writeLiteral(
        TurtleWriter writer,
        String subjectIri,
        String predicate,
        String value,
        String field
    ) {
        checkLiteral(value, field);
        writer.literal(subjectIri, TurtleWriter.prefixed(predicate), value);
    }

    private static void writeIri(
        TurtleWriter writer,
        String subjectIri,
        String predicate,
        String objectIri
    ) {
        checkIri(subjectIri, "subject IRI");
        checkIri(objectIri, "object IRI");
        writer.triple(
            TurtleWriter.iri(subjectIri),
            TurtleWriter.prefixed(predicate),
            TurtleWriter.iri(objectIri)
        );
    }

    private static void writePrefixedIri(
        TurtleWriter writer,
        String subjectIri,
        String predicate,
        String prefixedName
    ) {
        checkIri(subjectIri, "subject IRI");
        writer.triple(
            TurtleWriter.iri(subjectIri),
            TurtleWriter.prefixed(predicate),
            TurtleWriter.prefixed(prefixedName)
        );
    }

    private static String rangeType(OntologyPropertyType type) {
        return switch (type) {
            case STRING -> "xsd:string";
            case INTEGER -> "xsd:integer";
            case FLOAT -> "xsd:double";
            case BOOLEAN -> "xsd:boolean";
            case DATE -> "xsd:date";
            case LIST -> null;
        };
    }

    private static void checkIri(String iri, String field) {
        int length = RdfIriEncoder.utf8Length(iri);
        if (length > RdfIriEncoder.MAX_IRI_BYTES) {
            throw new OntologyRdfExportException(
                field + " exceeds " + RdfIriEncoder.MAX_IRI_BYTES
                    + " UTF-8 bytes (" + length + "): " + abbreviate(iri)
            );
        }
    }

    private static void checkLiteral(String value, String field) {
        int length = RdfIriEncoder.utf8Length(value);
        if (length > MAX_LITERAL_BYTES) {
            throw new OntologyRdfExportException(
                field + " exceeds " + MAX_LITERAL_BYTES
                    + " UTF-8 bytes (" + length + "): " + abbreviate(value)
            );
        }
    }

    private static String abbreviate(String value) {
        return value.length() <= 128 ? value : value.substring(0, 128) + "...";
    }

    // ------------------------------------------------------------------
    // Internal model
    // ------------------------------------------------------------------

    private record EntityView(
        String identity,
        OntologyEntityType type,
        String iri,
        String shaclIri,
        List<EntityAttribute> attributes
    ) {}

    private record EntityAttribute(
        String ownerIdentity,
        String propertyIdentity,
        OntologyProperty property,
        String iri,
        String shaclIri
    ) {}

    private record RelationView(
        String identity,
        OntologyRelationType type,
        String iri,
        List<PatternView> patterns,
        List<RelationAttribute> attributes
    ) {}

    private record RelationAttribute(
        String ownerIdentity,
        String propertyIdentity,
        OntologyProperty property,
        String iri
    ) {}

    private record PatternView(
        String sourceIdentity,
        String targetIdentity,
        String nodeIri,
        String sourceClassIri,
        String targetClassIri
    ) {}
}
