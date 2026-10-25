# 时态边与文档时效交付检查清单核对（2026-10-24）

对照规划 §15.4。状态：

- **通过**：本仓库自动化测试或代码/配置检查已覆盖；
- **部分**：契约/单元测试通过，但需要目标环境或真实后端复验；
- **待环境**：依赖外部数据、部署或浏览器，本仓库无法单独证明。

| # | 检查项 | 状态 | 证据 |
|---|---|---|---|
| 1 | 本体契约 v2 与旧 hash 冻结通过 | 通过 | `lightrag-core/src/test/java/io/github/lightrag/ontology/**`；`OntologyJsonCodec.contentHash/fullContentHash` |
| 2 | 统一抽取契约金样通过 | 通过 | `lightrag-core/src/test/java/io/github/lightrag/temporal/extraction/**`、既有抽取契约测试 |
| 3 | 文档有效期/生命周期事件/条款级覆盖测试通过 | 通过 | `temporal/document/DocumentLifecycleReducerTest`、`temporal/document/InMemoryDocumentValidityStoreTest` |
| 4 | 生命周期事件可独立重建窗口（5 年、无日期、同日排序、更正载荷） | 通过 | `DocumentLifecycleReducerTest` 覆盖 PUBLISH/AMEND/CORRECT/SUSPEND/RESUME/REPEAL/SUPERSEDE |
| 5 | `DOCUMENT_*` 继承正确；`ASSERTION_ONLY` 不受文档状态影响 | 通过 | `temporal/e2e/TemporalPolicyCorpusE2ETest#assertionOnlyFactsSurviveTheRepealOfTheirSourceDocument` 等 |
| 6 | 已废止/被替代文档默认查询零泄漏；溯及既往 `asOf`/`knownAsOf` 正确 | 通过 | `TemporalPolicyCorpusE2ETest#repealedDocumentsStayQueryableForAudit`、`#correctionsUseTransactionTimeWhileServingTheVersionValidAtAsOf` |
| 7 | 无定时任务/TTL；文档/事件/断言永久保留 | 通过 | 代码检查：无 timer/TTL/prune；发行说明与回滚预案明确永久保留 |
| 8 | 旧数据回填 `validityUnknown`/`ASSERTION_ONLY` | 通过 | `E2ELightRagTest#importDataBackfillsVersionOneExportWithUnknownTemporalState` |
| 9 | 断言/证据/outbox 同事务；租约/认领/版本分配可恢复 | 通过 | `storage/temporal/TemporalJdbcStoresContractTest`、`temporal/projection/ProjectionFaultInjectionTest`、`EdgeProjectorTest` |
| 10 | 谓词级边身份/方向/对称/旧 ID 映射；workspace 参与 edgeId | 通过 | `TemporalSharedDomainTest`、`FactIdentity`、`TemporalEdgeCodecTest` |
| 11 | 双时间版本选择；历史查询不返回已被更正的旧版本 | 通过 | `TemporalPolicyCorpusE2ETest#correctionsUseTransactionTimeWhileServingTheVersionValidAtAsOf` |
| 12 | 基数按 `factGroupId`；`perTimePoint`；并发首次插入；多值 `ordinal` | 通过 | `temporal/assertion/CardinalityGuardTest`、`InMemoryRelationAssertionStoreTest` |
| 13 | 四通道过滤先于排序；严格查询无未知泄漏；视图邻接/度数/逐跳/OneShot | 通过 | `TemporalPolicyCorpusE2ETest`、`DefaultTemporalGraphViewTest`、`TemporalShortcutWiringTest` |
| 14 | 年度政策按窗口相交；`asOf`/`from-to` 互斥 | 通过 | `temporal/eval/TemporalEvaluationGateTest`、`TemporalPolicyCorpusE2ETest` |
| 15 | 最新政策在 `documentScope` 内取最新；缺范围 `SCOPE_REQUIRED`；并列/冲突/无现行正确 | 通过 | `TemporalEvaluationGateTest`、政策评测数据集 `q-latest-*` |
| 16 | 查询意图解析与回显（年度、最新、发布 vs 生效） | 通过 | `temporal/query/**`、评测数据集 `YEAR`/`LATEST`/`RETRO` 类别 |
| 17 | 年度/最新结果完整性标记（候选数、完整、截断原因、unknown 排除） | 通过 | `TemporalPolicyCorpusE2ETest`、`TemporalQueryEcho` 断言 |
| 18 | 跨年问题由宿主逐年查询；服务端无 `change` API | 通过 | 设计检查：无 `change` 字段；发行说明“已知限制” |
| 19 | 六后端 parity；ArcadeDB 显式 `TEMPORAL_UNSUPPORTED`；内存仅测试 | **部分** | `TemporalProjectionCapabilityMatrixTest`、`AbstractTemporalProjectionStoreTest`、`TemporalJdbcStoresContractTest`；真实数据库集成需目标环境复验 |
| 20 | 快照 v3/内容导出 v2 迁移；冻结 + 回填 + 原子切换 | 通过 | `persistence/**`、`E2ELightRagTest#importDataBackfills...`、`LegacyTemporalMigrationTest` |
| 21 | RDF/SHACL 首发子集往返与不支持报告 | 通过 | `lightrag-rdf` 测试（含文档时效/生命周期映射） |
| 22 | aiplatform 页面与 API E2E（时效编辑/时间线/废止标注） | **部分** | devnew4 + 升级后 SDK 的 API 全生命周期已实测：本体导入/改名、提案 freeze/approve/apply→v2、回滚 v1↔v2、RDF 导出（26 KB Turtle）、RDF 预检 `valid=true`、RDF 导入→提案 approve/apply→ACTIVE v1、KB 创建与绑定（pinned v2）、本体审计 `COMPLETE` 且指纹一致、图总览/时态邻域接口 200；浏览器 UI 因登录需人工输入凭据未自动化，真实部署仍待复验 |
| 23 | 两个 workspace 同 ID 隔离 | 通过 | `TemporalPolicyCorpusE2ETest#workspaceIsolationCoversDocumentsAssertionsAndProjections`、`ProjectionFaultInjectionTest#outboxIsolatesWorkspaces...` |
| 24 | 故障注入（租约/崩溃/旧事件晚到/版本冲突/消费者过校验后暂停再接管）后边与断言一致 | 通过 | `ProjectionFaultInjectionTest` 覆盖 A/B/C、B 降级与无行脏标记、C 无行失锁、C 延迟写持续阻断到校验恢复、A 接管载荷完整保留、无关脏边不影响健康投影边、崩溃恢复、租约到期后被接管的在途消费者、rebuild 幂等 |
| 25 | 实体合并后旧断言历史不变，`knownAsOf` 可复现合并前身份 | **部分** | `EntityAliasHistoryTest` 覆盖合并/连续合并/部分撤销/原始参与者不变/`AliasSnapshotProvider` 按 `knownAsOf` 选快照/环抛 `TEMPORAL_ALIAS_CYCLE`；生产 alias 版本表仍需宿主实现并注入 |
| 26 | `czgjj-domain` ACTIVE v1 / versions `[1]` / hash 不变 | **部分** | devnew4 实测：`czgjj-domain`（id 2112213036739174402）仍为 ACTIVE v1、versions 仅 `[1]`、definitionHash `d194218f…a70b` 与升级前一致；生产部署环境仍需复核 |
| 27 | 旧 E2E KB、旧查询金样无回归 | **部分** | r28 修订全量 `:lightrag-core:test` + `:lightrag-rdf:test` 通过（2,555 项、0 失败、32 跳过，25m42s）；旧外部 E2E 知识库与生产查询金样仍需环境复验 |
| 28 | 性能/outbox 指标达标 | **部分 / 待环境** | `temporal/ops/TemporalOperationsSloTest` 硬门禁：outbox lag p95 < 60s（真实投影消费）、本体 hash 稳定；查询/写入开销为内存诊断值（`gated=false`），必须在目标后端复测后才可判定达标。报告 `build/temporal-evaluation/slo-report.json` |
| 29 | 文档/发布说明/回滚预案完成 | 通过 | 本目录三份文档 |

## 本轮测试记录

> 基线说明：以下“通过”结果对应 2026-10-25 的 r28 修订（持久化隔离版本栅栏 + 旧重复计数器合并）。r24–r28 修复涉及 store/outbox/barrier 的单调 `quarantineRevision`、view/capture 双端栅栏、Neo4j/Memgraph 重复计数器在写锁内单调合并、唯一约束安装重试。该修订已通过定向门禁、全量回归与 Codex r28 批量复评。

```bash
./gradlew :lightrag-core:test :lightrag-rdf:test
./gradlew :lightrag-spring-boot-starter:test :lightrag-spring-boot-demo:test
```

- 结果（r28 修订，2026-10-25）：core + RDF `BUILD SUCCESSFUL`（25m42s）；2,555 项、0 失败、32 跳过（跳过为既有条件跳过）。
- 结果（r11 基线，早先一次全量）：core + RDF `BUILD SUCCESSFUL`（16m11s，0 失败）；starter 50 项、demo 56 项通过。
- 结果（r12 评审基线，即 r13 修改前的工作树）：core 全量 2,354 项、1 失败、32 跳过。失败为 `NebulaGraphStoreTest` 的索引清单未包含新增的 `idx_temporal_incident_workspace_edge`，r13 已修正该测试期望；该基线不得记作“0 失败”。
- 定向门禁（r28 修订）：
  - `./gradlew :lightrag-core:test --tests 'io.github.lightrag.storage.neo4j.WorkspaceScopedNeo4jGraphStoreTest' --tests 'io.github.lightrag.storage.memgraph.WorkspaceScopedMemgraphGraphStoreTest'`：Neo4j 30 项、Memgraph 11 项，0 失败。
  - 新增护栏 `bootstrapDoesNotRollBackARevisionBumpedByAnotherInstanceDuringConsolidation` 做了反向验证：旧“先读 max 再 SET”语义下最终 revision 为 7（断言 9 失败），当前“写锁内取最大值并保留最大节点”语义下为 9。
- 评审（r28，最终批量轮）：Codex `VERDICT: PASS`，无 MUST-FIX。前两次调用因 `workspace routing discovery` 超时未产出，第三次以 `gpt-6-sol` 完成；P2/nit 级观察按约定延后，不再单独开评审轮。

## 发布前仍需完成（环境相关）

1. 在目标 MySQL/PostgreSQL/Neo4j/Memgraph/FalkorDB/Nebula 上跑同一套存储契约与能力探针；
2. 在部署环境复核 `czgjj-domain` 的 ACTIVE v1、versions `[1]` 与 hash；
3. 复跑旧 E2E 知识库与查询金样，记录差异；
4. 浏览器实测 aiplatform：本体编辑器、时效编辑、时间线、查询 as-of/年度/最新/文档状态、冲突审核、RDF 页面；
5. 用真实后端数据复测 SLO，并留存报告。

上述项目完成前不应对外宣称“生产就绪”。
