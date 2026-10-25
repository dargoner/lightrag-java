# lightrag-java 时态边与文档时效发行说明（2026-10-24）

本说明覆盖“本体时间 profile + 关系断言 + 谓词级时间边投影 + 文档时效/生命周期 + 双时间查询”
整体交付。发布形态为一次 minor 版本，`lightrag-core`、`lightrag-rdf`、Spring starter/demo 与
宿主迁移脚本同版本发布。

规划来源：`docs/superpowers/plans/2026-10-22-java-lightrag-ontology-temporal-edge-target-plan.md`。

## 升级前必读

### 1. 关系从“描述字符串”升级为断言

- 图上的边现在由**谓词级边身份**标识：`(workspaceId, relationType, directionality, src, tgt)`，
  同一对端点的不同谓词是不同物理边；DIRECTED 的方向参与身份，SYMMETRIC 归一化端点顺序。
- 旧关系导入时映射到派生边 ID，并保留 `legacyRelationId` 属性；旧 ID 可继续解析。
- 断言 append-only，版本、证据、参与者、有效期、`knownAsOf` 事务时间永久保留；没有 TTL、定时
  prune 或后台清理。废止/替代/撤回都是状态转换，不是删除。
- 边只是派生读模型，断言层是真相。自然到期不删边；只有墓碑或“无任何事务活跃断言”才删除。

### 2. 快照与内容导出升级，旧 SDK 不能读取新格式

- `SnapshotManifest` 升级到 **v3**，`ContentExport` 升级到 **v2**，新增 `temporalStates`
  （断言、文档时效、投影、outbox）与水位/计数元数据。
- **旧 SDK 读取 v3/v2 会失败，没有降级读取模式。**升级与回退必须协调进行，不能只回退 SDK
  而保留新快照。
- v1 内容导出仍可导入：关系回填为 `timeUnknown=true`、`validitySource=ASSERTION_ONLY` 的断言，
  文档回填为 `validityUnknown=true`、`status=UNKNOWN`；同时生成 outbox 事件。
- 升级前请同时备份：快照 v3、内容导出 v2、关系库、图库、向量库，并记录 outbox 水位与本体
  `contractHash`。

### 3. 迁移需要冻结窗口，不提供双读/双写

迁移工具 `LegacyTemporalMigration` 的步骤：

1. M2 预填：旧关系/文档转为未知时间断言与未知时效文档；
2. M3 冻结后最终对账：逐身份/内容比对（含删除），变化写显式 supersede link，消失的源写
   `RETRACTED` 且 `endReason=LEGACY_SOURCE_MISSING`；
3. M4 重建投影、追平 outbox、校验版本/边数、原子切换读取；
4. 解冻写入，旧边/旧映射保留只读审计期。

迁移可重入；解冻前可回滚，解冻后只允许前滚或从备份恢复（见回滚预案
`2026-10-24-java-lightrag-temporal-edge-rollback.md`）。

### 4. 默认查询语义变化

- 显式 `temporal=none` 保持旧行为；时间相关查询默认按文档现行性过滤
  （`DocumentStatusFilter.IN_FORCE`）。
- `asOf` 与 `from/to` 互斥；`LATEST_IN_FORCE` 要求非空 `documentScope` 且不能同时给
  `from/to`，缺失时返回 `SCOPE_REQUIRED`，不回退为“全库最新”。
- “最新政策”按 `documentScope` 内**已知命中窗口起点**排序；发布时间不冒充生效时间；无现行
  文档返回明确空状态；并列/冲突保留。
- 跨年比较由宿主逐年查询完成，服务端不提供 `change` 字段或变更 API。
- 严格查询（`TimeUnknownPolicy.EXCLUDE/REQUIRE`）不混入未知时间事实；结果不足不放宽过滤。

### 5. 文档时效与条款

- 支持 PUBLISH/AMEND/REPEAL/SUPERSEDE/SUSPEND/RESUME/CORRECT；更正按事件顺序累计应用。
- 首发 `ValiditySource` 仅支持 `ASSERTION_ONLY` 与 `DOCUMENT_ONLY`；
  `DOCUMENT_FALLBACK`/`DOCUMENT_CLIPPED` 写入返回 `UNSUPPORTED_VALIDITY_SOURCE`，不静默降级。
- `ASSERTION_ONLY` 事实不受来源文档废止影响；`DOCUMENT_ONLY` 事实在文档失效后默认查询零泄漏。
- 条款级窗口、暂停/恢复、起点未知 + 已知结束、同日事件排序均有测试覆盖。

### 6. 后端能力分级（A/B/C）

| 级别 | 条件写 | 墓碑 | 读取可用性 | 首发实现 |
|---|---|---|---|---|
| A | 是 | 是 | 可用 | Neo4j、Memgraph、AGE、MySQL 表、PostgreSQL 表、FalkorDB、InMemory（仅测试/演示） |
| B | 是 | 否 | 仅无删除谓词 | 首发无内置后端；运行时按 C 处理删除 |
| C | 否 | 否 | 失锁后绕过，直到完成恢复屏障 | Nebula |

- 任何后端都不承诺“接管后拒绝所有在途旧写”。A/B 的条件写只保证旧版本不能覆盖新版本；
  C 的条件拒绝是 best effort。
- B 级一旦需要删除，先持久化独立 incident（`DELETE_ON_UNSAFE_LEVEL`）再处理投影，读取绕过该投影；
  incident 与投影负载分开存储，条件写、重建、删除与墓碑都不会清除它。仅重建不会恢复读取；唯一恢复
  路径是升级为 A（条件写 + 墓碑）并完成校验重建后调用 `EdgeProjector.recover`（C 级排空屏障不能
  替代 A 级墓碑）。B 级不物理删除投影行：删除会同时抹掉围栏与唯一证据。B 仍只作为契约路径，不用于
  生产声明。
- C 级失锁后读取永久绕过，除非同时证明：①旧执行者进程已停止并确认退出；②远端已接受请求均已
  执行或终止（远端排空证明）；③重建完成并通过版本/边数校验。客户端超时或进程退出本身不算证据。
- 失锁时持久化一条独立 incident，因此进程重启后即使内存屏障为空，读取仍绕过该投影；干净重建、
  条件写与删除都不会清除它，只有 `EdgeProjector.recover` 在屏障接受证据后才会清除。失锁时若该边
  尚无投影行，保存的重建结果同样要经过显式 recovery 才恢复读取。
- ArcadeDB 首发不支持 temporal，显式返回 `TEMPORAL_UNSUPPORTED`。
- 向量写入优先 `VersionedVectorStore.saveIfNewer((sourceWatermark, projectionVersion))`；不支持
  条件写的后端标记 `VECTOR_FENCING_UNSUPPORTED`，召回标 `recallGuarantee=NONE`，按 C 级处理。

### 7. 实体合并与历史

- 合并/撤销不 UPDATE 旧断言参与者；新写入保留原始实体 ID。
- `factGroupId` 按 alias 快照确定性计算，不持久化映射；连续合并 `A→B→C`、部分撤销后仍可正确
  分组；`knownAsOf` 能复现合并前身份。
- 时间点 alias 快照通过 `AliasSnapshotProvider.at(knownAsOf)` 选择；解析器必须传递闭包并拒绝
  环，环必须抛出 `TemporalValidationException(TEMPORAL_ALIAS_CYCLE)`，查询引擎会把该诊断原样
  抛出而不是吞掉后回退为未合并分组。
- 首发只提供快照选择契约 `executeWithAliasSnapshots(AliasSnapshotProvider)`；生产 alias 版本表
  由宿主实现 provider 并注入。provider 为空时按恒等映射处理，不推断合并历史；旧
  `execute(..., aliasResolver)` 仍接受调用方提供的固定解析器。
- 基数准入使用规范 ID 锁键，并在取得 `alias_version` 共享锁后做当前读；并发首次插入只有一个
  成功。

### 8. 观测与运维

- 关注 `OutboxLag`、投影失败/死信、`projectionDirty` 边数、查询差异与慢查询。
- 死信不被认领；`next_attempt_at` 指数退避生效；租约过期可被重新认领。
- 服务启动不做全量重放，只续消费未完成事件；全量一致性由显式 `rebuild` 命令触发。
- 仓库内硬门禁：`OutboxLag` p95 < 1 分钟（真实 `EdgeProjector` 消费）、
  `OntologyHashStability` = 100%。`QueryP95Overhead` ≤ 25% 与 `IngestP95Overhead` ≤ 20% 在内存
  探针下只作诊断输出：纯 CPU 微秒抖动无法代表后端往返，必须在目标数据库上复测后才可作为发布
  门禁。

## 验证与证据

- 共享领域/文档/断言/投影/查询/抽取测试：`lightrag-core/src/test/java/io/github/lightrag/temporal/**`
- 六后端投影契约与能力矩阵：`lightrag-core/src/test/java/io/github/lightrag/storage/temporal/**`
- 故障注入（A/B/C、租约、墓碑、B 降级、C 排空屏障、崩溃恢复、rebuild 幂等）：
  `lightrag-core/src/test/java/io/github/lightrag/temporal/projection/ProjectionFaultInjectionTest.java`
- 12 指标评测：`evaluation/temporal/policy_dataset.json`、
  `lightrag-core/src/test/java/io/github/lightrag/temporal/eval/TemporalEvaluationGateTest.java`；
  报告写入 `build/temporal-evaluation/latest-report.json`
- SLO 探针：`lightrag-core/src/test/java/io/github/lightrag/temporal/ops/TemporalOperationsSloTest.java`；
  报告写入 `build/temporal-evaluation/slo-report.json`
- 快照/迁移：`lightrag-core/src/test/java/io/github/lightrag/persistence/**`

说明：SLO 探针是确定性的内存探针。outbox 探针运行真实 `EdgeProjector` 消费并以墙钟计量；
查询/写入开销只输出诊断值（`gated=false`），不加存储下限来凑比例。正式发布仍需在目标后端上
按同一数据集复测延迟门禁。

## 已知限制（首发）

- `DOCUMENT_FALLBACK`/`DOCUMENT_CLIPPED` 未实现，写入显式报错。
- 条款级覆盖首发只支持 `DOCUMENT_ONLY` 继承；不支持构造显式报错，不静默降级。
- 服务端不提供跨年“变更”API，由宿主逐年查询比较。
- 无内置 B 级后端；B 为契约与恢复路径预留。
- 历史图归档不提供；版本回滚不等于图回滚。
- InMemory 实现仅用于测试/演示，不作为生产能力声明。
