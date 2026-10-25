package io.github.lightrag.rdf;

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
import io.github.lightrag.ontology.PropertyConstraintValidator;
import io.github.lightrag.ontology.SourceBinding;
import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValidityRequirement;
import io.github.lightrag.temporal.ValiditySource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class OntologyRdfImporterTest {

    static final String TTL_FIXTURE = """
        @prefix : <https://example.com/onto#> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
        @prefix lg: <https://example.com/lg#> .

        <https://example.com/onto> a owl:Ontology ;
            owl:versionInfo "2.0" ;
            lg:definitionHash "abc123" .

        :Person a owl:Class ; rdfs:label "Person" ; rdfs:comment "A person" .
        :Organization a owl:Class ; rdfs:label "Organization" .

        :worksFor a owl:ObjectProperty ; rdfs:label "works for" ;
            rdfs:domain :Person ; rdfs:range :Organization .

        :knows a owl:ObjectProperty ; rdfs:label "knows" ;
            lg:relationPattern [ lg:sourceClass :Person ; lg:targetClass :Person ] ,
                                [ lg:sourceClass :Person ; lg:targetClass :Organization ] .

        :name a owl:DatatypeProperty ; rdfs:label "name" ; lg:owner :Person ;
            rdfs:domain :Person ; rdfs:range xsd:string ;
            lg:sourceBinding [ a lg:SourceBinding ; lg:tableName "person" ; lg:column "name" ] .

        :age a owl:DatatypeProperty ; rdfs:label "age" ; rdfs:domain :Person ;
            rdfs:range xsd:integer .

        :skill a owl:DatatypeProperty ; rdfs:label "skill" ; lg:valueType "LIST" ;
            rdfs:domain [ owl:unionOf ( :Person :Organization ) ] .

        :since a lg:RelationAttribute ; lg:owner :worksFor ; lg:attributeName "since" ;
            lg:valueType "date" ; lg:description "Start date" .
        """;

    static final String RDFXML_FIXTURE = """
        <?xml version="1.0" encoding="UTF-8"?>
        <rdf:RDF
            xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
            xmlns:rdfs="http://www.w3.org/2000/01/rdf-schema#"
            xmlns:owl="http://www.w3.org/2002/07/owl#"
            xmlns:xsd="http://www.w3.org/2001/XMLSchema#">
          <owl:Class rdf:about="https://example.com/onto#Company">
            <rdfs:label>Company</rdfs:label>
          </owl:Class>
          <owl:ObjectProperty rdf:about="https://example.com/onto#employs">
            <rdfs:label>employs</rdfs:label>
            <rdfs:domain rdf:resource="https://example.com/onto#Company"/>
            <rdfs:range rdf:resource="https://example.com/onto#Company"/>
          </owl:ObjectProperty>
          <owl:DatatypeProperty rdf:about="https://example.com/onto#founded">
            <rdfs:label>founded</rdfs:label>
            <rdfs:domain rdf:resource="https://example.com/onto#Company"/>
            <rdfs:range rdf:resource="http://www.w3.org/2001/XMLSchema#date"/>
          </owl:DatatypeProperty>
        </rdf:RDF>
        """;

    static final String JSONLD_FIXTURE = """
        {
          "@context": {
            "owl": "http://www.w3.org/2002/07/owl#",
            "rdfs": "http://www.w3.org/2000/01/rdf-schema#",
            "xsd": "http://www.w3.org/2001/XMLSchema#",
            "lg": "https://example.com/lg#",
            "onto": "https://example.com/onto#"
          },
          "@graph": [
            {
              "@id": "onto:Person",
              "@type": "owl:Class",
              "rdfs:label": "Person"
            },
            {
              "@id": "onto:knows",
              "@type": "owl:ObjectProperty",
              "rdfs:label": "knows",
              "rdfs:domain": { "@id": "onto:Person" },
              "rdfs:range": { "@id": "onto:Person" }
            },
            {
              "@id": "onto:name",
              "@type": "owl:DatatypeProperty",
              "rdfs:label": "name",
              "lg:owner": { "@id": "onto:Person" },
              "rdfs:range": { "@id": "xsd:string" }
            }
          ]
        }
        """;

    @Test
    void importsTurtleOntology() {
        ImportResult result = OntologyRdfImporter.importOntology(TTL_FIXTURE);

        Ontology ontology = result.ontology();
        assertThat(ontology.version()).isEqualTo("2.0");
        assertThat(ontology.metadata()).containsEntry("definitionHash", "abc123");
        assertThat(ontology.entityTypes())
            .extracting(OntologyEntityType::label)
            .containsExactly("Organization", "Person");

        OntologyEntityType organization = ontology.entityTypes().get(0);
        assertThat(organization.properties())
            .extracting(OntologyProperty::name, OntologyProperty::type)
            .containsExactly(tuple("skill", OntologyPropertyType.LIST));

        OntologyEntityType person = ontology.entityTypes().get(1);
        assertThat(person.description()).isEqualTo("A person");
        assertThat(person.properties())
            .extracting(OntologyProperty::name, OntologyProperty::type)
            .containsExactly(
                tuple("age", OntologyPropertyType.INTEGER),
                tuple("name", OntologyPropertyType.STRING),
                tuple("skill", OntologyPropertyType.LIST)
            );
        assertThat(person.properties().get(1).sourceBinding())
            .isEqualTo(new SourceBinding("person", "name", null, null, null));

        assertThat(ontology.relationTypes())
            .extracting(OntologyRelationType::label)
            .containsExactly("knows", "works for");

        OntologyRelationType knows = ontology.relationTypes().get(0);
        assertThat(knows.patterns()).containsExactly(
            new OntologyPattern("Person", "Organization"),
            new OntologyPattern("Person", "Person")
        );

        OntologyRelationType worksFor = ontology.relationTypes().get(1);
        assertThat(worksFor.patterns())
            .containsExactly(new OntologyPattern("Person", "Organization"));
        assertThat(worksFor.properties())
            .extracting(OntologyProperty::name, OntologyProperty::type, OntologyProperty::description)
            .containsExactly(tuple("since", OntologyPropertyType.DATE, "Start date"));

        assertThat(result.warnings()).isEmpty();
        assertThat(result.stats()).isEqualTo(
            new ImportResult.ImportStats(47, 2, 2, 5, 3, 1, 0)
        );
    }

    @Test
    void importsRdfXmlOntology() {
        ImportResult result = OntologyRdfImporter.importOntology(RDFXML_FIXTURE);

        Ontology ontology = result.ontology();
        assertThat(ontology.entityTypes())
            .extracting(OntologyEntityType::label)
            .containsExactly("Company");
        assertThat(ontology.entityTypes().get(0).properties())
            .extracting(OntologyProperty::name, OntologyProperty::type)
            .containsExactly(tuple("founded", OntologyPropertyType.DATE));
        assertThat(ontology.relationTypes())
            .extracting(OntologyRelationType::label)
            .containsExactly("employs");
        assertThat(ontology.relationTypes().get(0).patterns())
            .containsExactly(new OntologyPattern("Company", "Company"));
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void importsJsonLdWithInlineContext() {
        ImportResult result = OntologyRdfImporter.importOntology(JSONLD_FIXTURE);

        Ontology ontology = result.ontology();
        assertThat(ontology.entityTypes())
            .extracting(OntologyEntityType::label)
            .containsExactly("Person");
        assertThat(ontology.entityTypes().get(0).properties())
            .extracting(OntologyProperty::name, OntologyProperty::type)
            .containsExactly(tuple("name", OntologyPropertyType.STRING));
        assertThat(ontology.relationTypes())
            .extracting(OntologyRelationType::label)
            .containsExactly("knows");
        assertThat(ontology.relationTypes().get(0).patterns())
            .containsExactly(new OntologyPattern("Person", "Person"));
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void autoDetectsAllSupportedFormats() {
        assertThat(OntologyRdfImporter.importOntology(TTL_FIXTURE)
            .ontology()
            .entityTypes())
            .hasSize(2);
        assertThat(OntologyRdfImporter.importOntology(RDFXML_FIXTURE)
            .ontology()
            .entityTypes())
            .hasSize(1);
        assertThat(OntologyRdfImporter.importOntology(JSONLD_FIXTURE)
            .ontology()
            .entityTypes())
            .hasSize(1);
    }

    @Test
    void stripsUtf8ByteOrderMark() {
        ImportResult result = OntologyRdfImporter.importOntology("\uFEFF" + JSONLD_FIXTURE);

        assertThat(result.ontology().entityTypes()).hasSize(1);
    }

    @Test
    void explicitFormatIsHonoured() {
        RdfImportOptions turtle = RdfImportOptions.builder().format(RdfImportFormat.TURTLE).build();
        assertThat(OntologyRdfImporter.importOntology(TTL_FIXTURE, turtle)
            .ontology()
            .entityTypes())
            .hasSize(2);

        RdfImportOptions jsonLd = RdfImportOptions.builder().format(RdfImportFormat.JSONLD).build();
        assertThat(OntologyRdfImporter.importOntology(JSONLD_FIXTURE, jsonLd)
            .ontology()
            .entityTypes())
            .hasSize(1);
    }

    @Test
    void sourceBindingsCanBeDisabled() {
        RdfImportOptions options = RdfImportOptions.builder()
            .includeSourceBindings(false)
            .build();
        ImportResult result = OntologyRdfImporter.importOntology(TTL_FIXTURE, options);

        OntologyProperty name = result.ontology().entityTypes().get(1).properties().get(1);
        assertThat(name.name()).isEqualTo("name");
        assertThat(name.sourceBinding()).isNull();
        assertThat(result.stats().sourceBindings()).isZero();
    }

    @Test
    void percentDecodesIriLocalNames() {
        String ttl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix lg: <https://example.com/lg#> .

            <https://example.com/onto#Person> a owl:Class ; rdfs:label "Person" .
            <https://example.com/onto#M%20y%20Class> a owl:Class .
            <https://example.com/onto#%E4%B8%AD%E6%96%87> a owl:Class .
            <https://example.com/onto#a%20b> a owl:DatatypeProperty ;
                lg:owner <https://example.com/onto#Person> .
            """;

        ImportResult result = OntologyRdfImporter.importOntology(ttl);

        assertThat(result.ontology().entityTypes())
            .extracting(OntologyEntityType::label)
            .containsExactly("M y Class", "Person", "中文");
        assertThat(result.ontology().entityTypes().get(1).properties())
            .extracting(OntologyProperty::name)
            .containsExactly("a b");
    }

    @Test
    void standardVocabularyIsNotImported() {
        String ttl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

            <http://www.w3.org/2002/07/owl#Thing> a owl:Class, rdfs:Class .
            <https://example.com/onto#Person> a owl:Class ; rdfs:label "Person" .
            <https://example.com/onto#p> a owl:DatatypeProperty ; rdfs:label "p" ;
                rdfs:domain <http://www.w3.org/2002/07/owl#Thing> .
            """;

        ImportResult result = OntologyRdfImporter.importOntology(ttl);

        assertThat(result.ontology().entityTypes())
            .extracting(OntologyEntityType::label)
            .containsExactly("Person");
        assertThat(result.ontology().entityTypes().get(0).properties()).isEmpty();
        assertThat(result.warnings())
            .anyMatch(warning -> warning.contains("is not a declared owl:Class"));
    }

    @Test
    void entityAndRelationMayShareALabel() {
        String ttl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

            <https://example.com/onto#PersonEntity> a owl:Class ; rdfs:label "Person" .
            <https://example.com/onto#PersonRelation> a owl:ObjectProperty ; rdfs:label "Person" .
            """;

        ImportResult result = OntologyRdfImporter.importOntology(ttl);

        assertThat(result.ontology().entityTypes())
            .extracting(OntologyEntityType::label)
            .containsExactly("Person");
        assertThat(result.ontology().relationTypes())
            .extracting(OntologyRelationType::label)
            .containsExactly("Person");
    }

    @Test
    void objectPropertyWithoutDomainOrRangeHasNoPatterns() {
        String ttl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

            <https://example.com/onto#relatedTo> a owl:ObjectProperty ;
                rdfs:label "related to" .
            """;

        ImportResult result = OntologyRdfImporter.importOntology(ttl);

        assertThat(result.ontology().relationTypes()).hasSize(1);
        assertThat(result.ontology().relationTypes().get(0).patterns()).isEmpty();
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void duplicateEntityIdentityFailsClosed() {
        String ttl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

            <https://example.com/onto#A> a owl:Class ; rdfs:label "Person" .
            <https://example.com/onto#B> a owl:Class ; rdfs:label "person" .
            """;

        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(ttl))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("Duplicate entity identity");
    }

    @Test
    void duplicateRelationIdentityFailsClosed() {
        String ttl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

            <https://example.com/onto#a> a owl:ObjectProperty ; rdfs:label "knows" .
            <https://example.com/onto#b> a owl:ObjectProperty ; rdfs:label "KNOWS" .
            """;

        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(ttl))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("Duplicate relation identity");
    }

    @Test
    void emptyDocumentProducesAnEmptyOntologyWithAWarning() {
        ImportResult result = OntologyRdfImporter.importOntology("");

        assertThat(result.ontology().entityTypes()).isEmpty();
        assertThat(result.ontology().relationTypes()).isEmpty();
        assertThat(result.warnings())
            .contains("The RDF document contained no statements.");
    }

    @Test
    void unknownAxiomsAreWarnedAboutOrSilentlyIgnored() {
        String ttl = """
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .

            <https://example.com/onto#Person> a owl:Class ; rdfs:label "Person" .
            <https://example.com/onto#Person> rdfs:subClassOf <https://example.com/onto#Thing> .
            <https://example.com/ontology> a owl:Ontology ;
                owl:imports <https://example.com/imported> .
            <https://example.com/shape> a sh:NodeShape .
            """;

        ImportResult warned = OntologyRdfImporter.importOntology(
            ttl,
            RdfImportOptions.builder().allowUnknownAxioms(true).build()
        );
        assertThat(warned.warnings())
            .anyMatch(w -> w.contains("references undeclared parent"));
        assertThat(warned.warnings())
            .anyMatch(w -> w.contains("owl:imports") && w.contains("is never followed"));
        assertThat(warned.warnings())
            .anyMatch(w -> w.startsWith("UNSUPPORTED_CONSTRUCT:") && w.contains("NodeShape"));
        assertThat(warned.stats().ignoredAxiomStatements()).isZero();
        assertThat(warned.warnings()).isSorted();

        ImportResult silent = OntologyRdfImporter.importOntology(
            ttl,
            RdfImportOptions.builder().allowUnknownAxioms(false).build()
        );
        // Supported constructs stay silent; unsupported constructs are always
        // reported regardless of allowUnknownAxioms.
        assertThat(silent.warnings())
            .noneMatch(w -> w.contains("Ignored unsupported"))
            .anyMatch(w -> w.contains("is never followed"))
            .anyMatch(w -> w.startsWith("UNSUPPORTED_CONSTRUCT:") && w.contains("NodeShape"));
    }

    @Test
    void importsSubClassOfAbstractionAndReportsInheritanceProblems() {
        String ttl = """
            @prefix : <https://example.com/onto#> .
            @prefix lg: <https://example.com/lg#> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

            :Agent a owl:Class ; rdfs:label "Agent" ; lg:abstract true .
            :Person a owl:Class ; rdfs:label "Person" ; rdfs:subClassOf :Agent .
            :Employee a owl:Class ; rdfs:label "Employee" ;
                rdfs:subClassOf :Person, :Missing .
            """;

        ImportResult result = importWithExtensionNamespace(ttl);

        assertThat(entity(result.ontology(), "Agent").abstractType()).isTrue();
        assertThat(entity(result.ontology(), "Agent").parentTypes()).isEmpty();
        assertThat(entity(result.ontology(), "Person").parentTypes()).containsExactly("Agent");
        assertThat(entity(result.ontology(), "Employee").parentTypes()).containsExactly("Person");
        assertThat(result.warnings()).anyMatch(w -> w.contains("undeclared parent"));

        String cyclic = """
            @prefix : <https://example.com/onto#> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

            :A a owl:Class ; rdfs:label "A" ; rdfs:subClassOf :B .
            :B a owl:Class ; rdfs:label "B" ; rdfs:subClassOf :A .
            """;

        ImportResult cycle = importWithExtensionNamespace(cyclic);

        assertThat(cycle.warnings())
            .anyMatch(w -> w.contains("Inheritance cycle detected"));
    }

    @Test
    void importsRelationContractVocabularyAndSymmetricPropertyType() {
        String ttl = """
            @prefix : <https://example.com/onto#> .
            @prefix lg: <https://example.com/lg#> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

            :Person a owl:Class ; rdfs:label "Person" .
            :Organization a owl:Class ; rdfs:label "Organization" .

            :worksAt a owl:ObjectProperty, owl:SymmetricProperty ;
                rdfs:label "works at" ;
                lg:directionality "SYMMETRIC" ;
                lg:domainType :Person ;
                lg:rangeType :Organization ;
                lg:role [ a lg:RoleConstraint ; lg:roleName "SUBJECT" ;
                          lg:minCount 1 ; lg:maxCount 1 ; lg:allowedType :Person ] ,
                        [ a lg:RoleConstraint ; lg:roleName "OBJECT" ;
                          lg:minCount 1 ; lg:maxCount 1 ; lg:allowedType :Organization ] ;
                lg:cardinality [ a lg:Cardinality ; lg:keyRole "SUBJECT" ;
                                 lg:maxCount 1 ; lg:perTimePoint true ] ;
                lg:temporalProfile [ a lg:TemporalProfile ; lg:kind "STATE_WINDOW" ;
                                     lg:validity "REQUIRED" ; lg:validitySource "DOCUMENT_ONLY" ;
                                     lg:defaultPrecision "DAY" ; lg:openEndedAllowed true ;
                                     lg:unknownAllowed false ; lg:documentType "LAW" ] ;
                lg:conflictPolicy "PREFER_LATER" .
            """;

        OntologyRelationType relation = relation(
            importWithExtensionNamespace(ttl).ontology(), "works at"
        );
        OntologyRelationContract contract = relation.contract();

        assertThat(contract).isNotNull();
        assertThat(contract.directionality()).isEqualTo(Directionality.SYMMETRIC);
        assertThat(contract.domainTypes()).containsExactly("Person");
        assertThat(contract.rangeTypes()).containsExactly("Organization");
        assertThat(contract.roles())
            .extracting(
                OntologyRoleConstraint::role,
                OntologyRoleConstraint::minCount,
                OntologyRoleConstraint::maxCount,
                OntologyRoleConstraint::entityTypes
            )
            .containsExactly(
                tuple("OBJECT", 1, 1, List.of("Organization")),
                tuple("SUBJECT", 1, 1, List.of("Person"))
            );
        assertThat(contract.cardinality())
            .isEqualTo(new OntologyCardinality(Set.of("SUBJECT"), 1, true));
        assertThat(contract.temporalProfile().kind()).isEqualTo(TemporalProfileKind.STATE_WINDOW);
        assertThat(contract.temporalProfile().validity()).isEqualTo(ValidityRequirement.REQUIRED);
        assertThat(contract.temporalProfile().defaultPrecision()).isEqualTo(TimePrecision.DAY);
        assertThat(contract.temporalProfile().validitySource()).isEqualTo(ValiditySource.DOCUMENT_ONLY);
        assertThat(contract.temporalProfile().documentTypes()).containsExactly(DocumentType.LAW);
        assertThat(contract.temporalProfile().openEndedAllowed()).isTrue();
        assertThat(contract.temporalProfile().unknownAllowed()).isFalse();
        assertThat(contract.conflictPolicy()).isEqualTo(OntologyConflictPolicy.PREFER_LATER);
    }

    @Test
    void symmetricPropertyAndDirectionalityConflictFailsClosed() {
        String ttl = """
            @prefix : <https://example.com/onto#> .
            @prefix lg: <https://example.com/lg#> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .

            :knows a owl:ObjectProperty, owl:SymmetricProperty ;
                rdfs:label "knows" ; lg:directionality "DIRECTED" .
            """;

        assertThatThrownBy(() -> importWithExtensionNamespace(ttl))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("owl:SymmetricProperty");
    }

    @Test
    void importsSupportedShaclHintsAndCountsAsConstraints() {
        String ttl = """
            @prefix : <https://example.com/onto#> .
            @prefix lg: <https://example.com/lg#> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .

            :Person a owl:Class ; rdfs:label "Person" .
            :name a owl:DatatypeProperty ; rdfs:label "name" ; lg:owner :Person .
            :knows a owl:ObjectProperty ; rdfs:label "knows" .

            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :name ; sh:datatype xsd:string ;
                              sh:minCount 1 ; sh:maxCount 1 ] ,
                            [ sh:path :knows ; sh:class :Person ; sh:nodeKind sh:IRI ] .
            """;

        ImportResult result = importWithExtensionNamespace(ttl);
        OntologyEntityType person = entity(result.ontology(), "Person");
        OntologyProperty name = person.properties().get(0);

        assertThat(name.name()).isEqualTo("name");
        assertThat(name.type()).isEqualTo(OntologyPropertyType.STRING);
        assertThat(name.constraints()).isNotNull();
        assertThat(name.constraints().required()).isTrue();
        assertThat(name.constraints().minCount()).isNull();
        assertThat(name.constraints().maxCount()).isEqualTo(1);
        assertThat(relation(result.ontology(), "knows").patterns())
            .extracting(OntologyPattern::sourceLabel, OntologyPattern::targetLabel)
            .containsExactly(tuple("Person", "Person"));
        assertThat(result.warnings())
            .noneMatch(w -> w.contains("sh:minCount"))
            .noneMatch(w -> w.contains("sh:maxCount"));
    }

    @Test
    void importsShaclValueConstraintsIntoPropertyDeclarations() {
        String ttl = """
            @prefix : <https://example.com/onto#> .
            @prefix lg: <https://example.com/lg#> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .

            :Person a owl:Class ; rdfs:label "Person" .
            :status a owl:DatatypeProperty ; rdfs:label "status" ; lg:owner :Person .
            :score a owl:DatatypeProperty ; rdfs:label "score" ; lg:owner :Person .
            :joined a owl:DatatypeProperty ; rdfs:label "joined" ; lg:owner :Person .

            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :status ; sh:datatype xsd:string ;
                              sh:minCount 1 ; sh:maxCount 1 ;
                              sh:pattern "^[A-Z]+$" ;
                              sh:in ( "ACTIVE" "INACTIVE" ) ] ,
                            [ sh:path :score ; sh:datatype xsd:integer ;
                              sh:minInclusive 1 ; sh:maxInclusive 10 ] ,
                            [ sh:path :joined ; sh:datatype xsd:date ;
                              sh:minInclusive "2020-01-01"^^xsd:date ;
                              sh:maxInclusive "2024-12-31"^^xsd:date ] .
            """;

        OntologyEntityType person = entity(importWithExtensionNamespace(ttl).ontology(), "Person");

        OntologyProperty status = person.properties().stream()
            .filter(property -> property.name().equals("status"))
            .findFirst()
            .orElseThrow();
        assertThat(status.constraints().required()).isTrue();
        assertThat(status.constraints().maxCount()).isEqualTo(1);
        assertThat(status.constraints().patterns())
            .containsExactly("(?s:.*)(?:^[A-Z]+\\z)(?s:.*)");
        assertThat(status.constraints().enumValues()).containsExactly("ACTIVE", "INACTIVE");

        OntologyProperty score = person.properties().stream()
            .filter(property -> property.name().equals("score"))
            .findFirst()
            .orElseThrow();
        assertThat(score.constraints().minValue()).isEqualByComparingTo("1");
        assertThat(score.constraints().maxValue()).isEqualByComparingTo("10");

        OntologyProperty joined = person.properties().stream()
            .filter(property -> property.name().equals("joined"))
            .findFirst()
            .orElseThrow();
        assertThat(joined.constraints().minDate())
            .isEqualTo(java.time.LocalDate.parse("2020-01-01"));
        assertThat(joined.constraints().maxDate())
            .isEqualTo(java.time.LocalDate.parse("2024-12-31"));
    }

    @Test
    void importsExtensionConstraintTermsAndDefaultValue() {
        String ttl = """
            @prefix : <https://example.com/onto#> .
            @prefix lg: <https://example.com/lg#> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .

            :Person a owl:Class ; rdfs:label "Person" .
            :priority a owl:DatatypeProperty ; rdfs:label "priority" ; lg:owner :Person ;
                rdfs:range xsd:integer ;
                lg:required true ; lg:unique true ; lg:maxCount 1 ;
                lg:minValue 1 ; lg:maxValue 5 ; lg:defaultValue 3 .
            """;

        OntologyEntityType person = entity(importWithExtensionNamespace(ttl).ontology(), "Person");
        OntologyProperty priority = person.properties().get(0);

        assertThat(priority.constraints().required()).isTrue();
        assertThat(priority.constraints().unique()).isTrue();
        assertThat(priority.constraints().maxCount()).isEqualTo(1);
        assertThat(priority.constraints().minValue()).isEqualByComparingTo("1");
        assertThat(priority.constraints().maxValue()).isEqualByComparingTo("5");
        assertThat(priority.constraints().defaultValue()).isEqualTo(3L);
    }

    @Test
    void reportsImportsRestrictionsInverseAndSparqlAsUnsupported() {
        String ttl = """
            @prefix : <https://example.com/onto#> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .

            :Person a owl:Class ; rdfs:label "Person" .
            :knows a owl:ObjectProperty ; rdfs:label "knows" ; owl:inverseOf :knownBy .
            :knownBy a owl:ObjectProperty ; rdfs:label "knownBy" .
            :restriction a owl:Restriction ;
                owl:onProperty :knows ; owl:minCardinality 1 .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:sparql [ a sh:SPARQLConstraint ] .
            """;

        ImportResult result = OntologyRdfImporter.importOntology(ttl);

        assertThat(result.warnings())
            .anyMatch(w -> w.startsWith("UNSUPPORTED_CONSTRUCT:")
                && w.contains("owl:inverseOf"))
            .anyMatch(w -> w.startsWith("UNSUPPORTED_CONSTRUCT:")
                && w.contains("owl:minCardinality"))
            .anyMatch(w -> w.startsWith("UNSUPPORTED_CONSTRUCT:")
                && w.contains("SHACL-SPARQL"));
    }

    @Test
    void resultIsDeterministic() {
        ImportResult first = OntologyRdfImporter.importOntology(TTL_FIXTURE);
        ImportResult second = OntologyRdfImporter.importOntology(TTL_FIXTURE);

        assertThat(second.ontology()).isEqualTo(first.ontology());
        assertThat(second.warnings()).isEqualTo(first.warnings());
        assertThat(second.stats()).isEqualTo(first.stats());
    }

    @Test
    void nonPortableWordPatternKeepsTheShaclTwinSoUnderscoreStaysRejected() {
        String ttl = """
            @prefix : <https://example.com/onto#> .
            @prefix lg: <https://example.com/lg#> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .

            :Person a owl:Class ; rdfs:label "Person" .
            :code a owl:DatatypeProperty ; rdfs:label "code" ; lg:owner :Person ;
                lg:pattern "\\\\w" .

            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :code ; sh:datatype xsd:string ;
                              sh:pattern "^(\\\\w)$" ] .
            """;

        OntologyProperty code = entity(importWithExtensionNamespace(ttl).ontology(), "Person")
            .properties().stream()
            .filter(property -> property.name().equals("code"))
            .findFirst()
            .orElseThrow();

        // Java \w admits '_' while XPath \w does not, so neither constraint is redundant.
        assertThat(code.constraints().patterns())
            .hasSize(2)
            .contains("\\w")
            .anyMatch(pattern -> pattern.contains("[^\\p{P}\\p{Z}\\p{C}]"));
        assertThat(PropertyConstraintValidator.violation(code, "_")).isPresent();
        assertThat(PropertyConstraintValidator.violation(code, "a")).isEmpty();
    }

    @Test
    void nonPortableDigitClassKeepsTheShaclTwinSoUnicodeDigitsStayRejected() {
        String ttl = """
            @prefix : <https://example.com/onto#> .
            @prefix lg: <https://example.com/lg#> .
            @prefix owl: <http://www.w3.org/2002/07/owl#> .
            @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .

            :Person a owl:Class ; rdfs:label "Person" .
            :code a owl:DatatypeProperty ; rdfs:label "code" ; lg:owner :Person ;
                lg:pattern "\\\\D" .

            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :code ; sh:datatype xsd:string ;
                              sh:pattern "^(\\\\D)$" ] .
            """;

        OntologyProperty code = entity(importWithExtensionNamespace(ttl).ontology(), "Person")
            .properties().stream()
            .filter(property -> property.name().equals("code"))
            .findFirst()
            .orElseThrow();

        // Java \D means "not [0-9]"; XPath \D excludes every Unicode decimal digit.
        assertThat(code.constraints().patterns())
            .hasSize(2)
            .contains("\\D")
            .anyMatch(pattern -> pattern.contains("\\P{Nd}"));
        assertThat(PropertyConstraintValidator.violation(code, "\u0661")).isPresent();
        assertThat(PropertyConstraintValidator.violation(code, "a")).isEmpty();
    }

    private static ImportResult importWithExtensionNamespace(String ttl) {
        return OntologyRdfImporter.importOntology(
            ttl,
            RdfImportOptions.builder()
                .extensionNamespace("https://example.com/lg#")
                .build()
        );
    }

    private static OntologyEntityType entity(Ontology ontology, String label) {
        return ontology.entityTypes().stream()
            .filter(type -> type.label().equals(label))
            .findFirst()
            .orElseThrow(() -> new AssertionError("Missing entity type: " + label));
    }

    private static OntologyRelationType relation(Ontology ontology, String label) {
        return ontology.relationTypes().stream()
            .filter(type -> type.label().equals(label))
            .findFirst()
            .orElseThrow(() -> new AssertionError("Missing relation type: " + label));
    }
}
