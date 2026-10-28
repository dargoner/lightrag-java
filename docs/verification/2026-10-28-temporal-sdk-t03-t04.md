# SDK T03 / T04 编译与交付核验

执行日期：2026-10-28。状态：**CODE_DONE（TD-01 与 TD-03 的 SDK 增量已交付；全量 `lightrag-core` 单测 2450 例通过）；未做平台业务/存储端到端验收。**

## 环境与实际命令

- 仓库：`D:/ai-code/lightrag-java`；Java 17；Gradle wrapper 8.14.3。
- 显式 `JAVA_HOME=C:/Program Files/Java/jdk-17`，`JAVA_TOOL_OPTIONS=-Dfile.encoding=UTF-8`。
- 最终执行：

```powershell
$env:JAVA_HOME='C:/Program Files/Java/jdk-17'
$env:JAVA_TOOL_OPTIONS='-Dfile.encoding=UTF-8'
./gradlew.bat compileJava compileTestJava :lightrag-core:jar --console=plain --offline
```

结果：**BUILD SUCCESSFUL，31s，11 actionable tasks（3 executed / 8 up-to-date）**，候选 JAR 时间为 11:40:52 +08:00。core / rdf / starter / demo 的生产及测试源码均完成编译校验，没有运行任何 test task。仅见既有过时 API / unchecked 警告。

首轮 core 编译发现解析字段误加到实体构造处，已移至关系解析并重新编译成功；未通过排除源码掩盖错误。后续每轮修改后均重新编译，以上为最终结果。该编译命令记录的是本轮早期的编译校验；最终测试与产物证据以下方“回归源码/候选产物”章节的运行结果为准。

`git diff --check` 通过。使用 Java 17 的 javap 核对候选 JAR，确认 Builder.from、Context.edges，以及 Context 的 2 / 4 / 5 参构造器均已入包。

## 候选产物

| 项目 | 实际值 |
| --- | --- |
| 当前项目坐标 | io.github.dargoner:lightrag-core:0.33.0-SNAPSHOT |
| 候选路径 | D:/ai-code/lightrag-java/lightrag-core/build/libs/lightrag-core-0.33.0-SNAPSHOT.jar |
| 文件大小 | 2666698 bytes（含 TD-01 v1.1 与 TD-03 的最终候选） |
| SHA-256 | 8c4b4594d395e4e951a972ee46b2dc814e7e955365eca310a493eea3747036ab |
| 本地安装 | `:lightrag-core:publishToMavenLocal` 2026-10-28 17:37 +08:00，安装到 `E:/Maven/.m2/repository/io/github/dargoner/lightrag-core/0.33.0-SNAPSHOT/`；安装后再次核对 JAR 大小/hash 与候选一致 |
| 上一候选备份 | 2646088 B / `69025db548f76efbfa3401d204be79447bcb7e825b662416f3745f62e3e12a57`，连同 pom/module/sources/javadoc/metadata 备份到 `E:/Maven/.m2/backup/lightrag-core-0.33.0-SNAPSHOT-20261028-1533/`（含 SHA256SUMS.txt） |
| 更早候选 | 修复前候选 2645109 B / `44f214d0…e1a467`，备份为 `aiplatform/_tmp_verify/sdk-backup/lightrag-core-0.33.0-SNAPSHOT-20261028-1216.jar` |
| 平台 Maven 缓存 | 已由本次本地安装替换；平台实际解析路径与哈希见 aiplatform T05 记录 |

javap 已核对入包：`TemporalGraphView.PairEdgePage`（5 参记录及访问器）、`TemporalGraphView.edgesBetween` 6/7 参 default 方法、`TemporalPairResolutionLimits`（含 `defaults()`）、`TemporalResolutionBudget`、`SourceTextProof`。上一版 JAR 中的包内静态 `GlobalQueryStrategy.resolveTemporalEdges` 已删除，不再作为交付 API。

版本号未调整；同坐标的新候选不能仅凭 SNAPSHOT 名称与旧缓存区分，T05 接入时必须核对产物 hash 和来源。

## 回归源码

| 文件 | 覆盖 |
| --- | --- |
| indexing/TemporalAssertionValidatorTest.java | 中英文绝对日期、带偏移时间、UTF-16、重复 quote、无效 span、重叠、借用/不一致/非法/相对日期、空 quote、无日期计数 |
| indexing/AssertionIngestWriterTest.java | 原文日期进入真实断言、ASSERTION_ONLY 不继承文档窗口、REQUIRED 拒绝、显式 TIMELESS；保留既有 DOCUMENT_ONLY 用例 |
| indexing/KnowledgeExtractorTest.java | 新字段解析且不混入 attributes |
| indexing/SnapshotTemporalEvidenceTest.java | 新旧 JSON 快照、重建时证据和原文传递 |
| api/QueryRequestTest.java | 全部请求字段复制与单字段覆盖 |
| query/TemporalEvidenceFlowTest.java | LOCAL/GLOBAL 来源反置、多谓词多跳、共享 chunk、引用开关、完整性三态、配额前过滤、父块后过滤 |
| query/TemporalShortcutWiringTest.java | 旧 one-shot 时间能力不绕过新来源契约；假时态边显式给出来源 |
| query/GlobalTemporalResolutionTest.java | 真实入库后 GLOBAL 普通关系命中解析到谓词边说；同一实体对多谓词/双向各自保留；配对扫描不完整时 `TEMPORAL_SCAN_INCOMPLETE` |
| query/TemporalPairResolutionBudgetTest.java | 同对只扫描一次、反向命中同对分组、重复种子取最大分、跨对边拒绝、陈旧种子诊断、游标循环、无限空页耗尽、请求级页预算跨对共享、deadline、不完整页不当作空结果 |
| indexing/TemporalSourceTextProofTest.java | 原文逐字 UTF-8 SHA-256 固定向量、抽取附加证明、证明不进入业务幂等键、模型伪造证明被覆盖、H1→H2 抛 `TEMPORAL_SOURCE_TEXT_INCONSISTENT` 且保留 H1、无证明旧断言不被改写 |
| indexing/SnapshotTemporalEvidenceTest.java | 快照 JSON 证明字段往返、旧行保持 null 且不输出该字段、旧快照仍可反序列化 |
| temporal/projection/DefaultTemporalGraphViewTest.java | `edgesBetween` 解析 projection-only 边且不伪造来源，端点反置仍匹配 |

以上均位于 `lightrag-core/src/test/java/io/github/lightrag/`。执行结果（2026-10-28）：

- 定向：TD-01/TD-03 触及的测试类（`GlobalTemporalResolutionTest`、`TemporalPairResolutionBudgetTest`、`DefaultTemporalGraphViewTest`、`TemporalSourceTextProofTest`、`SnapshotTemporalEvidenceTest`、`KnowledgeExtractor(Attribute)Test`、`DefaultAttributionResolver(Attribute)Test`）合并运行，失败 0。
- 全量：`./gradlew :lightrag-core:test`（Java 17，`JAVA_TOOL_OPTIONS=-Dfile.encoding=UTF-8`），最终运行 BUILD SUCCESSFUL 16m42s；结果目录 252 个 `TEST-*.xml`，聚合 **tests=2450, failures=0, errors=0, skipped=32**（跳过项为 Docker/testcontainers 类环境测试）。
- 首轮全量曾出现 1 例失败：`LegacyConstructorAllowlistTest` 因新增调用点使允许清单行号 53→54 漂移；按新行号修正清单并通过，未删除断言或排除测试。TD-03 引入证明字段后，`KnowledgeExtractor*` 与 `DefaultAttributionResolver*` 的期望值改为携带对应 chunk 的原文 hash，断言本身未放宽。
- 修复过程中发现 `TemporalResolutionBudget` 的起始时间来自可注入时钟、超时判定却用 `System.nanoTime()`，已改为同一时钟并补 deadline 用例。
- 仅 `lightrag-core` 执行；rdf/starter/demo 模块测试未运行。存储集成、平台业务验收不在本记录范围。

### TD-01：GLOBAL 普通关系 ID 解析（编码设计 v1.1）

- 问题：GLOBAL 向量命中返回普通实体对关系 ID（`rel-` + md5(srcId+tgtId)，不含谓词），直接当作时态 edgeId 读取会得到空边，事实来源无法回传。
- 身份：普通关系 ID 与 `FactIdentity.edgeId` 算法互不混用，不按前缀/长度推断，也不“先查一种、查不到换一种”。陈旧向量种子（`loadRelations` 无记录）跳过并记录 `relation_seed_stale` 诊断；读取异常继续按活动查询失败规则传播。
- SDK 接口：`TemporalGraphView` 新增 default `edgesBetween(...)`（6 参与带共享预算的 7 参重载）与不可变 `PairEdgePage(edges, nextCursor, hasMore, complete, scannedEdges)`；default 抛 `TEMPORAL_UNSUPPORTED`。`DefaultTemporalGraphView` 实现为对端点对的 `findAdjacent(BOTH)` 物理分页扫描：逐页计入 `storePagesRead`/`rawAssertionsRead`，过滤到确切端点对后按 edgeId 聚合；未钉住事务时间时补投影-only 候选（有断言历史或不适配端点对则跳过）。
- 预算：`TemporalPairResolutionLimits` 默认 pageSize=200、每对 100 页 / 10000 原始断言、每请求 50000 原始断言 / 5000 页、deadline 30s；调用方不可关闭任何上限。每次存储调用前检查中断与 deadline，每页累计请求级预算。
- GLOBAL 解析：`TemporalRelationSeedResolver` 每个查询一个实例，按 `PairKey(workspace, 有序端点)` 归一、同对取最大分，每对只扫描并缓存一次；解析结果按 `EdgeKey(workspace, edgeId)` 去重取最大分，校验边端点必须属于该对。空/循环游标、`hasMore=true` 的不可推进页、`complete=false` 或预算耗尽一律抛 `TEMPORAL_SCAN_INCOMPLETE` 并记录 `relation_pair_scan_incomplete`，不会伪装成“无边”。
- 评分与来源：命中原评分传给该对解析出的每条边，重复命中不加权；`ScoredRelation` 携带该边的 `EdgeTemporalEvidence`，来源只用视图上的 assertion/chunk 引用。
- 验证：`GlobalTemporalResolutionTest` 使用正常 `IndexingPipeline` 入库（非手工注入时态向量）覆盖单谓词解析与同对多谓词/双向；`TemporalPairResolutionBudgetTest` 覆盖缓存、最大分、诊断、预算与完整性反例；`DefaultTemporalGraphViewTest` 覆盖 projection-only。

### TD-03：原文证明与 lineage（SDK 增量）

- `SourceTextProof.sha256(text)`：对实际参与抽取的原始 chunk 字符串按 UTF-8 直接计算小写 64 位 hex，不做 trim/换行/大小写/Unicode 归一。
- `ExtractedRelation.sourceTextSha256`（新增组件，旧 5/6/12 参构造仍可用）由 `KnowledgeExtractor` 用本次 chunk 原文生成；gleaning/refinement 合并时逐 chunk 重定位，跨 chunk 不复用窗口坐标或 hash。`DefaultAttributionResolver` 对每个目标 chunk 用其原文重新计算并重新定位 quote，无法在该 chunk 唯一出现的 quote 不写入。
- `AssertionIngestWriter` 把证明保存到断言保留属性 `__lightrag_source_text_sha256`：该键从业务 attributes 中剥离后再构造 `FactIdentity.idempotencyKey`，因此证明有无不改变业务幂等；append 返回后比对实际存储行的 hash —— 相同即幂等成功；存储行缺 hash 而新计算有值记为 `source_proof_repair_required` 并保持既有行；两者都有但不一致抛 `TEMPORAL_SOURCE_TEXT_INCONSISTENT`，不覆盖旧行、不写半状态。
- `EdgeSourceRef` 增加 `sourceRevisionId` / `sourceTextSha256` / `evidence`（保留 4 参构造）；`DefaultTemporalGraphView` 聚合 accepted assertions 时从存储行取证明，查询时不重新读取正文、不按当前正文回填历史 hash。`ScoredChunk` / `QueryResult.Context` 增加 `originChunkIds`，父块展开、合并与重排保持原始来源。
- 快照/JSON：`DocumentGraphSnapshotStore.ExtractedRelationRecord`、`SnapshotPayload`、PostgreSQL/MySQL/ArcadeDB codec 与文件快照往返保留字段；旧快照缺字段仍可读，不新增表或索引。

## 边界与下一步

实现与兼容说明见 [交付说明](../release-notes/2026-10-28-java-lightrag-temporal-fact-evidence.md)。T05 的本地安装与平台解析/编译已完成（见上文候选产物与 aiplatform `docs/verification/2026-10-28-temporal-t05.md`）；TD-03 的平台消费（来源核验、资格与引用）仍属 T10–T12，T15 的授权测试与平台 T12 指标聚合仍需按任务规划完成。

本 SDK 增量只提供证明与 lineage 的载体和写入校验；没有新增备份/修复 CLI，也没有对既有断言做批量回填。真实 MySQL/PostgreSQL/Neo4j/ArcadeDB 的外部存储入库回归不在本次范围。

未提交、未推送、未发布到远端仓库，未改版本，未启动服务、数据库或容器，未改真实数据。保留本轮前的 release checklist 修改和全部无关未跟踪目录。
