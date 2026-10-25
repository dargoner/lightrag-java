package io.github.lightrag.storage.neo4j;

import io.github.lightrag.api.KnowledgeGraphView;
import io.github.lightrag.api.WorkspaceScope;
import io.github.lightrag.exception.StorageException;
import io.github.lightrag.storage.GraphStore;
import io.github.lightrag.storage.memory.InMemoryGraphStore;
import io.github.lightrag.support.GraphViewParity;
import io.github.lightrag.support.Neo4jTestContainers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Record;
import org.neo4j.driver.Result;
import org.neo4j.driver.SessionConfig;
import org.neo4j.driver.TransactionContext;
import org.neo4j.driver.Value;
import org.neo4j.driver.Values;
import org.testcontainers.containers.Neo4jContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

@Testcontainers
class WorkspaceScopedNeo4jGraphStoreTest {
    @Container
    private static final Neo4jContainer<?> NEO4J = Neo4jTestContainers.create();

    @BeforeEach
    void resetGraph() {
        try (var driver = GraphDatabase.driver(
            NEO4J.getBoltUrl(),
            AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
        );
             var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            session.executeWrite(tx -> {
                tx.run("MATCH (node) DETACH DELETE node");
                return null;
            });
        }
    }

    @Test
    void bootstrapConsolidatesDuplicateQuarantineRevisionsBeforeAddingTheUniqueConstraint() {
        try (var driver = GraphDatabase.driver(
            NEO4J.getBoltUrl(),
            AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
        );
             var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            session.run("DROP CONSTRAINT neo4j_temporal_quarantine_revision_workspace IF EXISTS")
                .consume();
            session.run("CREATE (:" + CypherTemporalProjectionStore.QUARANTINE_REVISION_LABEL
                + " {workspaceId: 'alpha', revision: 3})").consume();
            session.run("CREATE (:" + CypherTemporalProjectionStore.QUARANTINE_REVISION_LABEL
                + " {workspaceId: 'alpha', revision: 7})").consume();
        }

        try (var store = newStore("alpha")) {
            assertThat(store.loadEntity("missing")).isEmpty();
        }

        try (var driver = GraphDatabase.driver(
            NEO4J.getBoltUrl(),
            AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
        );
             var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            var revisions = session.run(
                "MATCH (state:" + CypherTemporalProjectionStore.QUARANTINE_REVISION_LABEL
                    + " {workspaceId: 'alpha'}) RETURN state.revision AS revision"
            ).list(record -> record.get("revision").asLong());
            assertThat(revisions).containsExactly(7L);
            var constraints = session.run("SHOW CONSTRAINTS")
                .list(record -> record.get("name").asString());
            assertThat(constraints).contains("neo4j_temporal_quarantine_revision_workspace");
        }
    }

    @Test
    void bootstrapDoesNotRollBackARevisionBumpedByAnotherInstanceDuringConsolidation()
        throws Exception {
        try (var driver = GraphDatabase.driver(
            NEO4J.getBoltUrl(),
            AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
        );
             var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            session.run("DROP CONSTRAINT neo4j_temporal_quarantine_revision_workspace IF EXISTS")
                .consume();
            session.run("CREATE (:" + CypherTemporalProjectionStore.QUARANTINE_REVISION_LABEL
                + " {workspaceId: 'alpha', revision: 3})").consume();
            session.run("CREATE (:" + CypherTemporalProjectionStore.QUARANTINE_REVISION_LABEL
                + " {workspaceId: 'alpha', revision: 7})").consume();
        }

        var bumped = new CountDownLatch(1);
        var released = new CountDownLatch(1);
        var writerFailure = new AtomicReference<Throwable>();
        var writer = new Thread(() -> {
            try (var driver = GraphDatabase.driver(
                NEO4J.getBoltUrl(),
                AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
            );
                 var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
                var transaction = session.beginTransaction();
                transaction.run(
                    "MATCH (state:" + CypherTemporalProjectionStore.QUARANTINE_REVISION_LABEL
                        + " {workspaceId: 'alpha'}) SET state.revision = state.revision + 2"
                ).consume();
                bumped.countDown();
                if (!released.await(30, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("test did not release the concurrent writer");
                }
                transaction.commit();
            } catch (Throwable throwable) {
                writerFailure.set(throwable);
            }
        });
        writer.start();
        assertThat(bumped.await(30, TimeUnit.SECONDS)).isTrue();

        var executor = Executors.newSingleThreadExecutor();
        try {
            var bootstrap = executor.submit(() -> {
                try (var store = newStore("alpha")) {
                    assertThat(store.loadEntity("missing")).isEmpty();
                }
                return null;
            });
            // Give the consolidation time to reach its write before the concurrent bump commits.
            Thread.sleep(5000);
            released.countDown();
            bootstrap.get(60, TimeUnit.SECONDS);
        } finally {
            released.countDown();
            executor.shutdownNow();
            writer.join(TimeUnit.SECONDS.toMillis(30));
        }
        assertThat(writerFailure.get()).isNull();

        try (var driver = GraphDatabase.driver(
            NEO4J.getBoltUrl(),
            AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
        );
             var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            var revisions = session.run(
                "MATCH (state:" + CypherTemporalProjectionStore.QUARANTINE_REVISION_LABEL
                    + " {workspaceId: 'alpha'}) RETURN state.revision AS revision"
            ).list(record -> record.get("revision").asLong());
            assertThat(revisions).containsExactly(9L);
        }
    }

    @Test
    void savesAndLoadsEntityWithinWorkspaceOnly() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta")) {
            var alice = entity("entity-1", "Alice");
            var bob = entity("entity-1", "Bob");

            alpha.saveEntity(alice);
            beta.saveEntity(bob);

            assertThat(alpha.loadEntity("entity-1")).contains(alice);
            assertThat(beta.loadEntity("entity-1")).contains(bob);
            assertThat(alpha.allEntities()).containsExactly(alice);
            assertThat(beta.allEntities()).containsExactly(bob);
        }
    }

    @Test
    void searchEntitiesByTextMatchesTheCandidateFieldsWithinTheWorkspaceOnly() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta")) {
            alpha.saveEntities(List.of(
                new GraphStore.EntityRecord("e1", "Alice", "person", "", List.of(), List.of()),
                new GraphStore.EntityRecord("e2", "Bob", "researcher", "colleague of Alice", List.of(), List.of()),
                new GraphStore.EntityRecord("e3", "Gamma", "person", "", List.of("ALICE-TWO"), List.of()),
                new GraphStore.EntityRecord("e4", "Delta", "artifact", "", List.of(), List.of())
            ));
            beta.saveEntity(new GraphStore.EntityRecord("e9", "Alice", "person", "", List.of(), List.of()));

            assertThat(alpha.searchEntitiesByText("alice"))
                .extracting(GraphStore.EntityRecord::id)
                .containsExactly("e1", "e2", "e3");
            assertThat(alpha.searchEntitiesByText("  ")).isEmpty();
            assertThat(alpha.searchEntitiesByText("e4")).isEmpty();
            assertThat(beta.searchEntitiesByText("gamma")).isEmpty();
        }
    }

    @Test
    void savesRelationWithWorkspaceScopedPlaceholders() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta")) {
            var relation = relation("relation-1", "entity-1", "entity-2", "alpha knows placeholder");
            var betaEntity = entity("entity-1", "Bob");

            alpha.saveRelation(relation);
            beta.saveEntity(betaEntity);

            assertThat(alpha.findRelations("entity-1")).containsExactly(relation);
            assertThat(beta.findRelations("entity-1")).isEmpty();
            assertThat(beta.loadEntity("entity-1")).contains(betaEntity);
        }
    }

    @Test
    void savesRelationWithUpstreamPropertyNames() {
        try (var alpha = newStore("alpha")) {
            var relation = new GraphStore.RelationRecord(
                "rel-1",
                "entity-1",
                "entity-2",
                "depends_on, owned_by",
                "entity one is related to entity two",
                0.9d,
                "chunk-1<SEP>chunk-2",
                "/tmp/doc-a.md<SEP>/tmp/doc-b.md"
            );

            alpha.saveRelation(relation);

            var properties = readSingleRelationProperties();

            assertThat(properties).containsKeys(
                "workspaceId",
                "scopedId",
                "relation_id",
                "src_id",
                "tgt_id",
                "keywords",
                "description",
                "weight",
                "source_id",
                "file_path"
            );
            assertThat(properties).doesNotContainKeys("id", "sourceId", "filePath");
            assertThat(properties).containsEntry("relation_id", "rel-1");
            assertThat(properties).containsEntry("src_id", "entity-1");
            assertThat(properties).containsEntry("tgt_id", "entity-2");
            assertThat(properties).containsEntry("keywords", "depends_on, owned_by");
            assertThat(properties).containsEntry("source_id", "chunk-1<SEP>chunk-2");
            assertThat(properties).containsEntry("file_path", "/tmp/doc-a.md<SEP>/tmp/doc-b.md");
        }
    }

    @Test
    void savesEntityFilePathUnderTheCamelCaseProperty() {
        try (var alpha = newStore("alpha")) {
            alpha.saveEntity(new GraphStore.EntityRecord(
                "entity-1",
                "Alice",
                "person",
                "entity one",
                List.of(),
                List.of("chunk-1", "chunk-2"),
                "/tmp/doc-a.md<SEP>/tmp/doc-b.md"
            ));

            var properties = readSingleEntityProperties();

            assertThat(properties).containsEntry("filePath", "/tmp/doc-a.md<SEP>/tmp/doc-b.md");
            assertThat(alpha.loadEntity("entity-1")).get()
                .extracting(GraphStore.EntityRecord::filePath)
                .isEqualTo("/tmp/doc-a.md<SEP>/tmp/doc-b.md");
        }
    }

    @Test
    void listsEntitiesRelationsAndNeighborsWithinCurrentWorkspace() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta")) {
            var alphaEntity = entity("entity-1", "Alice");
            var alphaRelation = relation("relation-1", "entity-1", "entity-2", "Alice knows Adam");
            var betaEntity = entity("entity-1", "Bob");
            var betaRelation = relation("relation-1", "entity-1", "entity-3", "Bob knows Ben");

            alpha.saveEntity(alphaEntity);
            alpha.saveRelation(alphaRelation);
            beta.saveEntity(betaEntity);
            beta.saveRelation(betaRelation);

            assertThat(alpha.allEntities()).containsExactly(alphaEntity);
            assertThat(alpha.allRelations()).containsExactly(alphaRelation);
            assertThat(alpha.findRelations("entity-1")).containsExactly(alphaRelation);

            assertThat(beta.allEntities()).containsExactly(betaEntity);
            assertThat(beta.allRelations()).containsExactly(betaRelation);
            assertThat(beta.findRelations("entity-1")).containsExactly(betaRelation);
        }
    }

    @Test
    void restoreOnlyReplacesCurrentWorkspace() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta")) {
            var alphaOriginal = entity("entity-1", "Alice");
            var alphaReplacement = entity("entity-2", "Carol");
            var alphaReplacementRelation = relation("relation-2", "entity-2", "entity-4", "Carol reports to Dave");
            var betaEntity = entity("entity-1", "Bob");
            var betaRelation = relation("relation-1", "entity-1", "entity-3", "Bob knows Ben");

            alpha.saveEntity(alphaOriginal);
            beta.saveEntity(betaEntity);
            beta.saveRelation(betaRelation);

            alpha.restore(new Neo4jGraphSnapshot(
                List.of(alphaReplacement),
                List.of(alphaReplacementRelation)
            ));

            assertThat(alpha.loadEntity("entity-1")).isEmpty();
            assertThat(alpha.loadEntity("entity-2")).contains(alphaReplacement);
            assertThat(alpha.allRelations()).containsExactly(alphaReplacementRelation);

            assertThat(beta.loadEntity("entity-1")).contains(betaEntity);
            assertThat(beta.allRelations()).containsExactly(betaRelation);
        }
    }

    @Test
    void bootstrappingWorkspaceStoreDropsLegacyGlobalIdConstraints() {
        installLegacyGlobalIdConstraints();

        try (var alpha = newStore("alpha");
             var beta = newStore("beta")) {
            var alphaEntity = entity("住房公积金", "住房公积金-alpha");
            var betaEntity = entity("住房公积金", "住房公积金-beta");
            var alphaRelation = relation(
                "relation:住房公积金:覆盖城市",
                "住房公积金",
                "覆盖城市",
                "alpha relation"
            );
            var betaRelation = relation(
                "relation:住房公积金:覆盖城市",
                "住房公积金",
                "覆盖城市",
                "beta relation"
            );

            alpha.saveEntity(alphaEntity);
            beta.saveEntity(betaEntity);
            alpha.saveRelation(alphaRelation);
            beta.saveRelation(betaRelation);

            assertThat(alpha.loadEntity("住房公积金")).contains(alphaEntity);
            assertThat(beta.loadEntity("住房公积金")).contains(betaEntity);
            assertThat(alpha.allRelations()).containsExactly(alphaRelation);
            assertThat(beta.allRelations()).containsExactly(betaRelation);
        }
    }

    @Test
    void batchEntityApisKeepOrderSkipMissingRepeatDuplicatesAndRespectWorkspace() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta")) {
            var alphaFirst = entity("entity-1", "Alice-v1");
            var alphaLast = entity("entity-1", "Alice-v2");
            var alphaSecond = entity("entity-2", "Adam");
            var betaEntity = entity("entity-1", "Bob");

            alpha.saveEntities(List.of(alphaFirst, alphaSecond, alphaLast));
            beta.saveEntities(List.of(betaEntity));
            alpha.saveEntities(List.of());

            assertThat(alpha.allEntities()).containsExactly(alphaLast, alphaSecond);
            assertThat(beta.allEntities()).containsExactly(betaEntity);
            assertThat(alpha.loadEntities(List.of("entity-2", "missing", "entity-1", "entity-2")))
                .containsExactly(alphaSecond, alphaLast, alphaSecond);
        }
    }

    @Test
    void batchRelationApisKeepOrderSkipMissingRepeatDuplicatesAndRespectWorkspace() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta")) {
            var alphaFirst = relation("relation-1", "entity-1", "entity-2", "alpha-v1");
            var alphaLast = relation("relation-1", "entity-3", "entity-4", "alpha-v2");
            var alphaSecond = relation("relation-2", "entity-3", "entity-1", "alpha-second");
            var betaRelation = relation("relation-1", "entity-7", "entity-8", "beta");

            alpha.saveRelations(List.of(alphaFirst, alphaSecond, alphaLast));
            beta.saveRelations(List.of(betaRelation));
            alpha.saveRelations(List.of());

            assertThat(alpha.allRelations()).containsExactly(alphaLast, alphaSecond);
            assertThat(beta.allRelations()).containsExactly(betaRelation);
            assertThat(alpha.loadRelations(List.of("relation-2", "missing", "relation-1", "relation-2")))
                .containsExactly(alphaSecond, alphaLast, alphaSecond);
        }
    }

    @Test
    void workspaceSetStoreReadsEntitiesAndRelationsAcrossEveryWorkspace() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta");
             var driver = GraphDatabase.driver(
                 NEO4J.getBoltUrl(),
                 AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
             );
             var workspaceSet = new WorkspaceScopedNeo4jGraphStore(driver, "neo4j", List.of("alpha", "beta"))) {
            alpha.saveEntities(List.of(entity("entity-1", "Alice"), entity("entity-2", "Alpha Two")));
            beta.saveEntities(List.of(entity("entity-1", "Bob"), entity("entity-3", "Beta Three")));
            alpha.saveRelation(relation("relation-a", "entity-1", "entity-2", "Alice knows Alpha Two"));
            beta.saveRelation(relation("relation-b", "entity-1", "entity-3", "Bob knows Beta Three"));

            assertThat(workspaceSet.loadEntity("entity-1")).get()
                .extracting(GraphStore.EntityRecord::name)
                .isEqualTo("Alice");
            assertThat(workspaceSet.loadEntities(List.of("entity-3", "entity-1", "entity-1", "missing")))
                .extracting(GraphStore.EntityRecord::id)
                .containsExactly("entity-1", "entity-3");
            assertThat(workspaceSet.allEntities())
                .extracting(GraphStore.EntityRecord::name)
                .containsExactlyInAnyOrder("Alice", "Alpha Two", "Bob", "Beta Three");
            assertThat(workspaceSet.searchEntitiesByText("three"))
                .extracting(GraphStore.EntityRecord::id)
                .containsExactly("entity-3");

            assertThat(workspaceSet.loadRelation("relation-a")).get()
                .extracting(GraphStore.RelationRecord::description)
                .isEqualTo("Alice knows Alpha Two");
            assertThat(workspaceSet.loadRelations(List.of("relation-b", "missing", "relation-a")))
                .extracting(GraphStore.RelationRecord::id)
                .containsExactly("relation-a", "relation-b");
            assertThat(workspaceSet.findRelations("entity-1"))
                .extracting(GraphStore.RelationRecord::id)
                .containsExactly("relation-a", "relation-b");
            assertThat(workspaceSet.findRelations(List.of("entity-1", "entity-2")))
                .containsOnlyKeys("entity-1", "entity-2")
                .satisfies(relationsByEntityId -> {
                    assertThat(relationsByEntityId.get("entity-1"))
                        .extracting(GraphStore.RelationRecord::id)
                        .containsExactly("relation-a", "relation-b");
                    assertThat(relationsByEntityId.get("entity-2"))
                        .extracting(GraphStore.RelationRecord::id)
                        .containsExactly("relation-a");
                });
            assertThat(workspaceSet.degrees(List.of("entity-1", "entity-2")))
                .containsEntry("entity-1", 2)
                .containsEntry("entity-2", 1);
        }
    }

    @Test
    void nativeDegreesMatchFindRelationsSizesWithinTheWorkspaceOnly() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta")) {
            alpha.saveEntities(List.of(
                entity("e1", "Alice"),
                entity("e2", "Bob"),
                entity("e3", "Carol"),
                entity("e4", "Dave")
            ));
            alpha.saveRelations(List.of(
                relation("r1", "e1", "e2", "one"),
                relation("r2", "e1", "e3", "two"),
                relation("r3", "e2", "e2", "self loop")
            ));
            beta.saveRelation(relation("r1", "e1", "e5", "beta one"));

            var degrees = alpha.degrees(List.of("e2", "ghost", "e1", "e1", "e4"));

            assertThat(degrees).containsExactly(
                entry("e2", 2),
                entry("ghost", 0),
                entry("e1", 2),
                entry("e4", 0)
            );
            assertThat(alpha.degrees(List.of("e1", "e2", "e3", "e4")))
                .allSatisfy((id, degree) -> assertThat(degree)
                    .isEqualTo(alpha.findRelations(id).size()));
            assertThat(alpha.degrees(List.of())).isEmpty();
            assertThatThrownBy(() -> degrees.put("x", 1))
                .isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Test
    void workspaceSetDegreesCountDistinctRelationIdsAcrossWorkspaces() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta");
             var driver = GraphDatabase.driver(
                 NEO4J.getBoltUrl(),
                 AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
             );
             var workspaceSet = new WorkspaceScopedNeo4jGraphStore(driver, "neo4j", List.of("alpha", "beta"))) {
            alpha.saveEntities(List.of(
                entity("entity-1", "Alice"),
                entity("entity-2", "Alpha Two"),
                entity("entity-3", "Alpha Three")
            ));
            beta.saveEntities(List.of(
                entity("entity-1", "Bob"),
                entity("entity-4", "Beta Four"),
                entity("entity-5", "Beta Five")
            ));
            alpha.saveRelations(List.of(
                relation("relation-a", "entity-1", "entity-2", "alpha a"),
                relation("relation-b", "entity-2", "entity-3", "alpha b")
            ));
            beta.saveRelations(List.of(
                relation("relation-a", "entity-1", "entity-4", "beta a"),
                relation("relation-c", "entity-1", "entity-5", "beta c")
            ));

            var requested = List.of("entity-1", "entity-2", "missing", "entity-4", "entity-5", "entity-1");
            var degrees = workspaceSet.degrees(requested);

            // entity-1 sees relation-a in both workspaces, so the distinct count (2) is lower than
            // the raw incident-row count (3); endpoint-only entities still count their edge.
            assertThat(degrees).containsExactly(
                entry("entity-1", 2),
                entry("entity-2", 2),
                entry("missing", 0),
                entry("entity-4", 1),
                entry("entity-5", 1)
            );
            var relationsByEntityId = workspaceSet.findRelations(List.of(
                "entity-1", "entity-2", "missing", "entity-4", "entity-5"));
            degrees.forEach((id, degree) -> assertThat(degree)
                .as("native degree parity for %s", id)
                .isEqualTo(relationsByEntityId.get(id).size()));
        }
    }

    @Test
    void degreesQueriesCountNativelyAndStayWorkspaceScoped() {
        var queries = new CopyOnWriteArrayList<String>();
        try (var store = new WorkspaceScopedNeo4jGraphStore(
            recordingDriver(queries), "neo4j", new WorkspaceScope("alpha"))) {
            queries.clear();

            store.degrees(List.of("entity-1", "entity-1", "entity-2"));
        }
        assertThat(queries).hasSize(1);
        assertThat(queries.get(0))
            .contains("scopedId IN $scopedEntityIds")
            .contains("count(relation) AS degree")
            .doesNotContain("DISTINCT");

        var workspaceSetQueries = new CopyOnWriteArrayList<String>();
        try (var workspaceSet = new WorkspaceScopedNeo4jGraphStore(
            recordingDriver(workspaceSetQueries), "neo4j", List.of("alpha", "beta"))) {
            workspaceSetQueries.clear();

            workspaceSet.degrees(List.of("entity-1", "entity-2"));
        }
        assertThat(workspaceSetQueries).hasSize(1);
        assertThat(workspaceSetQueries.get(0))
            .contains("entity.id IN $entityIds")
            .contains("count(DISTINCT relation.relation_id) AS degree")
            .doesNotContain("scopedEntityIds");
    }

    @Test
    void degreesFallsBackToRelationMaterializationWhenNativeCountingFails() {
        var queries = new CopyOnWriteArrayList<String>();
        try (var store = new WorkspaceScopedNeo4jGraphStore(
            nativeDegreesFailingDriver(queries), "neo4j", new WorkspaceScope("alpha"))) {
            queries.clear();

            var degrees = store.degrees(List.of("e1", "e2", "missing", "e1"));

            // The fallback counts materialized relations per distinct id, so e1 and e2 see their
            // single incident relation, the unknown id zero-fills, and the repeated id collapses
            // to its first position - the GraphStore.degrees default contract.
            assertThat(degrees).containsExactly(
                entry("e1", 1),
                entry("e2", 1),
                entry("missing", 0)
            );
        }
        assertThat(queries).hasSize(2);
        assertThat(queries.get(0)).contains("AS degree");
        assertThat(queries.get(1)).contains("UNWIND range");
    }

    @Test
    void nativeRelationEndpointsMatchTheFindRelationsProjectionWithinTheWorkspaceOnly() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta")) {
            alpha.saveEntities(List.of(
                entity("e1", "Alice"),
                entity("e2", "Bob"),
                entity("e3", "Carol")
            ));
            alpha.saveRelations(List.of(
                relation("r1", "e1", "e2", "one"),
                relation("r2", "e1", "e3", "two"),
                relation("r3", "e2", "e2", "self loop")
            ));
            beta.saveRelation(relation("r1", "e1", "e5", "beta one"));

            var endpoints = alpha.findRelationEndpoints(List.of("e1", "e2", "missing", "e1"));
            var relations = alpha.findRelations(List.of("e1", "e2", "missing"));

            assertThat(endpoints.keySet()).containsExactly("e1", "e2", "missing");
            relations.forEach((entityId, records) -> assertThat(endpoints.get(entityId))
                .as("endpoint projection parity for %s", entityId)
                .containsExactlyElementsOf(records.stream()
                    .map(relationRecord -> new GraphStore.RelationEndpointRecord(
                        relationRecord.id(), relationRecord.srcId(), relationRecord.tgtId()))
                    .toList()));
            // The repeated id is looked up once: two relations, not one slot per input entry.
            assertThat(endpoints.get("e1")).containsExactly(
                new GraphStore.RelationEndpointRecord("r1", "e1", "e2"),
                new GraphStore.RelationEndpointRecord("r2", "e1", "e3"));
            assertThat(endpoints.get("missing")).isEmpty();
            assertThat(alpha.findRelationEndpoints(List.of())).isEmpty();
            assertThatThrownBy(() -> endpoints.put("x", List.of()))
                .isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Test
    void workspaceSetRelationEndpointsDeDuplicateByRelationIdAcrossWorkspaces() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta");
             var driver = GraphDatabase.driver(
                 NEO4J.getBoltUrl(),
                 AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
             );
             var workspaceSet = new WorkspaceScopedNeo4jGraphStore(driver, "neo4j", List.of("alpha", "beta"))) {
            alpha.saveEntities(List.of(
                entity("entity-1", "Alice"),
                entity("entity-2", "Alpha Two"),
                entity("entity-3", "Alpha Three")
            ));
            beta.saveEntities(List.of(
                entity("entity-1", "Bob"),
                entity("entity-4", "Beta Four")
            ));
            alpha.saveRelations(List.of(
                relation("relation-a", "entity-1", "entity-2", "alpha a"),
                relation("relation-b", "entity-2", "entity-3", "alpha b")
            ));
            beta.saveRelations(List.of(
                relation("relation-a", "entity-1", "entity-4", "beta a")
            ));

            var endpoints = workspaceSet.findRelationEndpoints(List.of("entity-1", "entity-2", "missing"));
            var relations = workspaceSet.findRelations(List.of("entity-1", "entity-2", "missing"));

            // entity-1 carries relation-a in both workspaces: the alpha copy wins, mirroring the
            // first-win dedup of findRelations(List).
            assertThat(endpoints.get("entity-1")).containsExactly(
                new GraphStore.RelationEndpointRecord("relation-a", "entity-1", "entity-2"));
            relations.forEach((entityId, records) -> assertThat(endpoints.get(entityId))
                .as("endpoint projection parity for %s", entityId)
                .containsExactlyElementsOf(records.stream()
                    .map(relationRecord -> new GraphStore.RelationEndpointRecord(
                        relationRecord.id(), relationRecord.srcId(), relationRecord.tgtId()))
                    .toList()));
            assertThat(endpoints.get("missing")).isEmpty();
        }
    }

    @Test
    void findRelationEndpointsQueriesProjectNarrowlyAndStayWorkspaceScoped() {
        var queries = new CopyOnWriteArrayList<String>();
        try (var store = new WorkspaceScopedNeo4jGraphStore(
            recordingDriver(queries), "neo4j", new WorkspaceScope("alpha"))) {
            queries.clear();

            store.findRelationEndpoints(List.of("entity-1", "entity-1", "entity-2"));
        }
        assertThat(queries).hasSize(1);
        assertThat(queries.get(0))
            .contains("scopedId: scopedEntityId")
            .contains("relation.src_id AS srcId")
            .contains("relation.tgt_id AS tgtId")
            .doesNotContain("RETURN entityId, relation\n");

        var workspaceSetQueries = new CopyOnWriteArrayList<String>();
        try (var workspaceSet = new WorkspaceScopedNeo4jGraphStore(
            recordingDriver(workspaceSetQueries), "neo4j", List.of("alpha", "beta"))) {
            workspaceSetQueries.clear();

            workspaceSet.findRelationEndpoints(List.of("entity-1", "entity-2"));
        }
        assertThat(workspaceSetQueries).hasSize(1);
        assertThat(workspaceSetQueries.get(0))
            .contains("entity.id IN $entityIds")
            .contains("ORDER BY entityId, relation.workspaceId, relation.relation_id")
            .contains("relation.relation_id AS relationId")
            .doesNotContain("RETURN entity.id AS entityId, relation\n");
    }

    @Test
    void workspaceSetStoreRejectsSingleWorkspaceOperations() {
        try (var driver = GraphDatabase.driver(
            NEO4J.getBoltUrl(),
            AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
        );
             var workspaceSet = new WorkspaceScopedNeo4jGraphStore(driver, "neo4j", List.of("alpha", "beta"))) {
            assertThatThrownBy(() -> workspaceSet.saveEntity(entity("entity-1", "Alice")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("saveEntity requires a single-workspace graph store")
                .hasMessageContaining("covers 2 workspaces");
            assertThatThrownBy(() -> workspaceSet.saveEntities(List.of(entity("entity-1", "Alice"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("saveEntities requires a single-workspace graph store");
            assertThatThrownBy(() -> workspaceSet.saveRelation(relation("relation-1", "entity-1", "entity-2", "x")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("saveRelation requires a single-workspace graph store");
            assertThatThrownBy(() -> workspaceSet.saveRelations(List.of(relation("relation-1", "entity-1", "entity-2", "x"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("saveRelations requires a single-workspace graph store");
            assertThatThrownBy(() -> workspaceSet.deleteEntities(List.of("entity-1")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("deleteEntities requires a single-workspace graph store");
            assertThatThrownBy(() -> workspaceSet.deleteRelations(List.of("relation-1")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("deleteRelations requires a single-workspace graph store");
            assertThatThrownBy(workspaceSet::captureSnapshot)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("captureSnapshot requires a single-workspace graph store");
            assertThatThrownBy(() -> workspaceSet.restore(new Neo4jGraphSnapshot(List.of(), List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("restore requires a single-workspace graph store");
            assertThatThrownBy(() -> workspaceSet.executeCypher("RETURN 1 AS value", Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("executeCypher requires a single-workspace graph store");
            assertThatThrownBy(() -> workspaceSet.getKnowledgeGraph("entity-1", 1, 10))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("getKnowledgeGraph requires a single-workspace graph store");
        }
    }

    @Test
    void workspaceScopedNeo4jGraphStoreProvidesNativeBatchOverrides() throws NoSuchMethodException {
        assertOverrides("saveEntities", List.class);
        assertOverrides("saveRelations", List.class);
        assertOverrides("loadEntities", List.class);
        assertOverrides("loadRelations", List.class);
        assertOverrides("findRelations", List.class);
        assertOverrides("findRelationEndpoints", List.class);
        assertOverrides("degrees", java.util.Collection.class);
        assertOverrides("getKnowledgeGraph", String.class, int.class, int.class);
    }

    @Test
    void matchesDefaultImplementationAcrossTraversalCases() {
        try (var alpha = newStore("alpha")) {
            alpha.saveEntities(GraphViewParity.ENTITIES);
            alpha.saveRelations(GraphViewParity.RELATIONS);

            GraphViewParity.assertParityWithDefaultImplementation(alpha);
        }
    }

    @Test
    void keepsKnowledgeGraphViewsWithinTheRequestedWorkspace() {
        try (var alpha = newStore("alpha");
             var beta = newStore("beta")) {
            var betaEntity = entity("c3", "Beta Three");

            alpha.saveEntities(GraphViewParity.ENTITIES);
            alpha.saveRelations(GraphViewParity.RELATIONS);
            beta.saveEntity(betaEntity);

            GraphViewParity.assertParityWithDefaultImplementation(alpha);
            assertThat(beta.allEntities()).containsExactly(betaEntity);
            assertThat(beta.allRelations()).isEmpty();
            var betaView = beta.getKnowledgeGraph("c3", 3, 100);
            assertThat(betaView.nodes()).singleElement()
                .satisfies(node -> assertThat(node.id()).isEqualTo("c3"));
            assertThat(betaView.edges()).isEmpty();
        }
    }

    @Test
    void knowledgeGraphViewsFlowThroughTheGraphStorageAdapter() {
        try (var adapter = new Neo4jGraphStorageAdapter(newStore("alpha"))) {
            adapter.graphStore().saveEntities(GraphViewParity.ENTITIES);
            adapter.graphStore().saveRelations(GraphViewParity.RELATIONS);

            GraphViewParity.assertParityWithDefaultImplementation(adapter.graphStore());
        }
    }

    @Test
    void servesConcurrentTraversalsConsistently() throws Exception {
        try (var alpha = newStore("alpha")) {
            alpha.saveEntities(GraphViewParity.ENTITIES);
            alpha.saveRelations(GraphViewParity.RELATIONS);
            var expected = expectedView("c3", 3, 100);

            var executor = Executors.newFixedThreadPool(4);
            try {
                var tasks = new ArrayList<Callable<KnowledgeGraphView>>();
                for (var worker = 0; worker < 4; worker++) {
                    tasks.add(() -> {
                        var view = alpha.getKnowledgeGraph("c3", 3, 100);
                        for (var iteration = 0; iteration < 3; iteration++) {
                            view = alpha.getKnowledgeGraph("c3", 3, 100);
                        }
                        return view;
                    });
                }
                for (var future : executor.invokeAll(tasks)) {
                    assertThat(future.get()).isEqualTo(expected);
                }
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void executesAdHocCypherWithParametersAndConvertsValues() {
        try (var store = newStore("alpha")) {
            store.saveEntities(List.of(entity("e1", "Alice"), entity("e2", "Bob")));
            store.saveRelations(List.of(relation("relation-1", "e1", "e2", "knows")));

            var scalars = store.executeCypher(
                "MATCH (n:Entity {workspaceId: $workspaceId, id: $id}) RETURN n.name AS name, n.type AS type",
                Map.of("workspaceId", "alpha", "id", "e1"));
            assertThat(scalars.columns()).containsExactly("name", "type");
            assertThat(scalars.records()).containsExactly(Map.of("name", "Alice", "type", "person"));

            var nodes = store.executeCypher(
                "MATCH (n:Entity {workspaceId: 'alpha', id: 'e1'}) RETURN n",
                Map.of());
            assertThat(nodes.columns()).containsExactly("n");
            var node = (Map<?, ?>) nodes.records().get(0).get("n");
            assertThat(node.get("labels")).isEqualTo(List.of("Entity"));
            assertThat((String) node.get("elementId")).isNotBlank();
            var nodeProperties = (Map<?, ?>) node.get("properties");
            assertThat(nodeProperties.get("name")).isEqualTo("Alice");
            assertThat(nodeProperties.get("workspaceId")).isEqualTo("alpha");

            var relations = store.executeCypher(
                "MATCH (:Entity {workspaceId: 'alpha'})-[r:RELATION]->() RETURN r",
                Map.of());
            assertThat(relations.columns()).containsExactly("r");
            var relation = (Map<?, ?>) relations.records().get(0).get("r");
            assertThat(relation.get("type")).isEqualTo("RELATION");
            assertThat((String) relation.get("startNodeElementId")).isNotBlank();
            assertThat((String) relation.get("endNodeElementId")).isNotBlank();
            var relationProperties = (Map<?, ?>) relation.get("properties");
            assertThat(relationProperties.get("relation_id")).isEqualTo("relation-1");
            assertThat(relationProperties.get("keywords")).isEqualTo("knows");

            var paths = store.executeCypher(
                "MATCH path = (:Entity {workspaceId: 'alpha', id: 'e1'})-[:RELATION]->() RETURN path",
                Map.of());
            assertThat(paths.columns()).containsExactly("path");
            var path = (Map<?, ?>) paths.records().get(0).get("path");
            assertThat(path.get("length")).isEqualTo(1);
            assertThat((List<?>) path.get("nodes")).hasSize(2);
            assertThat((List<?>) path.get("relationships")).hasSize(1);
        }
    }

    @Test
    void executesMutatingCypherWithoutReturn() {
        try (var store = newStore("alpha")) {
            store.saveEntity(entity("e1", "Alice"));

            var result = store.executeCypher(
                "MATCH (n:Entity {workspaceId: 'alpha', id: 'e1'}) SET n.description = $description",
                Map.of("description", "updated by cypher"));

            assertThat(result.columns()).isEmpty();
            assertThat(result.records()).isEmpty();
            assertThat(store.loadEntity("e1").map(GraphStore.EntityRecord::description))
                .contains("updated by cypher");
        }
    }

    @Test
    void executeCypherWrapsStatementFailuresInStorageException() {
        try (var store = newStore("alpha")) {
            assertThatThrownBy(() -> store.executeCypher("MATCH (", Map.of()))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("executeCypher failed");
        }
    }

    @Test
    void findRelationsQueriesUseScopedIdsInCypher() {
        var queries = new CopyOnWriteArrayList<String>();

        try (var store = new WorkspaceScopedNeo4jGraphStore(recordingDriver(queries), "neo4j", new WorkspaceScope("alpha"))) {
            queries.clear();

            store.findRelations("entity-1");
            store.findRelations(List.of("entity-1", "entity-2"));
        }

        assertThat(queries).hasSize(2);
        assertThat(queries.get(0))
            .contains("scopedId: $scopedEntityId")
            .doesNotContain("id: $id");
        assertThat(queries.get(1))
            .contains("$scopedEntityIds")
            .contains("scopedId: scopedEntityId")
            .doesNotContain("id: entityId");
    }

    private static KnowledgeGraphView expectedView(String label, int maxDepth, int maxNodes) {
        var baseline = new InMemoryGraphStore();
        baseline.saveEntities(GraphViewParity.ENTITIES);
        baseline.saveRelations(GraphViewParity.RELATIONS);
        return baseline.getKnowledgeGraph(label, maxDepth, maxNodes);
    }

    private static WorkspaceScopedNeo4jGraphStore newStore(String workspaceId) {
        return new WorkspaceScopedNeo4jGraphStore(newNeo4jConfig(), new WorkspaceScope(workspaceId));
    }

    private static Neo4jGraphConfig newNeo4jConfig() {
        return new Neo4jGraphConfig(
            NEO4J.getBoltUrl(),
            "neo4j",
            NEO4J.getAdminPassword(),
            "neo4j"
        );
    }

    private static GraphStore.EntityRecord entity(String id, String name) {
        return new GraphStore.EntityRecord(
            id,
            name,
            "person",
            name + " description",
            List.of(),
            List.of("chunk-" + id)
        );
    }

    private static GraphStore.RelationRecord relation(
        String relationId,
        String sourceEntityId,
        String targetEntityId,
        String description
    ) {
        return new GraphStore.RelationRecord(
            relationId,
            sourceEntityId,
            targetEntityId,
            "knows",
            description,
            0.9d,
            List.of("chunk-" + relationId)
        );
    }

    private static void installLegacyGlobalIdConstraints() {
        try (var driver = GraphDatabase.driver(
            NEO4J.getBoltUrl(),
            AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
        );
             var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            session.executeWrite(tx -> {
                tx.run(
                    """
                    CREATE CONSTRAINT neo4j_entity_id IF NOT EXISTS
                    FOR (entity:Entity) REQUIRE entity.id IS UNIQUE
                    """
                );
                tx.run(
                    """
                    CREATE CONSTRAINT neo4j_relation_id IF NOT EXISTS
                    FOR ()-[relation:RELATION]-() REQUIRE relation.id IS UNIQUE
                    """
                );
                return null;
            });
        }
    }

    private static void assertOverrides(String methodName, Class<?>... parameterTypes) throws NoSuchMethodException {
        Method method = WorkspaceScopedNeo4jGraphStore.class.getMethod(methodName, parameterTypes);
        assertThat(method.getDeclaringClass()).isEqualTo(WorkspaceScopedNeo4jGraphStore.class);
    }

    private static java.util.Map<String, Object> readSingleEntityProperties() {
        try (var driver = GraphDatabase.driver(
            NEO4J.getBoltUrl(),
            AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
        );
             var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            return session.executeRead(tx -> tx.run(
                """
                MATCH (entity:Entity)
                RETURN properties(entity) AS props
                """
            ).single().get("props").asMap());
        }
    }

    private static java.util.Map<String, Object> readSingleRelationProperties() {
        try (var driver = GraphDatabase.driver(
            NEO4J.getBoltUrl(),
            AuthTokens.basic("neo4j", NEO4J.getAdminPassword())
        );
             var session = driver.session(SessionConfig.forDatabase("neo4j"))) {
            return session.executeRead(tx -> tx.run(
                """
                MATCH ()-[relation:RELATION]->()
                RETURN properties(relation) AS props
                """
            ).single().get("props").asMap());
        }
    }

    private static Driver recordingDriver(List<String> queries) {
        var emptyResult = (Result) Proxy.newProxyInstance(
            Result.class.getClassLoader(),
            new Class<?>[]{Result.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "hasNext" -> false;
                case "list" -> List.of();
                case "consume" -> null;
                case "close" -> null;
                default -> unsupported(method.getName());
            }
        );
        var tx = (TransactionContext) Proxy.newProxyInstance(
            TransactionContext.class.getClassLoader(),
            new Class<?>[]{TransactionContext.class},
            (proxy, method, args) -> {
                if ("run".equals(method.getName())) {
                    queries.add((String) args[0]);
                    return emptyResult;
                }
                return unsupported(method.getName());
            }
        );
        var session = Proxy.newProxyInstance(
            Driver.class.getClassLoader(),
            new Class<?>[]{org.neo4j.driver.Session.class},
            (proxy, method, args) -> {
                if ("run".equals(method.getName())) {
                    queries.add((String) args[0]);
                    return emptyResult;
                }
                if ("executeRead".equals(method.getName()) || "executeWrite".equals(method.getName())) {
                    return invokeTransactionCallback(args[0], tx);
                }
                if ("close".equals(method.getName())) {
                    return null;
                }
                return unsupported(method.getName());
            }
        );
        return (Driver) Proxy.newProxyInstance(
            Driver.class.getClassLoader(),
            new Class<?>[]{Driver.class},
            (proxy, method, args) -> {
                if ("verifyConnectivity".equals(method.getName()) || "close".equals(method.getName())) {
                    return null;
                }
                if ("session".equals(method.getName())) {
                    return session;
                }
                return unsupported(method.getName());
            }
        );
    }

    /**
     * Driver whose native degree-count query fails (statement or server error), while the
     * relation-materialization query the fallback path issues answers with one incident relation
     * for {@code e1} and {@code e2} and none for anything else.
     */
    private static Driver nativeDegreesFailingDriver(List<String> queries) {
        var relation = Values.value(Map.of(
            "relation_id", "r1",
            "src_id", "e1",
            "tgt_id", "e2",
            "keywords", "knows",
            "description", "e1 knows e2",
            "weight", 0.9d,
            "source_id", "chunk-1",
            "file_path", ""
        ));
        var records = List.of(fakeRelationRecord("e1", relation), fakeRelationRecord("e2", relation));
        var cursor = new AtomicInteger();
        var fallbackResult = (Result) Proxy.newProxyInstance(
            Result.class.getClassLoader(),
            new Class<?>[]{Result.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "hasNext" -> cursor.get() < records.size();
                case "next" -> records.get(cursor.getAndIncrement());
                case "consume", "close" -> null;
                default -> unsupported(method.getName());
            }
        );
        // Bootstrap DDL runs through auto-commit session.run(...).consume() on every store
        // construction; the fake only needs an empty consumable result for that path.
        var bootstrapResult = (Result) Proxy.newProxyInstance(
            Result.class.getClassLoader(),
            new Class<?>[]{Result.class},
            (proxy, method, args) -> switch (method.getName()) {
                case "hasNext" -> false;
                case "list" -> List.of();
                case "consume", "close" -> null;
                default -> unsupported(method.getName());
            }
        );
        var tx = (TransactionContext) Proxy.newProxyInstance(
            TransactionContext.class.getClassLoader(),
            new Class<?>[]{TransactionContext.class},
            (proxy, method, args) -> {
                if ("run".equals(method.getName())) {
                    var query = (String) args[0];
                    queries.add(query);
                    if (query.contains("AS degree")) {
                        throw new RuntimeException("native degree counting unavailable");
                    }
                    return fallbackResult;
                }
                return unsupported(method.getName());
            }
        );
        var session = Proxy.newProxyInstance(
            Driver.class.getClassLoader(),
            new Class<?>[]{org.neo4j.driver.Session.class},
            (proxy, method, args) -> {
                if ("run".equals(method.getName())) {
                    queries.add((String) args[0]);
                    return bootstrapResult;
                }
                if ("executeRead".equals(method.getName()) || "executeWrite".equals(method.getName())) {
                    return invokeTransactionCallback(args[0], tx);
                }
                if ("close".equals(method.getName())) {
                    return null;
                }
                return unsupported(method.getName());
            }
        );
        return (Driver) Proxy.newProxyInstance(
            Driver.class.getClassLoader(),
            new Class<?>[]{Driver.class},
            (proxy, method, args) -> {
                if ("verifyConnectivity".equals(method.getName()) || "close".equals(method.getName())) {
                    return null;
                }
                if ("session".equals(method.getName())) {
                    return session;
                }
                return unsupported(method.getName());
            }
        );
    }

    private static Record fakeRelationRecord(String entityId, Value relation) {
        return (Record) Proxy.newProxyInstance(
            Record.class.getClassLoader(),
            new Class<?>[]{Record.class},
            (proxy, method, args) -> {
                if ("get".equals(method.getName())) {
                    return switch ((String) args[0]) {
                        case "entityId" -> Values.value(entityId);
                        case "relation" -> relation;
                        default -> throw new UnsupportedOperationException("Unsupported record key: " + args[0]);
                    };
                }
                return unsupported(method.getName());
            }
        );
    }

    private static Object invokeTransactionCallback(Object callback, TransactionContext tx) throws Exception {
        try {
            return callback.getClass().getMethod("execute", TransactionContext.class).invoke(callback, tx);
        } catch (InvocationTargetException exception) {
            // Unwrap the reflective wrapper so failures raised inside the transaction callback
            // surface the way the real driver surfaces them (the callback's own runtime
            // exception), keeping failure-injection fakes faithful to production behaviour.
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw exception;
        }
    }

    private static Object unsupported(String methodName) {
        throw new UnsupportedOperationException("Unsupported proxy method: " + methodName);
    }
}
