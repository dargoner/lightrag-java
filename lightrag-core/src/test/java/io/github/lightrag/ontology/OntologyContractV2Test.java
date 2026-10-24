package io.github.lightrag.ontology;

import io.github.lightrag.temporal.Directionality;
import io.github.lightrag.temporal.DocumentType;
import io.github.lightrag.temporal.FactIdentity;
import io.github.lightrag.temporal.TemporalProfile;
import io.github.lightrag.temporal.TemporalProfileKind;
import io.github.lightrag.temporal.TemporalValidationException;
import io.github.lightrag.temporal.TimePrecision;
import io.github.lightrag.temporal.ValidityRequirement;
import io.github.lightrag.temporal.ValiditySource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OntologyContractV2Test {

    private static final String V1_WRITE =
        """
        {"schemaVersion":1,"kind":"ontology","entityTypes":[{"label":"Person","description":"A person","properties":[{"name":"name","type":"string","description":"full name","sourceBinding":null},{"name":"age","type":"integer","description":"years","sourceBinding":null}],"sourceBinding":null},{"label":"Organization","description":"An organization","properties":[],"sourceBinding":null}],"relationTypes":[{"label":"works at","description":"employment","patterns":[{"sourceLabel":"Person","targetLabel":"Organization"}],"properties":[{"name":"since","type":"date","description":"start date","sourceBinding":null}],"sourceBinding":null}],"version":"v1","metadata":{"owner":"team"}}""";

    private static final String V1_CANONICAL =
        """
        {"entityTypes":[{"description":"A person","label":"person","properties":[{"description":"full name","name":"name","sourceBinding":null,"type":"string"},{"description":"years","name":"age","sourceBinding":null,"type":"integer"}],"sourceBinding":null},{"description":"An organization","label":"organization","properties":[],"sourceBinding":null}],"kind":"ontology","metadata":{"owner":"team"},"relationTypes":[{"description":"employment","label":"works at","patterns":[{"sourceLabel":"person","targetLabel":"organization"}],"properties":[{"description":"start date","name":"since","sourceBinding":null,"type":"date"}],"sourceBinding":null}],"schemaVersion":1}""";

    private static final String V1_HASH =
        "4365a36984f2f414fad22007d8ecaf6deae15cfe487c39d859f20d77f1acae04";

    @Test
    void v1DocumentsKeepExactBytesAndHash() {
        Ontology ontology = v1Ontology();

        assertThat(ontology.hasContractExtensions()).isFalse();
        assertThat(OntologyJsonCodec.write(ontology)).isEqualTo(V1_WRITE);
        assertThat(OntologyJsonCodec.canonicalJson(ontology)).isEqualTo(V1_CANONICAL);
        assertThat(OntologyJsonCodec.contentHash(ontology)).isEqualTo(V1_HASH);
    }

    @Test
    void v1DocumentsReadBackWithLegacyDefaults() {
        Ontology parsed = OntologyJsonCodec.read(V1_WRITE);

        assertThat(parsed.entityTypes()).allSatisfy(entity -> {
            assertThat(entity.parentTypes()).isEmpty();
            assertThat(entity.abstractType()).isFalse();
        });
        assertThat(parsed.relationTypes()).allSatisfy(relation -> assertThat(relation.contract()).isNull());
        assertThat(OntologyJsonCodec.write(parsed)).isEqualTo(V1_WRITE);
        assertThat(OntologyJsonCodec.contentHash(parsed)).isEqualTo(V1_HASH);
    }

    @Test
    void v2RoundTripPreservesContractFields() {
        Ontology ontology = v2Ontology();
        String json = OntologyJsonCodec.write(ontology);

        assertThat(json).contains("\"schemaVersion\":2");
        assertThat(json).contains("\"parentTypes\":[\"Agent\"]");
        assertThat(json).contains("\"abstractType\":true");
        assertThat(json).contains("\"contract\"");

        Ontology parsed = OntologyJsonCodec.read(json);
        OntologyEntityType person = parsed.entityTypes().stream()
            .filter(entity -> entity.identityId().equals("person"))
            .findFirst()
            .orElseThrow();
        assertThat(person.parentTypes()).containsExactly("Agent");
        OntologyEntityType agent = parsed.entityTypes().stream()
            .filter(entity -> entity.identityId().equals("agent"))
            .findFirst()
            .orElseThrow();
        assertThat(agent.abstractType()).isTrue();
        OntologyRelationContract contract = parsed.relationTypes().get(0).contract();
        assertThat(contract.directionality()).isEqualTo(Directionality.DIRECTED);
        assertThat(contract.roles()).extracting(OntologyRoleConstraint::role)
            .containsExactly("SUBJECT", "OBJECT");
        assertThat(contract.domainTypes()).containsExactly("Person");
        assertThat(contract.rangeTypes()).containsExactly("Organization");
        assertThat(contract.cardinality()).isEqualTo(new OntologyCardinality(Set.of("SUBJECT"), 1, true));
        assertThat(contract.temporalProfile().kind()).isEqualTo(TemporalProfileKind.STATE_WINDOW);
        assertThat(contract.conflictPolicy()).isEqualTo(OntologyConflictPolicy.PREFER_LATER);
    }

    @Test
    void canonicalFormSortsNewContractFields() {
        Ontology first = new Ontology(
            List.of(
                new OntologyEntityType("Person", "A person", List.of(), null, List.of("Agent"), false),
                new OntologyEntityType("Agent", "An agent", List.of(), null, List.of(), true),
                new OntologyEntityType("Organization", "An organization", List.of(), null)
            ),
            List.of(new OntologyRelationType(
                "works at",
                "employment",
                List.of(new OntologyPattern("Person", "Organization")),
                List.of(),
                null,
                new OntologyRelationContract(
                    Directionality.DIRECTED,
                    List.of(
                        new OntologyRoleConstraint("SUBJECT", List.of("Person"), 1, 1),
                        new OntologyRoleConstraint("OBJECT", List.of("Organization"), 1, 1)
                    ),
                    List.of("Agent", "Person"),
                    List.of("Organization"),
                    new OntologyCardinality(Set.of("SUBJECT"), 1, true),
                    stateProfile(),
                    OntologyConflictPolicy.PREFER_LATER
                )
            )),
            "v2",
            Map.of()
        );
        Ontology second = new Ontology(
            List.of(
                new OntologyEntityType("Person", "A person", List.of(), null, List.of("Agent"), false),
                new OntologyEntityType("Agent", "An agent", List.of(), null, List.of(), true),
                new OntologyEntityType("Organization", "An organization", List.of(), null)
            ),
            List.of(new OntologyRelationType(
                "works at",
                "employment",
                List.of(new OntologyPattern("Person", "Organization")),
                List.of(),
                null,
                new OntologyRelationContract(
                    Directionality.DIRECTED,
                    List.of(
                        new OntologyRoleConstraint("OBJECT", List.of("Organization"), 1, 1),
                        new OntologyRoleConstraint("SUBJECT", List.of("Person"), 1, 1)
                    ),
                    List.of("Person", "Agent"),
                    List.of("Organization"),
                    new OntologyCardinality(Set.of("SUBJECT"), 1, true),
                    stateProfile(),
                    OntologyConflictPolicy.PREFER_LATER
                )
            )),
            "v2",
            Map.of()
        );

        assertThat(OntologyJsonCodec.canonicalJson(second))
            .isEqualTo(OntologyJsonCodec.canonicalJson(first));
        assertThat(OntologyJsonCodec.contentHash(second))
            .isEqualTo(OntologyJsonCodec.contentHash(first));
    }

    @Test
    void mergeUnionsInheritanceAndCompatibleContracts() {
        Ontology left = new Ontology(
            List.of(
                new OntologyEntityType("Person", "A person", List.of(), null, List.of("Agent"), false),
                new OntologyEntityType("Agent", "An agent", List.of(), null),
                new OntologyEntityType("Other", "Another type", List.of(), null)
            ),
            List.of(new OntologyRelationType(
                "works at", "employment", List.of(), List.of(), null, contract(Directionality.DIRECTED,
                    List.of("Person"), OntologyConflictPolicy.NONE)
            )),
            null,
            Map.of()
        );
        Ontology right = new Ontology(
            List.of(
                new OntologyEntityType("Person", "A person", List.of(), null, List.of("Party"), true),
                new OntologyEntityType("Other", "Another type", List.of(), null)
            ),
            List.of(new OntologyRelationType(
                "works at", "employment", List.of(), List.of(), null, contract(Directionality.DIRECTED,
                    List.of("Agent", "Person"), OntologyConflictPolicy.PREFER_LATER)
            )),
            null,
            Map.of()
        );

        Ontology merged = left.merge(right);

        OntologyEntityType person = merged.entityTypes().stream()
            .filter(entity -> entity.identityId().equals("person"))
            .findFirst()
            .orElseThrow();
        assertThat(person.parentTypes()).containsExactly("Agent", "Party");
        assertThat(person.abstractType()).isTrue();
        OntologyRelationContract contract = merged.relationTypes().get(0).contract();
        assertThat(contract.domainTypes()).containsExactly("Agent", "Person");
        assertThat(contract.conflictPolicy()).isEqualTo(OntologyConflictPolicy.PREFER_LATER);
    }

    @Test
    void mergeKeepsFirstContractWhenCanonicallyIdentical() {
        OntologyRelationContract contract = new OntologyRelationContract(
            Directionality.DIRECTED,
            List.of(
                new OntologyRoleConstraint("SUBJECT", List.of("Person"), 1, 1),
                new OntologyRoleConstraint("OBJECT", List.of("Organization"), 1, 1)
            ),
            List.of("Person"),
            List.of("Organization"),
            new OntologyCardinality(Set.of("SUBJECT"), 1, true),
            stateProfile(),
            OntologyConflictPolicy.PREFER_LATER
        );
        Ontology left = ontologyWithContract(contract);
        Ontology right = ontologyWithContract(contract);

        Ontology merged = left.merge(right);

        assertThat(merged.relationTypes().get(0).contract()).isSameAs(contract);
    }

    @Test
    void mergeRejectsConflictingDirectionality() {
        Ontology directed = new Ontology(
            List.of(new OntologyEntityType("Person", "A person", List.of(), null),
                new OntologyEntityType("Organization", "An organization", List.of(), null)),
            List.of(new OntologyRelationType("works at", "employment", List.of(), List.of(), null,
                contract(Directionality.DIRECTED, List.of("Person"), OntologyConflictPolicy.NONE))),
            null,
            Map.of()
        );
        Ontology symmetric = new Ontology(
            List.of(new OntologyEntityType("Person", "A person", List.of(), null),
                new OntologyEntityType("Organization", "An organization", List.of(), null)),
            List.of(new OntologyRelationType("works at", "employment", List.of(), List.of(), null,
                contract(Directionality.SYMMETRIC, List.of("Person"), OntologyConflictPolicy.NONE))),
            null,
            Map.of()
        );

        assertThatThrownBy(() -> directed.merge(symmetric))
            .isInstanceOf(OntologyContradictionException.class)
            .hasMessageContaining("conflicting directionality");
    }

    @Test
    void validatorRejectsDuplicateAndMissingIdentityRoles() {
        assertInvalid(contractWithRoles(
            new OntologyRoleConstraint("SUBJECT", List.of(), 1, 1),
            new OntologyRoleConstraint("SUBJECT", List.of(), 1, 1),
            new OntologyRoleConstraint("OBJECT", List.of(), 1, 1)
        ), "duplicate role: SUBJECT");

        assertInvalid(contractWithRoles(
            new OntologyRoleConstraint("SUBJECT", List.of(), 1, 1)
        ), "exactly one OBJECT role");
    }

    @Test
    void validatorRejectsInvalidRoleBoundsAndUnknownDomain() {
        assertInvalid(contractWithRoles(
            new OntologyRoleConstraint("SUBJECT", List.of(), 2, 1),
            new OntologyRoleConstraint("OBJECT", List.of(), 0, 1)
        ), "below minCount");

        OntologyRelationContract unknownDomain = new OntologyRelationContract(
            Directionality.DIRECTED,
            defaultRoles(),
            List.of("Ghost"),
            List.of(),
            null,
            null,
            OntologyConflictPolicy.NONE
        );
        assertInvalid(unknownDomain, "undeclared entity type: Ghost");
    }

    @Test
    void validatorRejectsMissingCardinalityKeyRole() {
        OntologyRelationContract contract = new OntologyRelationContract(
            Directionality.DIRECTED,
            defaultRoles(),
            List.of(),
            List.of(),
            new OntologyCardinality(Set.of("OWNER"), 1, false),
            null,
            OntologyConflictPolicy.NONE
        );

        assertInvalid(contract, "cardinality key role 'OWNER' is not a declared role");
    }

    @Test
    void validatorRejectsPerTimePointWithTimelessProfile() {
        OntologyRelationContract contract = new OntologyRelationContract(
            Directionality.UNDIRECTED,
            defaultRoles(),
            List.of(),
            List.of(),
            new OntologyCardinality(Set.of("SUBJECT"), 1, true),
            TemporalProfile.timeless(),
            OntologyConflictPolicy.NONE
        );

        assertInvalid(contract, "cannot declare PER-TIME-POINT cardinality with a TIMELESS profile");
    }

    @Test
    void validatorRejectsEventBucketWithoutPrecision() {
        TemporalProfile profile = new TemporalProfile(
            TemporalProfileKind.EVENT_BUCKET,
            ValidityRequirement.REQUIRED,
            TimePrecision.UNKNOWN,
            false,
            false,
            ValiditySource.ASSERTION_ONLY,
            Set.of()
        );
        OntologyRelationContract contract = new OntologyRelationContract(
            Directionality.DIRECTED,
            defaultRoles(),
            List.of(),
            List.of(),
            null,
            profile,
            OntologyConflictPolicy.NONE
        );

        assertInvalid(contract, "EVENT_BUCKET profile requires a default precision");
    }

    @Test
    void unsupportedValiditySourceFailsWithTemporalDiagnostic() {
        TemporalProfile profile = new TemporalProfile(
            TemporalProfileKind.STATE_WINDOW,
            ValidityRequirement.REQUIRED,
            TimePrecision.DAY,
            true,
            false,
            ValiditySource.DOCUMENT_FALLBACK,
            Set.of(DocumentType.LAW)
        );

        assertThatThrownBy(() -> new OntologyRelationContract(
            Directionality.DIRECTED,
            defaultRoles(),
            List.of(),
            List.of(),
            null,
            profile,
            OntologyConflictPolicy.NONE
        ))
            .isInstanceOf(TemporalValidationException.class)
            .hasMessageContaining("UNSUPPORTED_VALIDITY_SOURCE");
    }

    @Test
    void unsupportedValiditySourceInJsonPropagatesTemporalDiagnostic() {
        String json = """
            {
              "schemaVersion": 2,
              "kind": "ontology",
              "entityTypes": [],
              "relationTypes": [
                {
                  "label": "works_for",
                  "description": null,
                  "patterns": [],
                  "properties": [],
                  "sourceBinding": null,
                  "contract": {
                    "directionality": "DIRECTED",
                    "temporalProfile": {
                      "kind": "STATE_WINDOW",
                      "validity": "REQUIRED",
                      "defaultPrecision": "DAY",
                      "openEndedAllowed": true,
                      "unknownAllowed": false,
                      "validitySource": "DOCUMENT_FALLBACK",
                      "documentTypes": ["LAW"]
                    }
                  }
                }
              ],
              "version": null,
              "metadata": {}
            }
            """;

        assertThatThrownBy(() -> OntologyJsonCodec.read(json))
            .isInstanceOf(TemporalValidationException.class)
            .hasMessageContaining("UNSUPPORTED_VALIDITY_SOURCE");
    }

    @Test
    void edgeIdentityIsDirectionAwareAndSymmetricAware() {
        String directedForward = FactIdentity.edgeId(
            "ws", "works_for", Directionality.DIRECTED, "alice", "acme");
        String directedReverse = FactIdentity.edgeId(
            "ws", "works_for", Directionality.DIRECTED, "acme", "alice");
        String symmetricForward = FactIdentity.edgeId(
            "ws", "same_as", Directionality.SYMMETRIC, "alice", "acme");
        String symmetricReverse = FactIdentity.edgeId(
            "ws", "same_as", Directionality.SYMMETRIC, "acme", "alice");
        String undirectedForward = FactIdentity.edgeId(
            "ws", "knows", Directionality.UNDIRECTED, "alice", "acme");
        String undirectedReverse = FactIdentity.edgeId(
            "ws", "knows", Directionality.UNDIRECTED, "acme", "alice");
        String otherPredicate = FactIdentity.edgeId(
            "ws", "advises", Directionality.DIRECTED, "alice", "acme");

        assertThat(directedForward).isNotEqualTo(directedReverse);
        assertThat(symmetricForward).isEqualTo(symmetricReverse);
        assertThat(undirectedForward).isEqualTo(undirectedReverse);
        assertThat(directedForward).isNotEqualTo(otherPredicate);
    }

    private static void assertInvalid(OntologyRelationContract contract, String message) {
        Ontology ontology = new Ontology(
            List.of(
                new OntologyEntityType("Person", "A person", List.of(), null),
                new OntologyEntityType("Organization", "An organization", List.of(), null)
            ),
            List.of(new OntologyRelationType(
                "works at", "employment", List.of(), List.of(), null, contract
            )),
            null,
            Map.of()
        );

        assertThatThrownBy(() -> OntologyStructureValidator.validate(ontology))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining(message);
    }

    private static Ontology ontologyWithContract(OntologyRelationContract contract) {
        return new Ontology(
            List.of(
                new OntologyEntityType("Person", "A person", List.of(), null),
                new OntologyEntityType("Organization", "An organization", List.of(), null)
            ),
            List.of(new OntologyRelationType(
                "works at", "employment", List.of(), List.of(), null, contract
            )),
            null,
            Map.of()
        );
    }

    private static OntologyRelationContract contractWithRoles(OntologyRoleConstraint... roles) {
        return new OntologyRelationContract(
            Directionality.DIRECTED,
            List.of(roles),
            List.of(),
            List.of(),
            null,
            null,
            OntologyConflictPolicy.NONE
        );
    }

    private static List<OntologyRoleConstraint> defaultRoles() {
        return List.of(
            new OntologyRoleConstraint("SUBJECT", List.of(), 1, 1),
            new OntologyRoleConstraint("OBJECT", List.of(), 1, 1)
        );
    }

    private static OntologyRelationContract contract(
        Directionality directionality,
        List<String> domainTypes,
        OntologyConflictPolicy conflictPolicy
    ) {
        return new OntologyRelationContract(
            directionality,
            defaultRoles(),
            domainTypes,
            List.of(),
            null,
            null,
            conflictPolicy
        );
    }

    private static TemporalProfile stateProfile() {
        return new TemporalProfile(
            TemporalProfileKind.STATE_WINDOW,
            ValidityRequirement.REQUIRED,
            TimePrecision.DAY,
            true,
            false,
            ValiditySource.ASSERTION_ONLY,
            Set.of()
        );
    }

    private static Ontology v1Ontology() {
        return new Ontology(
            List.of(
                new OntologyEntityType(
                    "Person",
                    "A person",
                    List.of(
                        new OntologyProperty("name", OntologyPropertyType.STRING, "full name", null),
                        new OntologyProperty("age", OntologyPropertyType.INTEGER, "years", null)
                    ),
                    null
                ),
                new OntologyEntityType("Organization", "An organization", List.of(), null)
            ),
            List.of(new OntologyRelationType(
                "works at",
                "employment",
                List.of(new OntologyPattern("Person", "Organization")),
                List.of(new OntologyProperty("since", OntologyPropertyType.DATE, "start date", null)),
                null
            )),
            "v1",
            Map.of("owner", "team")
        );
    }

    private static Ontology v2Ontology() {
        return new Ontology(
            List.of(
                new OntologyEntityType("Person", "A person", List.of(), null, List.of("Agent"), false),
                new OntologyEntityType("Agent", "An agent", List.of(), null, List.of(), true),
                new OntologyEntityType("Organization", "An organization", List.of(), null)
            ),
            List.of(new OntologyRelationType(
                "works at",
                "employment",
                List.of(new OntologyPattern("Person", "Organization")),
                List.of(),
                null,
                new OntologyRelationContract(
                    Directionality.DIRECTED,
                    defaultRoles(),
                    List.of("Person"),
                    List.of("Organization"),
                    new OntologyCardinality(Set.of("SUBJECT"), 1, true),
                    stateProfile(),
                    OntologyConflictPolicy.PREFER_LATER
                )
            )),
            "v2",
            Map.of()
        );
    }
}
