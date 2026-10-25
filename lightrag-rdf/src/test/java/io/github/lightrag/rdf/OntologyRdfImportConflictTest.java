package io.github.lightrag.rdf;

import io.github.lightrag.ontology.Ontology;
import io.github.lightrag.ontology.OntologyEntityType;
import io.github.lightrag.ontology.OntologyPattern;
import io.github.lightrag.ontology.OntologyProperty;
import io.github.lightrag.ontology.OntologyPropertyType;
import io.github.lightrag.ontology.OntologyRelationType;
import io.github.lightrag.ontology.SourceBinding;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

class OntologyRdfImportConflictTest {

    private static final String HEAD = """
        @prefix : <https://example.com/onto#> .
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
        @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
        @prefix lg: <https://example.com/lg#> .

        :Person a owl:Class ; rdfs:label "Person" .
        :Org a owl:Class ; rdfs:label "Org" .
        """;

    private static String doc(String body) {
        return HEAD + body;
    }

    @Test
    void identicalDeclarationsAreDeduplicated() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :n1 a owl:DatatypeProperty ; rdfs:label "name" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :n2 a owl:DatatypeProperty ; rdfs:label "name" ; lg:owner :Person ;
                rdfs:range xsd:string .
            """));

        assertThat(personProperties(result))
            .extracting(OntologyProperty::name, OntologyProperty::type)
            .containsExactly(tuple("name", OntologyPropertyType.STRING));
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void differingDisplayNameFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :n1 a owl:DatatypeProperty ; rdfs:label "Name" ; lg:owner :Person .
            :n2 a owl:DatatypeProperty ; rdfs:label "name" ; lg:owner :Person .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("display name");
    }

    @Test
    void differingValueTypeFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :n1 a owl:DatatypeProperty ; rdfs:label "name" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :n2 a owl:DatatypeProperty ; rdfs:label "name" ; lg:owner :Person ;
                rdfs:range xsd:integer .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("valueType");
    }

    @Test
    void differingDescriptionFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :n1 a owl:DatatypeProperty ; rdfs:label "name" ; lg:owner :Person ;
                rdfs:comment "first" .
            :n2 a owl:DatatypeProperty ; rdfs:label "name" ; lg:owner :Person .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("description");
    }

    @Test
    void differingSourceBindingFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :n1 a owl:DatatypeProperty ; rdfs:label "name" ; lg:owner :Person .
            :n2 a owl:DatatypeProperty ; rdfs:label "name" ; lg:owner :Person ;
                lg:sourceBinding [
                    a lg:SourceBinding ; lg:tableName "person" ; lg:column "name"
                ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("sourceBinding");
    }

    @Test
    void sameIriWithDifferentKindsFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:ObjectProperty, owl:DatatypeProperty ; rdfs:label "p" ;
                lg:owner :Person .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("declared as both");
    }

    @Test
    void sameIriWithMultipleOwnersFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person, :Org .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("multiple lg:owner");
    }

    @Test
    void propertyWithoutOwnerOrDomainIsSkippedWithAWarning() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" .
            """));

        assertThat(personProperties(result)).isEmpty();
        assertThat(result.ontology().entityTypes().get(1).properties()).isEmpty();
        assertThat(result.warnings())
            .anyMatch(warning -> warning.contains("neither lg:owner nor rdfs:domain"));
    }

    @Test
    void ownerAndDomainConflictFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ;
                lg:owner :Person ; rdfs:domain :Org .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("declares lg:owner");
    }

    @Test
    void unionDomainExpandsToOnePropertyPerNamedClass() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ;
                rdfs:domain [ owl:unionOf ( :Person :Org ) ] .
            """));

        assertThat(personProperties(result))
            .extracting(OntologyProperty::name)
            .containsExactly("p");
        assertThat(result.ontology().entityTypes().get(0).properties())
            .extracting(OntologyProperty::name)
            .containsExactly("p");
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void unionDomainWithExplicitOwnerUsesOwnerAndWarns() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:domain [ owl:unionOf ( :Person :Org ) ] .
            """));

        assertThat(personProperties(result))
            .extracting(OntologyProperty::name)
            .containsExactly("p");
        assertThat(result.ontology().entityTypes().get(0).properties()).isEmpty();
        assertThat(result.warnings())
            .anyMatch(warning -> warning.contains("lg:owner takes precedence"));
    }

    @Test
    void unionDomainWithAnonymousMemberIsSkipped() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ;
                rdfs:domain [ owl:unionOf ( :Person [ a owl:Restriction ] ) ] .
            """));

        assertThat(personProperties(result)).isEmpty();
        assertThat(result.warnings())
            .anyMatch(warning -> warning.contains("anonymous or nested"));
    }

    @Test
    void unionDomainWithUndeclaredMemberIsSkipped() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ;
                rdfs:domain [ owl:unionOf ( :Person :Missing ) ] .
            """));

        assertThat(personProperties(result)).isEmpty();
        assertThat(result.warnings())
            .anyMatch(warning -> warning.contains("undeclared class"));
    }

    @Test
    void cyclicUnionIsSkippedWithAWarning() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ;
                rdfs:domain [ owl:unionOf _:l1 ] .
            _:l1 rdf:first :Person ; rdf:rest _:l2 .
            _:l2 rdf:first :Org ; rdf:rest _:l1 .
            """));

        assertThat(personProperties(result)).isEmpty();
        assertThat(result.warnings()).anyMatch(warning -> warning.contains("Cycle detected"));
        assertThat(result.warnings())
            .anyMatch(warning -> warning.contains("incomplete or cyclic"));
    }

    @Test
    void relationAttributeRequiresExactlyOneOwner() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :since a lg:RelationAttribute ; lg:attributeName "since" .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("exactly one lg:owner");
    }

    @Test
    void relationAttributeOwnerMustBeAnObjectProperty() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :since a lg:RelationAttribute ; lg:owner :Person ;
                lg:attributeName "since" .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("not a declared owl:ObjectProperty");
    }

    @Test
    void lgValueTypeConflictingWithRdfsRangeFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                lg:valueType "integer" ; rdfs:range xsd:string .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("conflicting types")
            .hasMessageContaining("INTEGER")
            .hasMessageContaining("STRING");
    }

    @Test
    void lgValueTypeAgreeingWithRdfsRangeIsAccepted() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                lg:valueType "integer" ; rdfs:range xsd:integer .
            """));

        assertThat(personProperties(result).get(0).type())
            .isEqualTo(OntologyPropertyType.INTEGER);
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void invalidValueTypeFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                lg:valueType "currency" .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("unsupported lg:valueType");
    }

    @Test
    void conflictingValueTypesFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                lg:valueType "integer", "string" .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("conflicting lg:valueType");
    }

    @Test
    void unsupportedRangeFallsBackToStringWithAWarning() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:duration .
            """));

        assertThat(personProperties(result).get(0).type())
            .isEqualTo(OntologyPropertyType.STRING);
        assertThat(result.warnings())
            .anyMatch(warning -> warning.contains("unsupported rdfs:range"));
    }

    @Test
    void conflictingRangesFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string, xsd:integer .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("conflicting rdfs:range");
    }

    @Test
    void conflictingRangesFailClosedEvenWhenValueTypeIsPresent() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                lg:valueType "integer" ;
                rdfs:range xsd:integer, xsd:boolean .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("conflicting rdfs:range");
    }

    @Test
    void duplicateRangesWithValueTypeAreDeduplicated() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                lg:valueType "integer" ;
                rdfs:range xsd:integer, xsd:integer .
            """));

        assertThat(personProperties(result).get(0).type())
            .isEqualTo(OntologyPropertyType.INTEGER);
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void duplicateRangesAreDeduplicated() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:integer, xsd:integer .
            """));

        assertThat(personProperties(result).get(0).type())
            .isEqualTo(OntologyPropertyType.INTEGER);
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void conflictingLabelsOnTheSamePropertyFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "Age", "age" ; lg:owner :Person .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("conflicting values");
    }

    @Test
    void conflictingCommentsOnTheSamePropertyFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:comment "first", "second" .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("conflicting values");
    }

    @Test
    void identicalLabelsAndCommentsAreDeduplicated() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p", "p" ; lg:owner :Person ;
                rdfs:comment "same", "same" .
            """));

        assertThat(personProperties(result).get(0).name()).isEqualTo("p");
        assertThat(personProperties(result).get(0).description()).isEqualTo("same");
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void conflictingRelationAttributeLabelsFailClosedEvenWhenAttributeNameIsPresent() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :worksFor a owl:ObjectProperty ; rdfs:label "worksFor" ;
                rdfs:domain :Person ; rdfs:range :Org .
            :since a lg:RelationAttribute ; lg:owner :worksFor ;
                lg:attributeName "since" ;
                rdfs:label "x", "y" .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("conflicting values");
    }

    @Test
    void conflictingRelationAttributeCommentsFailClosedEvenWhenDescriptionIsPresent() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :worksFor a owl:ObjectProperty ; rdfs:label "worksFor" ;
                rdfs:domain :Person ; rdfs:range :Org .
            :since a lg:RelationAttribute ; lg:owner :worksFor ;
                lg:attributeName "since" ;
                lg:description "preferred" ;
                rdfs:comment "first", "second" .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("conflicting values");
    }

    @Test
    void conflictingPatternSourceClassesFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :knows a owl:ObjectProperty ; rdfs:label "knows" ;
                lg:relationPattern [
                    lg:sourceClass :Person, :Org ;
                    lg:targetClass :Person
                ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("lg:sourceClass")
            .hasMessageContaining("conflicting values");
    }

    @Test
    void conflictingPatternTargetClassesFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :knows a owl:ObjectProperty ; rdfs:label "knows" ;
                lg:relationPattern [
                    lg:sourceClass :Person ;
                    lg:targetClass :Person, :Org
                ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("lg:targetClass")
            .hasMessageContaining("conflicting values");
    }

    @Test
    void conflictingPatternFallbackEndpointsFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :knows a owl:ObjectProperty ; rdfs:label "knows" ;
                lg:relationPattern [
                    rdfs:domain :Person, :Org ;
                    lg:targetClass :Person
                ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("rdfs:domain")
            .hasMessageContaining("conflicting values");
    }

    @Test
    void extensionPatternEndpointsTakePriorityOverFallbacks() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :knows a owl:ObjectProperty ; rdfs:label "knows" ;
                lg:relationPattern [
                    lg:sourceClass :Person ;
                    rdfs:domain :Org ;
                    lg:targetClass :Org ;
                    rdfs:range :Person
                ] .
            """));

        OntologyRelationType knows = result.ontology().relationTypes().get(0);
        assertThat(knows.patterns())
            .containsExactly(new OntologyPattern("Person", "Org"));
    }

    @Test
    void anonymousPatternSourceDoesNotFallBackToDomain() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :knows a owl:ObjectProperty ; rdfs:label "knows" ;
                lg:relationPattern [
                    lg:sourceClass [ ] ;
                    rdfs:domain :Org ;
                    lg:targetClass :Person
                ] .
            """));

        assertThat(result.ontology().relationTypes().get(0).patterns()).isEmpty();
        assertThat(result.warnings())
            .anyMatch(warning -> warning.contains("Anonymous or missing endpoint class"));
    }

    @Test
    void literalPatternTargetDoesNotFallBackToRange() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :knows a owl:ObjectProperty ; rdfs:label "knows" ;
                lg:relationPattern [
                    lg:sourceClass :Person ;
                    lg:targetClass "Org" ;
                    rdfs:range :Org
                ] .
            """));

        assertThat(result.ontology().relationTypes().get(0).patterns()).isEmpty();
        assertThat(result.warnings())
            .anyMatch(warning -> warning.contains("Anonymous or missing endpoint class"));
    }

    @Test
    void subjectDomainAndRangeAreReportedWhenExplicitPatternsExist() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :knows a owl:ObjectProperty ; rdfs:label "knows" ;
                rdfs:domain :Person, :Org ;
                lg:relationPattern [
                    lg:sourceClass :Person ;
                    lg:targetClass :Org
                ] .
            """));

        assertThat(result.ontology().relationTypes().get(0).patterns())
            .containsExactly(new OntologyPattern("Person", "Org"));
        assertThat(result.warnings())
            .anyMatch(warning -> warning.contains("rdfs:domain/rdfs:range; the latter are ignored"));
    }

    @Test
    void conflictingSourceBindingsFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                lg:sourceBinding [
                    a lg:SourceBinding ; lg:tableName "a"
                ] , [
                    a lg:SourceBinding ; lg:tableName "b"
                ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("conflicting lg:SourceBinding");
    }

    @Test
    void identicalSourceBindingsAreDeduplicated() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                lg:sourceBinding [
                    a lg:SourceBinding ; lg:tableName "t" ; lg:column "c"
                ] , [
                    a lg:SourceBinding ; lg:tableName "t" ; lg:column "c"
                ] .
            """));

        assertThat(personProperties(result).get(0).sourceBinding())
            .isEqualTo(new SourceBinding("t", "c", null, null, null));
        assertThat(result.stats().sourceBindings()).isEqualTo(1);
        assertThat(result.warnings()).isEmpty();
    }

    @Test
    void invalidSourceBindingFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                lg:sourceBinding [
                    a lg:SourceBinding ; lg:column "c"
                ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("Invalid lg:SourceBinding");
    }

    @Test
    void nullableBindingIsImported() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                lg:sourceBinding [
                    a lg:SourceBinding ; lg:tableName "t" ; lg:column "c" ;
                        lg:nullable true
                ] .
            """));

        assertThat(personProperties(result).get(0).sourceBinding())
            .isEqualTo(new SourceBinding("t", "c", null, null, Boolean.TRUE));
    }

    @Test
    void shaclDatatypeConflictingWithRangeFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:integer ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("conflicting types")
            .hasMessageContaining("rdfs:range")
            .hasMessageContaining("sh:datatype");
    }

    @Test
    void malformedShaclCountsFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:integer .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:integer ;
                              sh:minCount "1.5" ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("sh:minCount value is not an integer");
    }

    @Test
    void multipleShaclCountsFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:integer .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:integer ;
                              sh:maxCount 1, 2 ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("sh:maxCount must have exactly one value");
    }

    @Test
    void zeroMaxCountFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:integer .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:integer ; sh:maxCount 0 ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("sh:maxCount 0");
    }

    @Test
    void unparsableShaclPatternFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ;
                              sh:pattern "[A-Z" ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("not a valid regular expression");
    }

    @Test
    void anchoredShaclPatternKeepsItsFullMatchMeaning() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ;
                              sh:pattern "^[a-c]+$" ] .
            """));

        OntologyProperty property = personProperties(result).get(0);
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "abc")).isEmpty();
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "xxabc")).isPresent();
    }

    @Test
    void nonLiteralShaclInMemberFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ; sh:in ( :Org ) ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("sh:in member must be a literal");
    }

    @Test
    void standalonePropertyShapeIsReportedAsUnsupported() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:integer .
            :OrphanShape a sh:PropertyShape ; sh:path :p ; sh:datatype xsd:integer .
            """));

        assertThat(result.warnings()).anyMatch(warning ->
            warning.contains("UNSUPPORTED_CONSTRUCT")
                && warning.contains("standalone SHACL PropertyShape"));
    }

    @Test
    void nodeShapeClosedIsReportedAsUnsupported() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:closed true ; sh:ignoredProperties ( rdf:type ) ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ] .
            """));

        assertThat(result.warnings()).anyMatch(warning ->
            warning.contains("sh:closed on a NodeShape"));
    }

    @Test
    void disjointShaclAndExtensionEnumsFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string ; lg:enumValue "b" .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ; sh:in ( "a" ) ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("disjoint");
    }

    @Test
    void importedDefaultValueIsNormalizedForItsType() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                lg:valueType "integer" ; lg:defaultValue "3" .
            """));

        assertThat(personProperties(result).get(0).constraints().defaultValue())
            .isEqualTo(3L);
    }

    @Test
    void multipleShaclPatternsAreKeptAsASeparateConstraintSet() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ;
                              sh:pattern "^(?:[a-z]+)$" ;
                              sh:pattern "^(?:[a-c]+)$" ] .
            """));

        assertThat(personProperties(result).get(0).constraints().patterns())
            .containsExactly(
                "(?s:.*)(?:^(?:[a-c]+)\\z)(?s:.*)",
                "(?s:.*)(?:^(?:[a-z]+)\\z)(?s:.*)"
            );
    }

    @Test
    void alternationWithOneAnchorDoesNotBecomeAFullMatch() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ;
                              sh:pattern "^a|b$" ] .
            """));

        OntologyProperty property = personProperties(result).get(0);
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "ax")).isEmpty();
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "xxxxb")).isEmpty();
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "c")).isPresent();
    }

    @Test
    void searchWrapperKeepsDotLineSensitive() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ;
                              sh:pattern "a.b" ] .
            """));

        OntologyProperty property = personProperties(result).get(0);
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "a\nb")).isPresent();
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "xxaxbyy")).isEmpty();
    }

    @Test
    void anchoredEmptyPatternStillOnlyAdmitsTheEmptyValue() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ;
                              sh:pattern "^(?:)$" ] .
            """));

        OntologyProperty property = personProperties(result).get(0);
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "anything")).isPresent();
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "\n")).isPresent();
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "\u0085")).isPresent();
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "")).isEmpty();
    }

    @Test
    void paddedStringEnumMemberFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ;
                              sh:in ( " a " ) ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("trimmed");
    }

    @Test
    void numericEnumMemberMustUseTheDeclaredDatatype() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:double .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:double ;
                              sh:in ( "1"^^xsd:decimal ) ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("declares");
    }

    @Test
    void rdfsRangeDatatypeAloneStillFencesEnumMembers() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:double .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:in ( "1"^^xsd:decimal ) ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("decimal");
    }

    @Test
    void datatypeOnAnotherShapeAloneStillFencesEnumMembers() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person .
            :Typed a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:double ; sh:minCount 1 ] .
            :Enumerated a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:in ( "1"^^xsd:decimal ) ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("decimal");
    }

    @Test
    void xmlSchemaShorthandClassesUseTheirOwnUnicodeSets() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ;
                              sh:pattern "^\\\\w+$" ] .
            """));

        OntologyProperty property = personProperties(result).get(0);
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "café")).isEmpty();
        // XPath \w excludes punctuation, so "_" is not a word character there.
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "_")).isPresent();
    }

    @Test
    void everyTargetOfAPropertyShapeIsImported() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :r a owl:ObjectProperty ; rdfs:label "r" .
            :P sh:path :r ; sh:targetClass :Person, :Org ; sh:class :Org .
            """));

        OntologyPattern expected = new OntologyPattern("Person", "Org");
        OntologyPattern other = new OntologyPattern("Org", "Org");
        assertThat(relation(result.ontology(), "r").patterns())
            .containsExactlyInAnyOrder(expected, other);
    }

    @Test
    void referencedShapeKeepsItsOwnTargets() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :r a owl:ObjectProperty ; rdfs:label "r" .
            :S sh:targetClass :Person ; sh:property :P .
            :P sh:path :r ; sh:targetClass :Org ; sh:class :Org .
            """));

        assertThat(relation(result.ontology(), "r").patterns())
            .containsExactlyInAnyOrder(
                new OntologyPattern("Person", "Org"),
                new OntologyPattern("Org", "Org")
            );
    }

    @Test
    void unanchoredShaclPatternSearchesAnywhere() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ;
                              sh:pattern "[a-c]+" ] .
            """));

        OntologyProperty property = personProperties(result).get(0);
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "xxabcxx")).isEmpty();
        assertThat(io.github.lightrag.ontology.PropertyConstraintValidator.violation(
            property, "xyz")).isPresent();
    }

    @Test
    void shaclFlagsFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ;
                              sh:pattern "^[a-z]+$" ; sh:flags "i" ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("sh:flags");
    }

    @Test
    void negativeMinCountFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ;
                              sh:minCount -1 ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("minCount");
    }

    @Test
    void languageTaggedShaclInMemberFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ;
                              sh:in ( "a"@en "b" ) ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("language-tagged");
    }

    @Test
    void shaclInMembersWithDifferentDatatypesFailClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ;
                              sh:in ( "1"^^xsd:integer "a" ) ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("different datatypes");
    }

    @Test
    void emptyShaclInListFailsClosedAsContradictory() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape a sh:NodeShape ; sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ; sh:in () ] .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("contradict");
    }

    @Test
    void nodeShapeWithoutExplicitTypeIsDiscoveredThroughItsTarget() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :PersonShape sh:targetClass :Person ;
                sh:property [ sh:path :p ; sh:datatype xsd:string ; sh:minCount 1 ] .
            """));

        assertThat(personProperties(result).get(0).constraints().required()).isTrue();
    }

    @Test
    void propertyShapeWithImplicitClassTargetIsDiscovered() {
        ImportResult result = OntologyRdfImporter.importOntology(doc("""
            @prefix sh: <http://www.w3.org/ns/shacl#> .
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string .
            :pShape sh:targetClass :Person ; sh:path :p ;
                sh:datatype xsd:string ; sh:minCount 1 .
            """));

        assertThat(personProperties(result).get(0).constraints().required()).isTrue();
        assertThat(result.warnings()).noneMatch(warning ->
            warning.contains("standalone SHACL PropertyShape"));
    }

    @Test
    void unsatisfiableExtensionFailsClosed() {
        assertThatThrownBy(() -> OntologyRdfImporter.importOntology(doc("""
            :p a owl:DatatypeProperty ; rdfs:label "p" ; lg:owner :Person ;
                rdfs:range xsd:string ; lg:unsatisfiable "true"^^xsd:boolean .
            """)))
            .isInstanceOf(OntologyImportException.class)
            .hasMessageContaining("contradict");
    }

    private static java.util.List<OntologyProperty> personProperties(ImportResult result) {
        OntologyEntityType person = result.ontology().entityTypes().stream()
            .filter(type -> type.label().equals("Person"))
            .findFirst()
            .orElseThrow();
        return person.properties();
    }

    private static OntologyRelationType relation(Ontology ontology, String label) {
        return ontology.relationTypes().stream()
            .filter(type -> type.label().equals(label))
            .findFirst()
            .orElseThrow();
    }
}
