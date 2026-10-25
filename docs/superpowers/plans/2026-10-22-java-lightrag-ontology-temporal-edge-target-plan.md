# Java LightRAG 本体契约 × 时态有效边目标态规划

**状态：** 目标态规划（r1 草案，未实施；所有结论均为待实现设计，不代表当前代码已具备）
**日期：** 2026-10-22
**适用范围：** `lightrag-java`（SDK，Java 17 / Gradle 多模块）与 `aiplatform`（宿主平台）
**前置文档：**
- `docs/superpowers/plans/2026-10-13-java-lightrag-ontology-extraction-and-governance-plan.md`（Phase 1）
- `docs/superpowers/plans/2026-10-19-java-lightrag-ontology-phase2-property-bootstrap-rdf-plan.md`（Phase 2，已实现）
- `docs/superpowers/specs/2026-10-19-java-lightrag-ontology-phase3-boundaries-and-decision-timing.md`（Phase 3 边界讨论）
- `lightrag-java-时态改造规划-v3.md`（双时间/EAVT/四通道的参考方案）

**本计划定位：** 把“本体路线改进”和“边本身时间有效”合并为**一个目标态**，不把任何一层留到后续阶段；下面的实施顺序只是依赖顺序，不是范围裁剪。

---

## 0. 结论先行

### 0.1 定稿决策

| # | 决策 | 理由 |
|---|---|---|
| 1 | 关系身份从“端点对”改为**谓词级、方向感知、工作区隔离**：`rel-md5(workspaceId, src, relationType, tgt)`；对称谓词在谓词内归一化端点顺序 | 同一对实体之间可能有多个谓词；当前实现会合并、丢方向、覆盖属性；断言级 ID 会让图拓扑和算法爆炸；不含 workspace 会让不同知识库同名实体撞边 |
| 2 | 采用**三层模型**：本体契约层 → 关系断言层（真相源）→ 图边投影层（读模型） | 既让边本身携带时间，又保留 LightRAG 的邻接/度数/路径/向量假设 |
| 3 | 图边**只投影稳定身份 + 完整时间窗口集合**，不把“当前摘要”当权威（最多保留非权威投影缓存）；查询按命中断言在读取时生成属性/描述 | 自然到期、未来生效、暂停恢复都会改变“当前”，但没有新写入；物化摘要必然过期或串值 |
| 4 | 时间采用**双时间轴**：有效时间 `validFrom/validTo` + 事务时间 `recordedAt/supersededAt/retractedAt`；**先按 `knownAsOf` 选事务可见版本，再判有效时间**；自然结束 ≠ 更正 | 查询既可问“2024-06-01 时事实是什么”，也可问“2024-06-01 时我们当时知道什么”；否则已被纠正的错误版本会因覆盖历史时间被重新带回 |
| 5 | 关系基数按**逻辑事实（`factId`）计数**：`CardinalityRule(keyRoles, cardinality, perTimePoint)`；同一事实的多来源/多窗口版本不重复计数；冲突默认人工审核 | 修复 v3 中“对全部参与者一起哈希”与“按断言行数计数”两处误判；两份文件佐证同一事实不应报冲突；绝不静默覆盖 |
| 6 | 抽取契约**单一来源**：`OntologyExtractionContract` 同时生成 JSON Schema、Prompt、校验规则、`contractHash` | 消除 prompt 与 validator 漂移；契约哈希进入断言溯源 |
| 7 | 本体路线补齐：实体继承、关系角色/方向/domain-range、属性约束、统一抽取契约、bootstrap 建议、治理差异、实体融合、RDF/SHACL | 六段式本体/RAG 管线中，当前只完成了“扁平类型 + 属性 + 软约束 + 有限 RDF” |
| 8 | 查询不新增 `QueryMode`；新增正交的 `TemporalQuerySpec`；四通道（实体/边/断言/切片）**先硬过滤再排序**，过滤不因结果不足而放宽 | 避免模式矩阵爆炸；避免用过期事实填 topK |
| 9 | 断言存储 + `projection_outbox` + 幂等投影器；六后端统一边字段，关系谓词作为属性而非动态边标签 | 跨图/向量/关系存储一致性；避免动态边标签造成 schema 爆炸 |
| 10 | 本体 JSON `schemaVersion` **条件升级**：无新字段的本体继续输出 v1 且 canonical hash 不变；只有含继承/约束/时间画像的本体写 v2 | 保证 `czgjj-domain` 仍为 ACTIVE v1、versions `[1]`、定义 hash 不变 |
| 11 | **文档时效独立建模**：法规/政策的生效、修订、废止、暂停、恢复作为文档层 `DocumentValidity` + append-only 生命周期事件；只有本体显式声明 `DOCUMENT_*` 的谓词才继承文档时效 | 法规有效性不等于事实真实性：把文档时效硬套到所有事实会误伤历史事件（如“某人在任”），完全不做又会让已废止政策被当作现行依据 |
| 12 | **所有新表的业务键、索引、查询与 outbox 都带 `workspace_id`**；store 方法显式接收 workspace | 现有表使用 `(workspace_id, id)` 复合主键；跨知识库同名 documentId/edgeId 不能互串 |
| 13 | **时间遍历统一走 `TemporalGraphView`**：邻接、度数、逐跳扩展、OneShot 快捷路径都必须接收时间规格；历史拓扑从断言层重建 | 只过滤初始候选会让路径穿过失效边，历史物理边不存在时也无法继续扩展，直接违背“边可按时间遍历” |
| 14 | **最新政策先限定事项/政策族候选范围，再按组取最新**；`documentTopK` 是软上限并返回截断标志 | 同机关新发一份无关文件不应把仍现行的政策淘汰掉；截断不能伪装成“没有” |
| 15 | **年度查询返回完整性标志**（候选总数、是否截断、unknown 排除数、时效未知文档数、原因）；不完整或适用性不可判定时明确“不保证完整” | 宿主逐年比较时，漏召回或未知时效会被误读成“新增/取消/无政策”；这是删除变更引擎后必须保留的基础能力 |
| 16 | **首发范围收缩**：n 元只支持单一 SUBJECT/OBJECT + 辅助角色；ValiditySource 先交 `ASSERTION_ONLY`/`DOCUMENT_ONLY`；RDF/UI/评测按 §1.5 推迟表交付 | 避免通用本体约束、全面互操作与运营工作台拖垮时间边主线；推迟项有明确触发条件，不是永久放弃 |

### 0.2 为什么不能只在旁边加一张事实表

用户已明确：**“边本身必须时间有效”**。因此：

- **不能**只做旁路 `time_fact` 表、图里仍是永久不变的边；
- **也不能**为每个断言/每个时间片复制一条物理边，否则：
  - 同一对实体的边数随历史无限增长；
  - 度数、路径、社区、向量召回全部被时间版本污染；
  - 删除/合并/重建的成本不可控。
- 本方案的选择是：**边是当前读模型，边自身带时间；断言是写模型与历史真相源**。历史 as-of 查询从断言层重建边视图，而不是复制边。

文档时效遵循同一原则的第二层：**文档（法规/政策）可以生效、修订、废止，文档陈述的事实仍按自己的有效时间判断**；只有本体明文声明继承的谓词才使用文档窗口。文档废止不会删除文档、切片、断言或本体版本。

### 0.3 与 Phase 2 的关系

Phase 2 已交付的能力**直接复用，不重写**：

- 类型化属性、属性绑定器、属性诊断；
- 确定性 bootstrap（零 LLM、草稿、不自动应用）；
- 本体版本治理（subset/hash/diff）、RDF 导出与导入；
- 六后端属性物化、快照 v2、手工治理入口。

本计划是在 Phase 2 之上增加**契约维度**（继承/角色/约束/时间画像）和**时间维度**（文档时效/断言/投影/查询），不是另起一条管线。Phase 2 没有文档级有效期模型，本计划的文档时效是新增层，不改变 Phase 2 的属性与版本语义。

---

## 1. 范围、约束与术语

### 1.1 目标范围

1. **本体契约层**：实体继承、抽象类型、关系角色/方向/domain-range、基数、属性约束、时间画像、统一抽取契约、治理与差异分类。
2. **文档时效层**：法规/政策/合同等文档的有效期、发布/修订/废止/暂停/恢复/更正生命周期事件、条款级时效覆盖，以及谓词级的文档时效继承规则。
3. **抽取与校验**：`ExtractedAssertion`、时间归一化、证据要求、STRICT/PREFER/OPEN 策略、属性约束执行。
4. **断言与边**：双时间断言、参与者/角色、supersede/retract、谓词级边身份、当前投影、outbox。
5. **查询**：`TemporalQuerySpec`、文档状态过滤、四通道、过滤式 ANN、模式矩阵、时间感知融合、结果与 Prompt 渲染。
6. **存储与迁移**：文档时效表/事件表、关系断言表、参与者/证据/outbox、六后端边字段、向量元数据、快照/导出 v3/v2、旧数据回填。
7. **互操作**：OWL-Time、PROV-O、n 元 reification、文档时效映射、SHACL 真实约束、导入子集与不支持报告。
8. **宿主集成**：aiplatform 本体编辑器、文档时效编辑与时间线、图谱时间轴、冲突审核、查询时间控件、RDF/迁移管理页。
9. **评测**：时间准确率、文档现行性、过期/废止引用率、过滤召回、基数冲突、n 元召回、六后端一致性。

### 1.2 明确非目标

- **不做**完整 OWL DL 推理机、通用规则引擎、SAT 可满足性推理；只做结构闭包和受支持约束子集。
- **不做**断言级边（每个 assertion 一条图边）；不做时间片边复制。
- **不新增**图数据库后端；不替换现有六后端。
- **不把** `owl:imports` 自动跟随；不做外部本体网络抓取。
- **不自动应用** bootstrap/RDF 导入结果；必须宿主审阅后入版本。
- **不把**发布时间/入库时间当作有效时间；不把未知时间静默当作“现在”。
- **不做**法律效力判断：不做条文竞合、特别法优于一般法、效力等级、溯及力裁决等法律推理；只记录文档时效、派生现行状态、提示冲突并交人工审核。
- **不自动抓取/同步**外部法规库（国家法律法规数据库、北大法宝等）；只处理宿主导入的文档与元数据，记录来源，不做外部依赖。
- **不做**法规全文版本 diff/条款级修订比对；只追加修订事件与生效时间，原文按文档版本保留。
- **不做**跨年变化分析：不提供 `change` 参数、变更引擎、净差异、归因或变更真相表；宿主智能体按年各查一次后自行比较。
- **不做**长期双读/双写；迁移是 workspace 冻结点 + 回填 + 原子切换的有限窗口。
- **不把**文档有效期自动套用到所有事实；只有显式声明 `DOCUMENT_*` 的谓词才继承，普通事实继续 `ASSERTION_ONLY`。
- **不为了填满结果**放宽时间过滤。
- **不删除**本体历史版本；不做 TTL/定时清理/prune；硬删除阻断，改为归档。
- 实体自身的时间有效性（如组织改名、实体生命周期）作为扩展点，本计划不交付；本计划先保证**关系边**时间有效。
- 不把原始 JSON 作为主界面信息；UI 仍以结构化摘要 + 抽屉详情为主。

### 1.3 硬约束（必须逐条满足）

| 约束 | 落地要求 |
|---|---|
| 本体多版本永久保留 | SDK 只追加版本，不写 `current_version`、不删版本；无 TTL/定时任务/prune；硬删除 API 阻断，改为 archive |
| `czgjj-domain` 不被污染 | 测试只读或使用独立 workspace；必须保持 ACTIVE v1、versions `[1]`、定义 hash 不变；测试结束做 hash/versions 断言 |
| 旧 E2E/证据知识库保留 | 不覆盖、不清空、不重建旧 KB；新 E2E 使用新 workspace/KB 名称 |
| DeepSeek 官方 API | 真实抽取 E2E 使用 devnew3 配置库中的官方 API 配置；密钥不得回显、落日志或写入文档 |
| 不终止 Codex Desktop | 实施/验证期间不 kill `codex.exe` 进程 |
| aiplatform 未提交改动 | 集成前先识别并保留现有未提交内容；不 reset、不 checkout 覆盖 |
| 提交/推送 | 只有用户明确指令才 commit；只有用户点名才 push |

### 1.4 术语

| 术语 | 含义 |
|---|---|
| **谓词（predicate）** | 本体关系类型的 identity，例如 `works_for`；边身份的一部分 |
| **断言（assertion）** | 一次“某主体在某个有效时间内、以某角色参与某谓词”的事实版本；包含证据、属性、事务时间 |
| **边投影（edge projection）** | 由当前活跃断言投影出的图边；一个谓词级身份一条边，携带时间窗口集合 |
| **有效时间（valid time）** | 事实在现实世界中成立的时间 |
| **事务时间（transaction time）** | 该事实被系统记录/更正/撤回的时间 |
| **as-of** | 在某个有效时间点查询事实 |
| **known-as-of** | 在某个事务时间点查询“当时系统知道什么” |
| **自然结束** | 事实在 `validTo` 到期；不是更正 |
| **更正（supersede）** | 新断言替代旧断言；旧断言保留并标记 |
| **撤回（retract）** | 事实被判定为错误/不再采信；不产生替代事实 |
| **时间未知** | 无法确定有效时间；不等于“开放式结束” |
| **文档有效期（document validity）** | 法规/政策/合同等文档自身生效、失效、暂停、恢复的时间区间；与文档陈述事实的有效时间不同 |
| **现行有效（in force）** | `inForceAt(t)` 的派生结果：t 落在任一文档/条款有效窗口内，且未被同日或更早的废止/替代事件结束 |
| **生命周期事件** | 文档的发布/修订/废止/替代/暂停/恢复/更正事件；append-only，带生效时间（有效时间）与记录时间（事务时间） |
| **条款级时效** | 文档内某一条/款/项自己的有效期；未覆盖的条款回退到文档级窗口 |
| **时效来源（validity source）** | 断言有效时间的取值规则：仅断言 / 仅文档 / 文档兜底 / 文档裁剪 |
| **基数作用域（cardinality scope）** | 用哪些角色组成函数依赖键；例如 keyRoles={SUBJECT} 表示每个主体至多一个对象 |
| **n 元关系** | 带两个以上参与者/角色的关系，例如“甲在乙公司于丙项目担任丁角色” |
| **逻辑事实（fact）** | 一组表达同一业务事实的断言版本（`factId` 相同）；多来源佐证与多窗口拆分不增加事实计数 |
| **身份角色（identity role）** | 参与 `factId` 计算的角色，首发固定为 `SUBJECT`、`OBJECT` 且各单值；与基数作用域的 `keyRoles` 是不同概念（后者可只取 `{SUBJECT}`） |
| **事实分组（factGroupId）** | 查询/基数去重使用的事实身份；默认等于 `factId`，实体合并后由 alias 快照对参与者做规范解析后确定性计算（不持久化映射）；`factId` 本身永不改写 |
| **永恒关系（timeless）** | 本体声明 `validity=FORBIDDEN` 的关系（如 `same_as`）；不受有效时间过滤、不算“时间未知” |
| **查询完整性（completeness）** | 本次结果是否穷尽候选；截断、topK、ANN 尝试上限、Prompt 预算都必须在结果中声明 |

### 1.5 首发范围与推迟项

首发只交付支撑“边可按时间查询/遍历 + 政策年度与最新查询”的最小完整集合；下表项**不进入首发**，触发条件满足时再做。

| 推迟项 | 首发替代 | 触发条件 | 简化风险 |
|---|---|---|---|
| 本体时间画像自由组合（任意 kinds/precision/validTo 语义） | 只允许四种规范画像：`STATE_WINDOW` / `EVENT_BUCKET` / `PLAN_WINDOW` / `TIMELESS`；其他组合在结构校验期报错 | 出现四种画像无法表达的真实谓词 | 个别谓词需先用最接近画像，显式诊断 |
| 任意角色数量与多值主角色 | 必须恰好一个 SUBJECT 与一个 OBJECT（对称谓词由二者归一化）；辅助角色数量不限且不参与基数键 | 验收语料证明二元 + 辅助角色不足 | 不支持一般超图遍历；边界写进能力报告 |
| 四套全面 ANN 过滤改造 | L1/L2 有则用；L3 限量过采样；L4 精确回退；都标记召回保证等级 | 候选规模/延迟实测证明需要专用索引 | 大候选集排序较慢；正确性先闭合 |
| 自动条款识别与全量条款映射 | 宿主提供稳定 `provisionId`；未提供时只做文档级 | 真实政策存在部分修订/废止且需要自动规模化 | 未标注条款继承文档级，结果提示不确定 |
| `DOCUMENT_FALLBACK` / `DOCUMENT_CLIPPED` | 首发只支持 `ASSERTION_ONLY` / `DOCUMENT_ONLY`；声明其他值 → `UNSUPPORTED_VALIDITY_SOURCE` | 合同/政策样本证明需要文本优先或交集 | 混合时间场景需人工显式录入 |
| 开放式“同事项文件语义冲突发现”与完整审核工作流 | 只做规则可判定的冲突记录 + 基础处理 API | 有稳定冲突分类、审核量与产品需求 | 语义矛盾仍需宿主判断 |
| OWL restriction、复杂角色 shapes、实例/事件全面往返 | 基础时态导出/导入 + `UNSUPPORTED_CONSTRUCT` 报告 | 有明确交换方与固定往返子集 | 交换不完整，必须如实报告 |
| Bootstrap 提案、契约预览、RDF/迁移完整工作台 | 保留结构化 API；UI 只做时间查询、证据/状态展示、最小治理入口 | API 稳定且有实际运营人员 | 运维更多依赖 API/命令 |
| 二十余项命名指标 | 收敛为 §12.2 的 12 项必过门禁 | 有固定数据集、规模基线与运营决策 | 早期趋势诊断较粗，但确定性门禁不降 |
| 长期双读/双写迁移 | workspace 冻结写入 → 最终回填 → 重建投影/向量并追平 outbox → 校验 → 原子切换 → 解冻；解冻前失败可回滚 | 生产明确要求不停机且持续高写入 | 迁移需要维护窗口 |

**不为简化而删除**：双时间版本、文档生命周期依据、谓词级边身份、逐跳时间过滤、部分时效的明确表达、查询完整性标志、投影恢复能力。它们分别支撑历史可复现、政策年度/最新查询和边自身的时间语义。


---

## 2. 现状与缺口（file:line 证据）

### 2.1 关系身份是端点对，谓词与方向被丢失

- `RelationCanonicalizer.canonicalize` 按端点字典序排序，`relationId` 只由 `src + tgt` 生成：
  - `lightrag-core/src/main/java/io/github/lightrag/indexing/RelationCanonicalizer.java:23`、`:35`
- `GraphAssembler` 用端点对作为 merge key，同端点对的第二次抽取直接合并：
  - `lightrag-core/src/main/java/io/github/lightrag/indexing/GraphAssembler.java:148`、`:149`、`:223`
- `MutableRelation` 只有 `id/srcId/tgtId/keywords/descriptionFragments/weight/sourceChunkIds/filePaths/attributes`，没有 `relationType`/时间/状态/断言：
  - `GraphAssembler.java:465`
- 合并时关键字拼接、描述片段追加、权重相加、属性后者覆盖：
  - `GraphAssembler.java:502`

**后果：**

1. `A --works_for--> B` 与 `B --advises--> A` 可能变成同一条边；
2. 同一对实体的多个谓词无法区分；
3. 方向丢失，对称/非对称语义无法表达；
4. 历史描述被拼接，无法区分“当前事实”和“过期事实”；
5. 属性冲突被静默覆盖。

### 2.2 图记录与检索没有时间维度

- `GraphStore.RelationRecord` 只有 `relationId/srcId/tgtId/keywords/description/weight/sourceId/filePath/attributes`：
  - `lightrag-core/src/main/java/io/github/lightrag/storage/GraphStore.java:297`
- 仍保留按端点对读取的 `loadRelation(source, target)`：
  - `GraphStore.java:42`
- 本地检索先取实体、再找所有关联端点、再加载关系、按度数/权重排序；全程没有时间过滤：
  - `lightrag-core/src/main/java/io/github/lightrag/query/LocalQueryStrategy.java:137`、`:147`、`:161`、`:174`
- Context 渲染关系时只输出 `entity1/entity2/description`，没有谓词、时间、断言、角色：
  - `lightrag-core/src/main/java/io/github/lightrag/query/QueryBudgeting.java:46`
- `QueryRequest` 没有时间字段：
  - `lightrag-core/src/main/java/io/github/lightrag/api/QueryRequest.java:20`
- `QueryResult.Context` 只有 `sourceId/text/referenceId/source`：
  - `QueryResult.java:88`
- `QueryMode` 只有 `NAIVE/LOCAL/GLOBAL/HYBRID/MIX/BYPASS`：
  - `QueryMode.java:3`
- 查询扩展 `expandChunkRequest` 手工逐字段复制 `QueryRequest`，新增字段极易漏传：
  - `lightrag-core/src/main/java/io/github/lightrag/query/QueryEngine.java:508`

**快捷路径现状（时间过滤必须覆盖，不能只改主路径）：**

- `LocalQueryStrategy` 同时存在 OneShot 与普通邻接两条路径：
  - `LocalQueryStrategy.java:142`、`:147`
- `MixQueryStrategy` 是“HYBRID（向量 + 图）与直召 chunk”并行融合，不是通用多策略融合；两条路径各自独立：
  - `MixQueryStrategy.java:58`、`:65`、`:112`、`:142`
- `OneShotRetrievalStore.retrieveLocal/retrieveGlobal/retrieveChunks` 只接收向量命中，不接收任何时间规格：
  - `OneShotRetrievalStore.java:27`、`:29`、`:31`
- 多跳扩展在 `DefaultPathRetriever` 中逐跳直接 `findRelations`，没有时间参数：
  - `DefaultPathRetriever.java:37`、`:60`
- `GraphStore.findRelations` / `degrees` 只按实体 ID 取邻接，没有时间参数：
  - `GraphStore.java:73`、`:95`、`:119`

**后果：** 若只改四通道的初始候选过滤，路径仍会穿过已失效边；历史物理边不存在时，两跳以上历史路径无法扩展，核心目标“边可按时间遍历”落空。

### 2.3 向量元数据过滤只能在少数算子前置
- `MetadataFilter.Condition.isEarlyApplicable()` 只有在 EQ/IN 时返回 true：
  - `lightrag-core/src/main/java/io/github/lightrag/storage/FilteredVectorStore.java:55`
- `MetadataOperator` 虽有 `BEFORE/AFTER/GT/GTE/LT/LTE`，但范围条件多数在召回后过滤：
  - `lightrag-core/src/main/java/io/github/lightrag/api/MetadataOperator.java:3`

**后果：** as-of/时间范围查询如果先召回再过滤，过滤后结果可能不足；若为了凑 topK 放宽过滤，就会返回过期事实。

### 2.4 本体模型是扁平的

- `OntologyEntityType` 只有 `label/description/properties/sourceBinding`，没有父类、抽象标记、别名：
  - `lightrag-core/src/main/java/io/github/lightrag/ontology/OntologyEntityType.java:9`
- `OntologyRelationType` 只有 `label/description/patterns/properties/sourceBinding`，没有角色、方向、domain/range、基数、时间画像：
  - `OntologyRelationType.java:9`
- `OntologyProperty` 只有 `name/type/description/sourceBinding`，没有 required/min/max/unique/enum/regex/range/default：
  - `OntologyProperty.java:9`
- `OntologyPattern` 只有 `sourceLabel/targetLabel`，且注释明确“validator 容忍两个方向”：
  - `OntologyPattern.java:12`
- 结构校验只到“非空/重复/保留标签/source 冲突”：
  - `OntologyStructureValidator.java:33`
- 关系校验只做类型/模式/属性，没有角色/方向/基数：
  - `OntologyConformanceValidator.java:173`、`:242`
- 治理的模式匹配同样容忍双向：
  - `OntologyGovernance.java:372`

### 2.5 抽取契约是“软提示 + 独立校验器”

- `OntologyExtractionOverlay` 是 soft guidance（patterns + attributeBlocks + mode）：
  - `lightrag-core/src/main/java/io/github/lightrag/ontology/OntologyExtractionOverlay.java:23`
- 属性绑定入口是独立的 `OntologyAttributeBinder`：
  - `OntologyAttributeBinder.java:42`、`:87`、`:135`
- 属性合并后者覆盖前者，没有冲突记录：
  - `AttributeValues.java:203`

**后果：** Prompt 里说的属性/关系约束，validator 不一定执行；新增时间/角色/基数后，漂移会进一步放大。

### 2.6 描述摘要会把历史与当前揉在一起

`DescriptionSummarizer` 的 Prompt 明确要求“对历史差异进行调和，或并列呈现并标注不确定性”：
- `lightrag-core/src/main/java/io/github/lightrag/indexing/DescriptionSummarizer.java:55`

这与“当前事实 / 历史事实 / 更正链”必须分开的目标直接冲突。时间边落地时必须同步改摘要策略，否则摘要会再次把已更正事实写回当前描述。

### 2.7 持久化与 RDF 还不能承载真实约束

- 快照 manifest 当前是 v2（v1 为 legacy）：
  - `lightrag-core/src/main/java/io/github/lightrag/persistence/SnapshotManifest.java:20`、`:22`
- 内容导出 schema 当前是 v1：
  - `ContentExport.java:24`
- 所有实体属性一律导出 `sh:maxCount 1`，没有 `minCount/pattern/in/range` 等真实约束：
  - `lightrag-core/src/main/java/io/github/lightrag/ontology/rdf/OntologyRdfExporter.java:605`
- 导入器明确忽略 subclass、cardinality、`owl:imports`、SHACL shapes，且从不跟随 imports：
  - `lightrag-rdf/src/main/java/io/github/lightrag/rdf/OntologyRdfImporter.java:82`、`:1457`

### 2.8 缺口汇总

| 六段管线 | 当前已具备 | 目标态缺口 |
|---|---|---|
| 文档预处理 | 切片、引用、文档元数据 | 文档 `referenceTime`（发布时间/发布日）标准化；法规/政策文档有效期（生效/废止/修订/暂停）与生命周期事件；条款级时效覆盖；相对时间锚点 |
| 本体模型 | 扁平实体/关系/属性、pattern、source binding | 继承、抽象类型、角色、方向、domain/range、基数、属性约束、时间画像 |
| 本体适配/抽取契约 | 软 overlay + 独立 validator + 属性 binder | 统一契约（Schema/Prompt/校验同源）、契约哈希、证据要求、时间输出 |
| 本体约束抽取 | 实体/关系/属性、chunk 溯源 | 断言、参与者/角色、n 元、时间表达、证据区间、置信度 |
| 校验与融合 | 类型/模式/属性校验、名称+别名合并 | 继承/角色/基数/时间/证据校验；类型兼容；合并预览；冲突审核 |
| 图谱实例化 | 六后端、属性、快照、RDF | 谓词级时间边、文档时效继承、断言层、outbox、OWL-Time/PROV/SHACL、as-of 查询 |

### 2.9 后端与模式口径

- 现有图存储实现不止六种：除 `neo4j/age/table/memgraph/falkordb/nebula` 外，还有 `storage/arcadedb/ArcadeGraphStore.java`、`storage/memory/` 内存实现。
- **交付范围**仍是六后端（Neo4j、AGE、Table、Memgraph、FalkorDB、Nebula）；ArcadeDB 不承诺时间边能力，必须通过能力检测返回 `TEMPORAL_UNSUPPORTED`；内存实现仅测试/演示用途，不纳入生产契约。
- 六后端能力矩阵在实施期以集成测试为准，规划中的“支持”一律视为**待验证假设**；没有证据的能力不进首发。

### 2.10 查询模式现状（不是“多策略融合”一句话能概括）

| 模式 | 现状实际行为 | 目标态时间行为 |
|---|---|---|
| NAIVE | 直接 chunk 向量召回 | 有 temporal 时升级到 LOCAL 实体/断言/边通道，chunk 保留 |
| LOCAL | OneShot 快捷路径 + 普通“实体→关联端点→关系”路径 | 两条路径都传时间规格；不支持的 store 禁用快捷路径 |
| GLOBAL | 关系向量召回 + 端点加载（含社区/主题摘要场景） | 关系/断言聚合按时间过滤；历史不混入当前 |
| HYBRID | 向量 + 图两路融合 | 四通道 + 时间融合 |
| MIX | HYBRID 结果与直召 chunk 并行融合 | 四通道 + 时间融合；两条内部路径都必须过滤 |
| BYPASS | 跳过 KG 与检索，直接构造聊天请求（不召回 chunk） | 忽略 temporal（文档化） |

---

## 3. 目标态总览

### 3.1 架构

```text
文档 + 文档元数据（referenceTime / publishedAt / effectiveDate）
        │
        ├─ 文档时效（法规/政策/合同）
        │    DocumentValidity（生效/失效窗口、发布机关、文号、状态）
        │    + DocumentLifecycleEvent（发布/修订/废止/替代/暂停/恢复/更正）
        │    + DocumentProvisionValidity（条款级覆盖）
        │
        ▼
本体契约 v2（Ontology Contract）
  实体：继承 / 抽象类型 / 别名 / 属性（含约束）
  关系：谓词 / 角色 / 方向 / domain-range / 基数 / 时间画像
        │
        ▼
抽取契约（OntologyExtractionContract）
  JSON Schema + Prompt 片段 + 校验规则 + evidence 要求 + 文档时效策略 + contractHash
        │
        ▼
抽取结果
  实体 + 断言（relationType / participants+roles / temporal / evidence / attributes / confidence）
        │
        ▼
绑定与校验（单一入口）
  sanitize → attribute bind/coerce → 结构/角色/方向/基数/时间/证据校验
  → validitySource 继承窗口（首发仅 DOCUMENT_ONLY）→ 文档时效快照
        │
        ▼
关系断言存储（append-only，真相源）
  relation_assertion + participants + evidence + outbox
  ├─ 事务时间：recordedAt / supersededAt / retractedAt
  ├─ 有效时间：validFrom / validTo / timeKind / precision / timeUnknown
  ├─ 文档时效：validitySource / documentValiditySnapshot / lifecycleEventId
  └─ supersede / retract 链
        │
        ├── 幂等投影器（outbox）
        │      └── 图边投影（谓词级 ID，边自带时间窗口 / 状态 / assertionIds / documentScoped）
        │
        ├── 边 / 断言向量索引（带时间/状态/谓词/文档元数据）
        │
        └── 快照 / 内容导出 / RDF（OWL-Time + PROV-O + SHACL）
        │
        ▼
查询（单入口）
  TemporalQuerySpec（asOf / knownAsOf / from-to / timeAxis / unknownPolicy / includeSuperseded / documentStatusFilter / documentSelection / documentSort / documentTypes）
  四通道：实体 / 边 / 断言 / 切片 → 文档现行性 + 时间硬过滤 → 排序/融合 → 时间感知 Prompt
```

### 3.2 读写职责

| 层 | 角色 | 谁写 | 谁读 |
|---|---|---|---|
| 本体契约 | 声明“允许什么、如何解释” | 宿主审阅后追加版本 | 抽取契约、校验器、UI |
| 抽取契约 | 把本体编译成 LLM 可见/可校验的契约 | SDK 确定性生成 | 抽取器、缓存 key、断言溯源 |
| 文档时效 | 文档生效/失效/暂停/恢复的事实与依据 | 文档入库解析 + 人工治理事件 | 断言继承、投影、查询、UI、RDF |
| 断言层 | 事实版本与证据的真相源 | 抽取/人工治理 | 投影器、查询、RDF、审计 |
| 边投影 | 当前图视图 | 投影器 | 图遍历、向量召回、UI |
| 查询层 | 按时间与模式组装答案 | — | API / UI |

### 3.3 单管线原则

- 只有一个抽取入口、一个校验入口、一个断言写入入口、一个投影入口、一个查询入口。
- 时间不是新的 `QueryMode`，而是请求上的正交规格；也不是新的“时态抽取管线”，而是契约中的一个字段组。
- 旧 `ExtractedRelation` / 旧边 ID / 旧快照通过适配器兼容，但**不长期保留两套业务管线**；迁移期也不引入双读/双写分支，采用 workspace 冻结 + 回填 + 原子切换（§9.6）。

### 3.4 与 Semantica / 时态 v3 的取舍

**采用：**

- 双时间轴、断言版本、证据/置信度、truth maintenance（更正/撤回链）；
- Allen 区间比较用于内部冲突/重叠判断；
- OWL-Time/PROV-O/SHACL 作为交换与验证格式；
- 文档/条款级有效期与 append-only 生命周期事件作为独立层；
- bootstrap 从样本归纳草案，不自动应用。
**不采用：**

- 断言级边（每个 assertion 一条边）；
- 以 relationship dict 作为事实真相源、无参与者/角色/n 元；
- 召回后过滤、向量层无时间条件；
- 本体无时间画像、时间抽取默认关闭；
- 时态 CLI 仅内存后端；
- 本体版本 TTL/自动删除；
- 用发布日期代替生效日期、用文档状态代替时间窗口、用定时任务删除过期文档。

**本计划的差异：**

| 维度 | Semantica 现状 / 时态 v3 | 本计划 |
|---|---|---|
| 边身份 | 断言级 / family_id | 谓词级 + 方向；断言在旁路版本层 |
| 事实结构 | relationship dict | participants + roles + n 元 |
| 时间语义 | 双时间 + Allen | 双时间 + 精度/时区/未知策略；边带窗口 |
| 文档时效 | 无文档级有效期模型；参考实现的 TTL 只用于草稿 | `DocumentValidity` + 生命周期事件 + 条款级覆盖 + 谓词级继承；纯函数派生、无定时任务 |
| 过滤时机 | 召回后过滤为主；向量层无时间条件 | 四通道先硬过滤再排序；L1–L4 |
| 本体 | Semantica 无时间画像/角色基数；v3 未把二者做成契约 | 时间画像/角色/方向/domain-range/基数/约束 |
| 去重/融合 | 无时间感知 | 类型兼容 + 合并预览 + 时间/属性冲突审核 |
| 草稿/版本 | 参考实现存在 TTL 语义 | 本体版本永久保留；草稿仅显式丢弃 |
| 后端 | 时态 CLI 仅内存 | 六后端统一契约 + 能力门禁 |

---

## 4. 本体契约层

### 4.1 实体类型：继承、抽象、别名

`OntologyEntityType` 目标字段：

```java
record OntologyEntityType(
    String label,
    String description,
    List<String> parents,          // 父类型 label；允许 0..n
    boolean abstractType,          // 抽象类型不可实例化
    List<String> altLabels,        // 匹配别名，不改变 identity
    List<OntologyProperty> properties,
    SourceBinding sourceBinding
)
```

规则：

1. **多继承允许**，但必须无环；重复父类、父类不存在、环 → `OntologyStructureValidator` 错误。
2. `abstractType=true` 的类型可出现在 domain/range/pattern 中，但抽取实体不得实例化；STRICT 拒绝，PREFER/OPEN 诊断。
3. 属性继承：子类型获得所有祖先属性；`OntologyAttributeSchema` 展开闭包。
4. 同名属性冲突：
   - 多个父类声明同名但类型不同 → 结构错误；
   - 类型相同、约束不同 → 取**最紧**约束（required OR、minCount max、maxCount min、enum 交集、range 交集）；
   - **regex 不做“谁更窄”的包含关系证明**：多个 regex 同时保留为约束集合，校验时必须全部满足；展示为“组合约束”，不试图合并成单条正则；
   - 子类型显式覆盖：只允许**收紧**，不允许放宽（required false→true、maxCount 降低、enum 子集、range 收窄）。regex 覆盖一律累加，不允许替换父类规则。
5. **子类型兼容**：pattern/domain/range 中声明父类型时，子类型实例合法；反向不成立。
6. 别名 `altLabels` 只用于匹配/消歧，不进入 identity、不改变 canonical hash 的 label 字段；排序后写入。
7. 继承闭包只做**结构展开**，不做 OWL DL 推理；不推断未声明的等价类/不相交类。

### 4.2 关系类型：角色、方向、domain/range、基数、时间画像

`OntologyRelationType` 目标字段：

```java
record OntologyRelationType(
    String label,
    String description,
    List<OntologyPattern> patterns,
    List<OntologyProperty> properties,
    RelationConstraints constraints,   // 新增
    TemporalProfile temporalProfile,    // 新增
    SourceBinding sourceBinding
)
```

#### 4.2.1 角色

```java
record RoleDefinition(
    String name,                       // SUBJECT / OBJECT / AUXILIARY_* / 自定义
    int minCount,
    int maxCount,                      // -1 = 无上限
    boolean required,
    List<String> allowedEntityTypes    // 空 = 不限；支持父类型匹配
)

record RelationConstraints(
    Directionality directionality,     // DIRECTED / UNDIRECTED / SYMMETRIC
    String inverseOf,                  // 可空；声明逆谓词
    List<RoleDefinition> roles,
    List<OntologyPattern> domainRange, // 或独立的 domain/range 字段
    List<CardinalityRule> cardinalityRules,
    boolean evidenceRequired
)
```

- 二元关系默认角色 `SUBJECT`、`OBJECT`；n 元关系显式声明 `AUXILIARY_*`。
- 角色名在单个关系类型内唯一；`minCount/maxCount` 必须满足 `0 <= min <= max` 或 `max=-1`。
- 角色允许类型按继承闭包匹配；抽象类型允许作为约束，但不能作为实例类型。
- 角色是**断言的参与者维度**，不是图的边标签；图边只存谓词与主端点，完整角色在断言层/边详情中。

#### 4.2.2 方向

| 方向 | 语义 | 边 ID | 图存储 |
|---|---|---|---|
| `DIRECTED` | `src → tgt` 有方向 | `md5(src, predicate, tgt)` | 保留 src/tgt |
| `UNDIRECTED` | 无方向，端点顺序无语义 | 谓词内排序后 `md5(min, predicate, max)` | canonical src/tgt |
| `SYMMETRIC` | 对称，`A R B ⇔ B R A` | 同 UNDIRECTED | canonical src/tgt；查询双向命中 |

- 旧本体没有 `directionality` 时按 `UNDIRECTED` 处理，保持现有“双向容忍”行为。
- 新本体声明 `DIRECTED` 后，validator 按方向校验 pattern/domain/range；不再双向容忍。
- `inverseOf` 必须成对声明且方向一致；结构校验检查互逆一致性。
- 对称谓词的逆就是自身；不允许再声明不同 inverse。

#### 4.2.3 domain / range

- `domain` 约束主体角色，`range` 约束客体角色；n 元关系按角色分别声明。
- 子类型实例合法；父类型声明不意味着子类型可以反向约束父类型。
- domain/range 不参与图边身份，只参与校验与抽取提示。
- 未声明 domain/range 表示不限制；不要用空列表表示“禁止”。

#### 4.2.4 基数

```java
record CardinalityRule(
    Set<String> keyRoles,          // 函数依赖键；例如 {SUBJECT} 或 {SUBJECT, OBJECT}
    Cardinality cardinality,       // ONE / MANY
    boolean perTimePoint           // true = 每个有效时间点；false = 整个历史
)
```

语义：

- `keyRoles={SUBJECT}, cardinality=ONE`：每个主体在任一有效时间点，至多一个该谓词的活跃**逻辑事实**（典型“当前雇主唯一”）。
- `keyRoles={SUBJECT, OBJECT}, cardinality=ONE`：同一主体-客体对在任一时刻至多一个活跃逻辑事实（去重）。
- 一对一 = 两条规则：`{SUBJECT}→ONE` 与 `{OBJECT}→ONE`。
- 多对多 = 不声明 ONE，或显式 `MANY`。
- **不以“全部参与者哈希”作为键**：辅助角色不同不应自动视为不同事实；是否冲突由 `keyRoles` 决定。
- **首发 `CardinalityRule.keyRoles ⊆ {SUBJECT, OBJECT}`**：只能引用这两个身份角色且 `maxCount=1`；引用辅助角色（即使单值）或超出 `{SUBJECT,OBJECT}` 的组合 → `UNSUPPORTED_CARDINALITY_ROLE`。这与 `factId` 固定使用 SUBJECT/OBJECT 是两个概念：`keyRoles` 是函数依赖键，可只取 `{SUBJECT}`。
- **按逻辑事实计数，不按断言行数、证据条数或来源文档数计数**：
  - 同一 `factGroupId` 的多来源佐证、多窗口拆分版本、更正版本只算一个事实；
  - 两份文件同时证明“甲在某公司任职”不构成冲突；
  - 不同 `factGroupId` 且键相同才进入冲突判定。
- `perTimePoint=true`：两个不同事实的有效窗口存在交集才冲突。
- `perTimePoint=false`：基数作用于整个历史——同一键作用域内出现两个不同事实即冲突，即使时间不重叠（如“出生日期”只能有一个值）。
- 时间未知（`timeUnknown=true`）的事实：与任何时间都可能重叠，`perTimePoint=true` 时默认进入审核，不静默通过。
- `EVENT` 按精度桶比较（见 §5.3）；同一主体同一时刻的 ONE 事件冲突按业务定义处理（默认审核）。
- 冲突策略：
  - 抽取默认 `REVIEW`：保留双方 ACTIVE，边标记 `CONFLICT`，默认查询不返回冲突边；
  - 显式人工更正可 `SUPERSEDE`；
  - 明确拒绝可 `REJECT_NEW`。
- 任何策略都不得静默删除/覆盖旧断言。
- 并发准入：见 §7.3，按 `(workspace, relationType, scopeKey)` 串行化，不能只靠“先查后写”。

#### 4.2.5 时间画像

首发只允许四种**规范画像**；不允许自由组合任意字段。

| 画像 | allowedKinds | defaultKind | validity | validTo 语义 | 典型谓词 |
|---|---|---|---|---|---|
| `STATE_WINDOW` | {STATE} | STATE | REQUIRED/OPTIONAL | 窗口半开 `[from,to)` | `works_for`、`policy_applies_to` |
| `EVENT_BUCKET` | {EVENT} | EVENT | REQUIRED | 精度桶 `[from, from+unit)` | `joined_on`、`approved_on` |
| `PLAN_WINDOW` | {PLAN, STATE} | PLAN | OPTIONAL | 窗口半开 | `will_join` |
| `TIMELESS` | {TIMELESS} | TIMELESS | FORBIDDEN | 无 | `same_as`、纯分类关系 |

```java
record TemporalProfile(
    TemporalProfileKind kind,          // STATE_WINDOW / EVENT_BUCKET / PLAN_WINDOW / TIMELESS
    ValidityRequirement validity,      // REQUIRED / OPTIONAL / FORBIDDEN
    TimePrecision defaultPrecision,    // 仅 EVENT_BUCKET 必填；STATE/PLAN 省略=UNKNOWN；TIMELESS 固定 UNKNOWN
    boolean openEndedAllowed,          // 仅 STATE/PLAN；EVENT 必须 false
    boolean unknownAllowed,            // 是否允许 timeUnknown（TIMELESS 不适用）
    ValiditySource validitySource,     // 首发 ASSERTION_ONLY / DOCUMENT_ONLY
    Set<DocumentType> documentTypes    // DOCUMENT_* 时限定来源文档类型；空 = 不限
)
```

- `allowedKinds/defaultKind/validToSemantics` 由 `kind` 唯一确定，不再作为独立可配字段；JSON 中若出现与 `kind` 冲突的显式值 → 结构 `ERROR`。
- **规范形态**：`TIMELESS` 固定 `validity=FORBIDDEN`、`defaultPrecision=UNKNOWN`、`openEndedAllowed=false`、`unknownAllowed=false`、`validitySource=ASSERTION_ONLY`、`documentTypes=∅`；JSON 省略的字段按此填充，显式非该值 → `PROFILE_INVALID`。`EVENT_BUCKET` 的 `defaultPrecision` 必填；`STATE_WINDOW`/`PLAN_WINDOW` 省略记为 `UNKNOWN`，不隐式填 `DAY`。派生访问值不序列化、不参与 canonical hash；codec 对显式派生值只做校验/剥离，不写入模型。
- 例：`works_for` → `STATE_WINDOW`，validity=REQUIRED，openEndedAllowed=true，unknownAllowed=false，validitySource=ASSERTION_ONLY。
- 例：`joined_on` → `EVENT_BUCKET`，validity=REQUIRED，precision=DAY，validitySource=ASSERTION_ONLY。
- 例：`same_as` → `TIMELESS`，validity=FORBIDDEN，断言落 `timeKind=TIMELESS`、窗口为 null、`timeUnknown=false`，仍保存事务时间。
- 例：`will_join` → `PLAN_WINDOW`，openEndedAllowed=true。
- 例：`policy_applies_to` → `STATE_WINDOW`，validity=REQUIRED，validitySource=DOCUMENT_ONLY，documentTypes={LAW, REGULATION, POLICY}。
- `DOCUMENT_FALLBACK` / `DOCUMENT_CLIPPED` 枚举保留但首发不支持，声明即 `UNSUPPORTED_VALIDITY_SOURCE`（见 §1.5）。
- `ASSERTION_ONLY` 是默认值，旧本体缺省即此值，行为不变；`documentTypes` 仅在 `DOCUMENT_*` 时允许非空。
- `DOCUMENT_*` 且 `validity=REQUIRED` 时，来源文档/条款的有效期可满足必填，但必须保存继承快照与事件 ID；文档有效期缺失且 `unknownAllowed=false` → 诊断/审核，不猜测。
- 继承只作用于该谓词的断言，不改变实体生命周期，也不改变其他谓词。
- 画像随本体版本演化；断言保存其生成时的 `ontologyVersion` + `contractHash`，不因新版本回溯改写。

### 4.3 属性约束

`OntologyProperty` 目标字段：

```java
record OntologyProperty(
    String name,
    OntologyPropertyType type,
    String description,
    PropertyConstraints constraints,
    SourceBinding sourceBinding
)

record PropertyConstraints(
    boolean required,
    Integer minCount,                  // LIST / 多值
    Integer maxCount,
    boolean unique,                    // 按 owner 类型 + workspace 作用域；首发仅标量/单值属性
    List<String> enumValues,
    String regex,
    BigDecimal minValue,
    BigDecimal maxValue,
    LocalDate minDate,
    LocalDate maxDate,
    Object defaultValue
)
```

执行规则：

1. **先 coerce，再约束**：沿用 `AttributeValues.coerce`，类型不合法 → `INVALID_ATTRIBUTE_VALUE`，不进入约束检查。
2. `required`：缺失 → STRICT 拒绝该记录（实体/断言），PREFER/OPEN 保留记录并诊断；属性键永不导致整个 owner 被静默丢弃。
3. `minCount/maxCount`：对 LIST/多值属性；单值属性 maxCount 视为 1。
4. `enumValues`：按 canonical JSON 比较；空列表表示不限制，不表示禁止。
5. `regex`：编译失败是本体结构错误；匹配失败是数据诊断。
6. `min/max`：数值/日期按类型比较；边界包含（`>=`/`<=`）。
7. `unique`：按 `(workspace, ownerType, propertyIdentity)` 建索引；**首发只支持标量/单值属性**，LIST/多值属性声明 unique → `UNSUPPORTED_CONSTRAINT`；只对声明 unique 的属性执行；**跨父子类型的合并唯一性首发不支持**（同一属性被多个子类型继承并要求全局唯一 → `UNSUPPORTED_CONSTRAINT`），只在属性声明所在的 ownerType 作用域内校验；后端不支持时能力报告明确“未执行”，不得静默跳过。
8. `defaultValue`：仅在缺失且允许默认时填充；填充后仍要通过约束；不得覆盖抽取到的空字符串（空串按缺失还是值由类型/约束决定，默认空串视为值）。
9. 关系属性约束作用于**每条断言**，不是整条边；边投影的属性是当前断言属性的确定性合并结果。

### 4.4 结构校验规则

`OntologyStructureValidator` 新增检查：

- 父类型存在、无环、无重复、非自身；
- 抽象类型不作为实例类型（数据期检查，不是结构期）；
- 关系角色唯一、min/max 合法、required 与 minCount 一致；
- 方向与 inverse 一致；对称谓词不得有不同 inverse；
- domain/range/role allowed 类型存在；
- 基数 `keyRoles` 均在该关系角色中，且**首发必须是 `{SUBJECT}`、`{OBJECT}`、`{SUBJECT, OBJECT}` 之一**（只能引用身份角色且 `maxCount=1`）；辅助角色参与基数键 → `UNSUPPORTED_CARDINALITY_ROLE`；`perTimePoint` 与时间画像不矛盾；
- 时间画像：`kind` 必须是四种规范画像之一；`EVENT_BUCKET` 必须给 `defaultPrecision` 且 `openEndedAllowed=false`；`TIMELESS` 的规范形态固定为 `validity=FORBIDDEN`、`defaultPrecision=UNKNOWN`、`openEndedAllowed=false`、`unknownAllowed=false`、`validitySource=ASSERTION_ONLY`、`documentTypes=∅`，其余时间字段不得声明；`DOCUMENT_*` 不得与 `TIMELESS` 组合；非 `EVENT_BUCKET` 的 `defaultPrecision` 只允许 `UNKNOWN` 或显式画像默认值，不得隐式填 `DAY`；
- 文档时效：`ASSERTION_ONLY` 不得带 `documentTypes`；`DOCUMENT_*` 的 `documentTypes` 可为空（表示不限）但必须显式；`DOCUMENT_*` 与 `validity=FORBIDDEN` 矛盾；首发声明 `DOCUMENT_FALLBACK`/`DOCUMENT_CLIPPED` → `UNSUPPORTED_VALIDITY_SOURCE`；`perTimePoint=true` 的基数需要可判定的有效时间来源（断言或文档）；
- 属性约束：min<=max、enum 非空且类型匹配、regex 可编译、default 满足约束；
- 继承覆盖只收紧不放宽；
- 保留字段（name/type/description/aliases 等）仍按 Phase 2 规则处理。

错误分类：

| 级别 | 例子 | 行为 |
|---|---|---|
| `ERROR` | 环、父类不存在、角色重复、regex 非法、inverse 不一致 | 拒绝该本体版本 |
| `WARNING` | 未使用的抽象类型、空的 domain/range、可疑的宽松基数 | 允许保存，UI 提示 |
| `INFO` | 继承展开后的属性来源 | 差异展示 |

### 4.5 Schema 展开与诊断

`OntologyAttributeSchema` 负责：

- 实体类型 → 继承闭包 + 属性合并 + 约束收紧；
- 关系类型 → 角色、方向、domain/range、基数、时间画像；
- 关键字 → 关系类型解析（`relationTypesForKeywords`）；
- 提供 `entityProperties(type)`、`relationProperties(type)`、`constraintsFor(type)`、`temporalProfile(type)`。

诊断码（新增）：

| 码 | 含义 |
|---|---|
| `ABSTRACT_TYPE_INSTANTIATED` | 实体使用了抽象类型 |
| `UNKNOWN_PARENT_TYPE` | 父类型不存在 |
| `INHERITANCE_CYCLE` | 继承环 |
| `PROPERTY_OVERRIDE_WIDENS` | 子类属性放宽约束 |
| `ROLE_COUNT_VIOLATION` | 参与者角色数量不满足 |
| `ROLE_TYPE_VIOLATION` | 角色参与者类型不匹配 |
| `DIRECTION_VIOLATION` | 方向与 pattern/domain/range 不符 |
| `CARDINALITY_CONFLICT` | 基数冲突 |
| `TEMPORAL_REQUIRED_MISSING` | 必填时间缺失 |
| `TEMPORAL_INVALID_INTERVAL` | 时间区间非法 |
| `TEMPORAL_KIND_NOT_ALLOWED` | 时间类型不在允许集合 |
| `EVIDENCE_MISSING` | 证据缺失 |
| `EVIDENCE_SPAN_INVALID` | 证据区间非法 |
| `UNSUPPORTED_CONSTRAINT` | 后端/导出不支持某约束 |
| `ATTRIBUTE_CONSTRAINT_VIOLATION` | 属性约束不满足 |
| `RELATION_TYPE_AMBIGUOUS` | 关键字命中多个关系类型 |

所有诊断带 `ownerType/ownerLabel/chunkId/rawLabel/reason`，不抛异常、不丢弃整个 owner。

### 4.6 JSON codec、版本与 hash 兼容

当前 `SCHEMA_VERSION = 1`：
- `OntologyJsonCodec.java:64`

目标：

1. 新增 `SCHEMA_VERSION_CONSTRAINTS = 2`；读取接受 1 和 2。
2. **写版本选择**：本体若所有新字段为空（无 parents/abstract/altLabels/constraints/temporalProfile），继续写 `schemaVersion=1`，canonical JSON 字节保持不变；任一新增字段非空才写 `schemaVersion=2`。
3. canonical JSON 中新增字段只在非空时出现，顺序固定；空列表/空对象不写，避免 hash 漂移。
4. 读取 v1 时补默认值：
   - `parents=[]`、`abstractType=false`、`altLabels=[]`；
   - `directionality=UNDIRECTED`（保持旧双向容忍）；
   - `temporalProfile` 为“未知/可选”默认，不强制时间；
   - 属性约束全部关闭。
5. `toCanonical()` 对 parents/altLabels/roles/constraints 排序；重复项去重；identity 不变。
6. **冻结验收**：`czgjj-domain` 仍为 ACTIVE v1、versions `[1]`、定义 hash 与当前一致；测试只读或独立 workspace。

### 4.7 治理：subset / hash / diff / breaking change

`OntologyGovernance` 当前已有 `isSubset`、`candidateHash`、`diff`、`relationTypeMatchesPatterns`：
- `OntologyGovernance.java:40`、`:222`、`:372`

必须扩展：

- `isSubset`：新增字段参与比较；父类型、角色、方向、基数、时间画像、属性约束都算定义内容。
- `candidateHash`：canonical JSON 已含新增字段，hash 自动变化；旧本体 hash 不变。
- `diff`：输出新增/删除/修改的实体、父类、属性、约束、角色、方向、基数、时间画像。
- breaking change 分类：

| 变更 | 分类 |
|---|---|
| 删除实体/关系/属性 | BREAKING |
| 修改 identity（label） | BREAKING（视为新类型 + 删除旧类型） |
| 新增 required 属性 | BREAKING |
| 收紧 enum/range/regex/maxCount | BREAKING（对已有数据） |
| 放宽约束 | COMPATIBLE |
| 新增可选属性 | COMPATIBLE |
| 新增父类型（不改变既有属性） | POTENTIALLY_BREAKING（需差异预览） |
| 修改时间画像（STATE→EVENT、REQUIRED 化） | BREAKING |
| 方向 UNDIRECTED→DIRECTED | BREAKING |
| 基数 MANY→ONE | BREAKING |
| 新增关系类型/角色/别名 | COMPATIBLE |
- 治理仍不自动写版本；版本追加/current pointer/pinned version 全部归宿主。
- **永久保留**：无 TTL、无定时清理、无 prune；硬删除阻断，archive 代替。

### 4.8 Bootstrap：只提案，不自动应用

Phase 2 的 `OntologyBootstrap` 是确定性、零 LLM、草稿、无存储依赖、无版本分配：
- `OntologyBootstrap.java:57`、`:113`

新增提案类型（**首发不实现**，见下）：

> 首发只保留 Phase 2 已有的确定性 bootstrap 能力与结构化输出；上表的新提案算法（继承/约束/基数/时间画像建议）与 Bootstrap 工作台一起推迟。触发条件：Bootstrap 提案进入实际运营或 UI 首发范围，且具备标注样本与验收口径。当前不因“以后可能有用”先行实现评分/冲突算法。

| 提案 | 证据 | 保守规则 |
|---|---|---|
| 继承关系 | 共享属性集合、pattern 重叠、样本标签层级 | 共享属性比例高且无类型冲突；输出 confidence + 样本计数 |
| required 约束 | 属性在样本中的出现率 | 出现率高且样本量足够；不因单条样本提升 |
| maxCount/minCount | 观察到的多值分布 | 取观察上限 + 余量；不推断严格上限除非证据充分 |
| enum | 低基数离散值 | 只在类型/语义适合时；输出候选值集合 |
| 数值/日期范围 | 样本 min/max | 留余量；不把样本边界当业务硬边界 |
| 时间画像 | 时间表达/动词/样本有效区间 | 仅提出 STATE/EVENT/PLAN 候选与 validity 要求；证据不足则不提案 |
| 基数 | 同一基数作用域（`keyRoles`）下的并发对象数 | 只在样本稳定时提案；冲突样本降低 confidence |

输出：

```java
record BootstrapProposal(
    String kind,                 // INHERITANCE / CONSTRAINT / TEMPORAL_PROFILE / CARDINALITY
    String targetType,
    String targetItem,
    Object proposedValue,
    double confidence,
    List<String> evidence,       // 样本/字段/计数，不含客户敏感原文
    List<String> conflicts
)
```

规则：

- 提案排序确定性（target/kind/item/evidence）；
- 永不自动应用、永不分配版本、永不删除既有定义；
- 宿主审阅后走版本追加；
- 草稿可由宿主显式丢弃；**本体版本不得 TTL/定时删除**。

### 4.9 统一抽取契约

```java
record OntologyExtractionContract(
    String ontologyVersion,
    String contractHash,
    EntityContract entities,
    RelationContract relations,
    AttributeContract attributes,
    TemporalContract temporal,
    DocumentValidityPolicy documentValidity,
    EvidenceContract evidence,
    ExtractionMode mode,             // STRICT / PREFER / OPEN
    Map<String, String> fallback     // 关系类型无法解析等策略
)

record DocumentValidityPolicy(
    boolean requireDocumentMetadata,     // 关系声明 DOCUMENT_* 时，来源文档必须带时效或显式 unknown
    ValiditySource defaultValiditySource,// 新谓词默认 ASSERTION_ONLY
    Set<DocumentType> allowedDocumentTypes,
    MissingValidityBehavior missingBehavior // UNKNOWN / REVIEW / REJECT（按 mode 覆盖）
)
```

生成规则：

1. 输入：canonical ontology + mode + 文档/切片上下文。
2. 输出四件套：
   - JSON Schema（实体/关系/断言/属性/时间/证据）；
   - Prompt 片段（类型、角色、方向、基数提示、时间规则、证据规则）；
   - Validator 规则（与 Schema 同源）；
   - `contractHash`（SHA-256 canonical JSON）。
3. Prompt 使用**局部本体邻域**：按文档关键词/实体类型/关系 pattern 选出相关子图，避免整本 ontology 进 Prompt；校验仍用完整 schema。
4. 契约哈希进入：
   - 抽取任务 context；
   - 断言 `contractHash`；
   - 缓存 key（同文档/切片/契约才复用抽取缓存）；
   - 审计/复现。
5. 金样测试：同一契约生成的 Schema/Prompt/Validator 哈希固定；修改任一生成器必须更新金样并解释差异。
6. 兼容：旧抽取器只产出 `ExtractedRelation` 时，适配器补默认角色、`timeUnknown=true`、`contractHash=legacy`；不阻断旧调用。
7. 文档时效策略进入契约：谓词的 `validitySource`/`documentTypes`、缺失时效时的 `UNKNOWN/REVIEW/REJECT`、是否要求条款级覆盖；Prompt 明确“文档生效/废止信息只决定政策是否现行，不替代事实时间判断”。
8. `contractHash` 覆盖 `DocumentValidityPolicy`；策略变化必须产生新哈希，旧断言保留原哈希。

### 4.10 实体融合与消歧

当前按名称 + 别名合并；目标增加：

1. **类型兼容**：相同类型，或一方是另一方父类型；不兼容 → 阻断自动合并，进入人工审核。
2. **约束预检**：合并后的属性是否满足 required/unique/range；冲突列出，不自动解决。
3. **合并预览**：受影响实体、关系/断言、边 ID 变化、属性冲突、证据数量、预计删除/新增边数。
4. **属性保留**：每个来源的值保留在断言/证据中；实体属性展示可选择“最新/最高置信度/全部”，但不得静默丢弃来源值。
5. **关系/断言解析（不改历史）**：
   - 历史参与者保持原 `entityId`，**禁止 UPDATE**；
   - 查询/投影按 alias map 解析身份后重算边 ID；
   - 谓词/方向不变时边 ID 按规范端点重算；
   - 合并产生重复边时按规范端点合并投影；
   - 断言 supersede 链保留；
   - 全过程审计 + outbox，事务提交后投影。
6. **人工审核**：类型不兼容、约束冲突、属性冲突必须审核；审核动作可 approve/reject/override，记录操作者与理由。
7. 自动合并只保留“名称/别名完全一致 + 类型兼容 + 无约束冲突”的保守路径；其余不自动。

### 4.11 约束执行边界

- 核心约束（required/min/max/unique/enum/regex/range/角色/方向/基数/时间）由 Java 确定性执行。
- 复杂业务规则通过受支持的 SHACL 子集表达；不支持的构造在导入/保存时明确报告。
- 不实现通用规则引擎；不做 OWL DL 推理；不做传递闭包推理（继承闭包除外）。
- 约束失败只产生诊断/审核项，不静默改数据；STRICT 才拒绝记录。
- 文档时效由确定性窗口/事件计算（`inForceAt`）；不做法律推理；缺失/冲突只产生审核项，不阻断文档与历史断言的保留。

---

## 5. 时态边与断言层

### 5.1 边身份：三种方案对比

| 方案 | ID | 优点 | 缺点 | 结论 |
|---|---|---|---|---|
| A. 端点对（现状） | `md5(src+tgt)` | 兼容现有数据/API | 谓词碰撞、方向丢失、属性覆盖 | 淘汰 |
| B. 谓词级 | `md5(src, predicate, tgt)` | 保留邻接/度数/路径/向量假设；可区分谓词与方向；ID 稳定 | 需要迁移旧 ID；同一实体对可能多条边 | **采用** |
| C. 断言级 | `md5(assertionId)` | 历史天然多边 | 拓扑/算法/向量爆炸；同一事实重复边 | 拒绝 |

边 ID 规则：

```text
DIRECTED:
  edgeId = "rel-" + md5(workspaceId + "\u0000" + srcEntityId + "\u0000" + predicateIdentity + "\u0000" + tgtEntityId)

UNDIRECTED / SYMMETRIC:
  a = min(srcEntityId, tgtEntityId)
  b = max(srcEntityId, tgtEntityId)
  edgeId = "rel-" + md5(workspaceId + "\u0000" + a + "\u0000" + predicateIdentity + "\u0000" + b)
```

- **workspaceId 是边身份的一部分**：不同知识库可以有同名实体与相同谓词，不能共用一条边或互相覆盖。
- **不把时间、断言 ID、ontologyVersion 放进边 ID**；时间变化不产生新边身份。
- `predicateIdentity = Identity.identityId(relationType)`；显示名只在本体/UI。
- 对称谓词的逆就是自身；非对称谓词不得用 UNDIRECTED 语义。
- 旧边保留 `legacyRelationId` 映射；新 API 接受旧 ID 并解析到新边（迁移期，需同时带 workspace）。

### 5.2 断言记录

```java
record RelationAssertion(
    String assertionId,              // UUIDv7 / 时间有序
    String factId,                   // 逻辑事实 ID：hash(workspace, relationType, identityCanonical)；对称谓词忽略方向
    int versionNo,                   // factId 内单调递增版本号
    String idempotencyKey,           // 去重键，唯一索引 (workspace, key)
    String workspaceId,
    String ontologyVersion,
    String contractHash,
    String relationType,             // predicate identity
    Directionality directionality,
    List<AssertionParticipant> participants,
    Instant validFrom,
    Instant validTo,                 // null = open-ended；timeUnknown 时也为 null
    Instant textValidFrom,           // 文本原始时间（裁剪前；DOCUMENT_* 必填时用于恢复）
    Instant textValidTo,
    TimeKind timeKind,               // STATE / EVENT / PLAN / TIMELESS
    TimePrecision timePrecision,
    String timeZone,
    boolean timeUnknown,
    ValiditySource validitySource,
    DocumentValiditySnapshot documentValiditySnapshot,
    String documentLifecycleEventId,
    String sourceProvisionId,        // 条款级来源；文档级为 null
    boolean provisionUnresolved,     // 无法确定条款归属
    Instant recordedAt,              // 事务时间：首次记录
    Instant supersededAt,            // 更正时间；自然结束为 null
    Instant retractedAt,
    AssertionStatus status,          // ACTIVE / SUPERSEDED / RETRACTED
    EndReason endReason,             // NATURAL / CORRECTION / RETRACTION / LEGACY_SOURCE_MISSING / null
    List<String> supersedesAssertionIds, // 本版本替代的旧版本；拆分时可多于一个
    double confidence,
    String description,
    Map<String, Object> attributes,  // 已绑定/校验的属性
    List<AssertionEvidence> evidence,
    String sourceDocumentId,
    String sourceRevisionId,         // 来源修订标识；无版本号时用正文指纹
    String sourceChunkId,
    ProjectionState projectionState,
    String projectedEdgeId,
    Instant projectedAt
)
```

说明：

- `factId = sha256(workspaceId | relationType | identityCanonical)`。首发 `identityRole` 固定为 `SUBJECT`、`OBJECT`（均要求 `maxCount=1`）；**辅助角色与属性值不参与身份计算**。注意与 §4.3 的基数作用域 `keyRoles` 区分：后者决定“按谁做函数依赖”，可以只含 `{SUBJECT}`。
  - `DIRECTED`：`identityCanonical = sorted(identityRole:entityId)`；
  - `UNDIRECTED`/`SYMMETRIC`：`identityCanonical = sorted(entityId)`（忽略 SUBJECT/OBJECT 方向），与边规范化的无向端点排序一致，保证 `A→B` 与 `B→A` 是同一 `factId`；
  - 身份归一必须先于哈希；不得先按角色拼接再排序字符串（那会让对称互换得到不同哈希）。
- 身份、赋值、来源、修订链、窗口五件事分开：
  - **业务身份** = `factId`（身份角色是谁、什么谓词）；
  - **业务赋值** = 版本的辅助角色参与者 + 属性值 + 描述；
  - **证据来源** = `sourceDocumentId/sourceRevisionId/sourceChunkId/evidence`，多来源不改变 `factId`；
  - **修订链** = 仅由 `assertion_supersede_link` 表达（替代/更正）；没有 link 的同 `factId` 版本是**并发佐证**，不是替代；
  - **窗口成员** = 每个版本自己的 `validFrom/validTo`；同一 `factId` 可有多个并存窗口版本。
- `factId` 相同但 `validFrom/validTo` 不同的断言是**同一事实的多个窗口版本或并发佐证**，不是多条事实；基数与“当前事实”按 **`factGroupId`** 去重（未合并时 `factGroupId = factId`，合并后按 alias 快照计算，见 §7.6）。
- 同一 `factId` 同时存在多个并发佐证（例如两份文件证明同一任职）时，不互相 supersede；查询聚合全部链头的证据与来源。若辅助角色或属性值不一致，进 `attributeConflicts` / 审核，不静默择一。
- 同一文档族的新版本文件重新断言同一事实时，仍是**同一 `factId`**；是否需要替代旧版本由文档生命周期事件（整份废止/替代）或显式 `CORRECT` 决定，不能仅因“来自新文件”就新建身份。
- **实体合并的事实分组（确定性计算，不持久化身份映射）**：`factId` 永不变；**查询**按 `knownAsOf ?? queryStartedAt` 取 alias 快照；**写入准入**不使用请求入口的 `queryStartedAt`，而是在取得 `alias_version` 共享锁与基数守卫后做锁内当前读（§7.3）——冻结在加锁之前的请求视图会让两个事务分别按旧/新身份锁不同守卫行，从而绕过同一基数约束。按选定快照把参与者解析为规范实体 ID 后再算 `factGroupId = sha256(workspaceId | relationType | canonicalIdentity)`（canonicalization 规则与 `factId` 相同，`UNDIRECTED/SYMMETRIC` 仍按排序后的规范 ID 集合）；未合并时 `factGroupId = factId`。alias 历史是 append-only（`revoked_at` 终止），因此可重放任意时点的分组，不需要第二套身份真相或物化映射表。断言里始终保存原始参与者 ID 与证据，不因合并改写；撤销 alias 后按同一快照重算即自然回退（连续合并 `A→B→C` 与部分撤销也由传递解析处理，不靠单行映射）。
- `versionNo` 在同一 `factId` 内单调递增，用于并发写入冲突检测。
- 旧版本被替代时，替代关系写入 `assertion_supersede_link`（多对多）；`supersedesAssertionIds` 是写入时的输入，读取以 link 表为准。反向 `supersededByAssertionIds` 由 link 表查询得出，不单独持久化。
- link 不限制后继数量：拆窗时一个旧版本可同时链接到多个后继窗口版本；同一次替代操作产生的全部 link 共享 `supersede_op_id`，并在同一事务内原子写入。
- 写入 supersede link 时，同事务把旧版本的 `supersededAt` 置为该 link 的 `linked_at_ms`；事务可见性与链头判定必须使用同一时间，避免两套“当时是否已被替代”的答案。

参与者：

```java
record AssertionParticipant(
    String role,                     // SUBJECT / OBJECT / AUXILIARY_*
    String entityId,
    int ordinal,
    String entityType              // 抽取时的类型，便于审计
)
```

证据：

```java
record AssertionEvidence(
    String chunkId,
    String documentId,
    String quote,
    int startOffset,
    int endOffset,
    double confidence,
    String sourceFile
)
```

关键约束：

- `assertionId` 全局唯一（按 workspace 作用域）；`idempotencyKey` 在 `(workspaceId, idempotencyKey)` 唯一；
- `participants` 恰好包含一个 SUBJECT 与一个 OBJECT；辅助角色可有多个（首发）；
- `timeUnknown=true` 时 `validFrom/validTo` 必须为 null；
- `timeKind=TIMELESS` 时 `validFrom/validTo` 必须为 null 且 `timeUnknown=false`，`validitySource=ASSERTION_ONLY`；它表示“有效时间不适用”，不是未知；
- **TIMELESS 事实同样进入断言层**：接受事务可见性（`recordedAt/supersededAt/retractedAt`）判定，可用同一版本机制更正/撤回/复现历史认知；只是不参与有效时间判定；
- `validFrom < validTo`（两者都非空）；**不允许零长度区间**，EVENT 用精度桶表达；
- `recordedAt` 不可变；`supersededAt/retractedAt` 只由状态转换写入；
- `status=SUPERSEDED` 必须有 `supersededAt` 且 `assertion_supersede_link` 中至少一条指向后继；
- `status=RETRACTED` 必须有 `retractedAt`；
- 自然结束的**新版本**本身不写 `supersededAt`，写 `validTo` 与 `endReason=NATURAL`；被它关闭的旧版本按 `SUPERSEDED` 写 `supersededAt` 与 link；
- 一个旧版本拆成多个窗口版本时，每个新版本都写 link 指向同一旧版本，新版本之间不互相 supersede；
- `DOCUMENT_CLIPPED` 若后续启用，必须同时保存 `textValidFrom/textValidTo` 与文档窗口快照，窗口扩大时按文本时间重算新版本；
- 断言不可硬删除（除显式隐私清除，见 §7.6）；历史版本保留。

### 5.3 双时间语义

#### 有效时间

- `validFrom` 含、`validTo` 不含（半开区间 `[from,to)`）用于 STATE/PLAN；
- EVENT 用**精度桶**表达：存储为 `[桶起点, 桶起点 + 精度单位)` 的半开区间（如 DAY → `[2024-01-01, 2024-01-02)`）；比较统一用 `from <= t < to`；
- **不允许零长度区间**；`validFrom == validTo` 是非法断言（`TEMPORAL_INVALID_INTERVAL`）；即时事件的“零长”语义由最小精度桶承担；
- `validTo=null` 且 `timeUnknown=false` = 开放式，表示“目前仍有效”；
- `timeUnknown=true` = 不知道何时有效；不得当作开放式；
- 精度：`YEAR/MONTH/DAY/HOUR/MINUTE/SECOND`；
  - 日期精度归一化为该精度的区间（如“2024” → `[2024-01-01, 2025-01-01)`，按文档/KB 时区）；
  - 查询精度更细时按区间包含判断；
- 时区：存储 UTC epoch millis + 原时区/偏移 + 原文；日期型有效时间按 KB/文档时区解释；查询可显式传 `anchorTime` + `timeZone`；
- 相对时间：
  - 抽取：锚定文档 `referenceTime`（文档发布日期/文档日期），不锚定入库时间，也不把文档生效日期当作事实时间锚点；
  - 查询：锚定 `TemporalQuerySpec.anchorTime`（缺省 = `queryStartedAt`）；
  - `referenceTime` 缺失 → `timeUnknown`，保留时间表达原文，不猜测；
- 时间表达原文与归一化结果都保存，便于审计与纠错。
- 文档级有效期（法规/政策是否现行）是**另一层时间**，不自动等于事实有效时间；只有 `DOCUMENT_*` 谓词继承，见 §5.7。

#### 事务时间

- `recordedAt`：首次写入时间；
- `supersededAt`：被更正的记录时间；
- `retractedAt`：被撤回的记录时间；
- `queryStartedAt`：**每个请求只取一次**，作为该请求的“现在”；`asOf=now`、`knownAsOf=null`、`inForceNow` 全部使用它，避免同一次查询内多个时钟读数；
- `knownAsOf(t)`：`recordedAt <= t AND (supersededAt IS NULL OR supersededAt > t) AND (retractedAt IS NULL OR retractedAt > t)`；
- `asOf(t)`：有效时间包含 t；
- 两者可组合：`asOf=2024-06-01, knownAsOf=2024-07-01` = “2024-06-01 的事实，在 2024-07-01 时系统认为是什么”。

#### 版本选择顺序（规范）

任何有效时间查询都必须**先选事务可见版本，再判有效时间**：

```text
k = knownAsOf ?? queryStartedAt
1. 事务可见候选 = { a | a.recordedAt <= k
                     AND (a.supersededAt IS NULL OR a.supersededAt > k)
                     AND (a.retractedAt IS NULL OR a.retractedAt > k) }
2. 对候选做有效时间判定（asOf 或 [from,to) 相交）
3. 按 `factGroupId` 分组（默认即 `factId`；实体合并后按 alias 快照在 `k` 时点解析参与者并重算），组内先求**修订链头**，再按有效时间聚合：
   - 链头 = 组内未被“事务可见的 supersede link”指向的版本（`link.linked_at_ms <= k` 才生效）；链头可以有多个；
   - 多链头 = 并发佐证或多窗口版本，全部保留；**不得因为 versionNo 较小或来源较旧就丢弃**；
   - 对链头逐个做第 2 步的有效时间判定，保留所有命中窗口；
   - 聚合链头的 evidence/sourceChunkIds；辅助角色或属性值不一致时进 `attributeConflicts`，不静默择一；
   - 同组被 link 替代的版本不参与事实融合（除非 `includeSuperseded=true` 走审计）
4. includeSuperseded=true 只额外返回事务不可见版本（SUPERSEDED/RETRACTED），标 auditOnly=true；
   审计版本不参与事实融合、不计入排序分数、不进入 Prompt 的“当前事实”区
```

- “最新版本”在本文档中一律指**链头**，不是 `versionNo` 最大者；`CORRECT` 只关闭其**显式 supersede link 指向的版本**，不按 `factId` 关闭其余链头：同一事实的其他来源或未受影响窗口仍是合法链头，更正后可以仍有多个链头。并发佐证不产生替代关系。
- 更正范围以显式被替代 ID 集合为准：一次更正可以链接一个或多个旧版本；未被链接的版本保持原状；不得把“同 factId”本身当作关闭条件。
- 多来源验收：
  - 同事实两来源重叠窗口：两份文档同 `factId`、无 link → 查询返回一条事实，`assertionIds` 含两条，证据合并；
  - 同内容替代文件：新旧文件断言同 `factId`；仅当文档事件/显式更正要求替代时才写 link，否则作为并发佐证保留；
  - 仅辅助角色变化：`factId` 不变；同窗口内辅助角色不同 → `attributeConflicts` + 审核，不新建事实。

- `knownAsOf` 不改变有效时间判定；未给 `asOf/from/to` 时，有效时间按 `queryStartedAt` 的当前时点判定（仅对显式时间查询生效；`none()`/旧客户端不做任何时间过滤）。
- **禁止**“仅因旧版本覆盖查询时间就返回旧版本”：如果更正后的新版本不再覆盖该时间，结果就是不成立，而不是回退到已纠正的旧版本。
- 反例验收：事实原记 `[2020-01-01, null)`，后被更正为 `[2020-01-01, 2021-01-01)`；查询 `asOf=2022-06-01` 且未给 `knownAsOf` → 不返回该事实；给 `knownAsOf=更正前` → 返回旧版本。
- 时间未知的断言没有有效区间：`INCLUDE` 时以“未知”进入结果并标注；`EXCLUDE` 时丢弃；`REQUIRE` 时**只保留未知时间断言**（用于“缺有效期”审计查询）；TIMELESS 固定 `timeUnknown=false`：`EXCLUDE` 不排除，`REQUIRE` 不返回（它不是未知），见 §8.1.1。

#### 自然结束 vs 更正

| 场景 | 操作 | 旧断言 | 新断言 | 查询效果 |
|---|---|---|---|---|
| 文档写明“2020–2022 在职” | 初次写入带 `validTo=2022` | — | ACTIVE，validTo=2022 | 2021 as-of 命中；2023 不命中 |
| 新文档说“他 2022 年离职” | 关闭：新版本同事实 + `validTo=2022`，`endReason=NATURAL`，旧版 SUPERSEDED | SUPERSEDED，supersededAt=记录时间 | ACTIVE，validTo=2022 | 当前不命中；历史仍可查；事务时间可查“之前以为在职” |
| 新文档纠正“其实 2023 年才离职” | 更正：新版本 validTo=2023，`endReason=CORRECTION` | SUPERSEDED | ACTIVE，validTo=2023 | 2022 as-of 命中新版本；已知时间早于更正时命中旧版本 |
| 文档被判定错误/撤回 | 撤回：`status=RETRACTED`，不产生替代 | RETRACTED | — | 默认查询不命中；审计可查 |

> 关闭也是追加新版本，不原地修改旧断言；这样事务时间与审计链完整。

### 5.4 边投影

边是**当前读模型**，字段：

```java
record RelationEdgeProjection(
    String edgeId,
    String workspaceId,
    String relationType,
    Directionality directionality,
    String srcId,
    String tgtId,
    List<TimeInterval> validityWindows,  // 事务活跃断言的已知区间集合，合并重叠/相邻
    Instant validFrom,                   // 主窗口缓存（仅展示/粗筛，非权威）：优先包含最近投影时刻；否则最近窗口
    Instant validTo,
    TimeKind primaryTimeKind,
    Set<TimeKind> timeKinds,             // 可能混合 STATE/PLAN
    TimePrecision timePrecision,
    boolean timeUnknown,                 // 是否存在活跃的未知时间断言
    EdgeStatus status,                   // ACTIVE / CONFLICT / INACTIVE
    List<String> assertionIds,
    String ontologyVersion,
    String contractHash,
    double confidence,
    Map<String, Object> attributes,      // 最近投影的聚合缓存；查询按命中断言重算
    List<String> attributeConflicts,     // 冲突键，不静默覆盖
    String description,                  // 最近投影摘要；查询按命中断言重算，不含历史调和
    String keywords,
    double weight,
    List<String> sourceChunkIds,
    List<String> filePaths,
    long projectionVersion,
    Instant updatedAt
)
```

规则：

1. **一个谓词级身份一条边**；不按断言/时间片复制。
2. `validityWindows` 来自该边所有**事务活跃**断言的有效区间；重叠/相邻合并；空表示全部时间未知。
3. **不保存权威的“当前有效摘要”**：边上的 `attributes/description/confidence` 只是**最近一次投影时的聚合缓存**，查询必须按命中断言重新生成视图；不得用边摘要回答某个历史/未来时点。
   - `validFrom/validTo` 为主窗口缓存，仅用于展示与粗筛（非权威）；判定是否“当前有效”一律在读取时按 `queryStartedAt` 计算。
   - 自然到期、未来生效、暂停/恢复都不需要新写入；读取时窗口计算即可反映。
4. `timeKinds` 保留混合类型；查询可按 `timeKind` 过滤（如只要 STATE，不要 PLAN）。
5. `timeUnknown=true` 时，默认查询是否包含由 `TemporalQuerySpec.timeUnknownPolicy` 决定；边本身保留未知标记。
6. 多断言同一谓词/端点：
   - 证据合并、`assertionIds` 列表；
   - 属性：按**查询命中的断言**生成；同一时点多个断言的属性不一致 → 保留各来源值并写入 `attributeConflicts`；不得把不同时期的属性合并成一个“当前值”；
   - 描述：只汇总**查询时点有效**的断言；历史描述不进入当前描述。
7. `status=CONFLICT` 只是**投影提示**，不是整条边/整个事实的永久属性：冲突按 `(factId, keyRoles 作用域, 命中窗口)` 在查询时结合 `knownAsOf` 重算；只有命中冲突版本/窗口的请求才排除或标记，其他时点仍正常返回。`includeConflicts=true` 允许返回冲突部分并标注。
8. **边删除条件只有“事务层已无活跃断言”**（全部撤回/替代且无后继），不得因自然到期删除；自然到期的边保留身份，当前查询不返回，历史查询仍可重建。
9. 边是派生读模型，不作为唯一真相；任何冲突都能回查断言。
10. 事务活跃 ≠ 当前有效：`status=ACTIVE` 只表示投影输入存在；是否在 `t` 有效由窗口计算，二者不得混用。
11. 边投影只服务“当前认知”的候选召回；`knownAsOf` 指向过去的查询以断言层为准，不从边反推历史版本。`validityWindows` 只用于剪枝与展示，不参与事务可见性判定。

### 5.5 基数冲突与边状态

- 断言写入时检查基数；冲突 → 断言仍 ACTIVE，边 `status=CONFLICT` 作为投影提示，并生成带**冲突断言 ID 与冲突窗口**的审核项。
- 默认查询：不把冲突版本/窗口当作确定事实；同一 `factId` 在其他时点的无冲突窗口仍可返回；可在结果中返回 `conflicts` 摘要。
- 审核动作：
  - 选择一条断言保留，其余 SUPERSEDED（需理由）；
  - 修改有效时间消除重叠；
  - 撤回错误断言；
  - 接受并存（仅当业务确认基数应放宽，随后升版本改本体）。
- 任何审核动作写审计日志；不自动改本体版本。

### 5.6 一个完整时间线示例

```text
2024-01-10 抽取文档 D1：
  A works_for B，valid=2020-01-01..open，recorded=2024-01-10，ACTIVE

2024-03-02 抽取文档 D2：
  A works_for B，valid=2020-01-01..2024-01-01，endReason=NATURAL
  → D1 SUPERSEDED（supersededAt=2024-03-02），D2 ACTIVE

2024-05-20 人工更正：
  A works_for B，valid=2020-01-01..2024-04-30，endReason=CORRECTION
  → D2 SUPERSEDED，D3 ACTIVE

查询：
  asOf=2022-06-01, knownAsOf=2024-02-01 → D1（当时认为在职，开放）
  asOf=2022-06-01, knownAsOf=2024-04-01 → D2（当时认为 2023 年底离职）
  asOf=2022-06-01, knownAsOf=2024-06-01 → D3（更正后 2024-04 离职）
  当前（2024-06+）→ 无窗口覆盖当前；边身份保留，当前查询不返回，不删除
  历史 as-of=2022 → 以 knownAsOf=当前 从断言层重建，命中 D3；给 knownAsOf=2024-02 则命中 D1
```

### 5.7 文档有效期（法规 / 政策 / 合同）

#### 5.7.1 为什么必须与事实有效期分开

法规、政策、合同、标准自身有生效、修订、废止、暂停、恢复；它们陈述的事实另有自己的有效时间。两者混淆会产生两类错误：

- **把文档有效期套到所有事实**：某份 2015 年政策写了“某人在 2010—2014 年任职”，若按政策 2015 年生效裁剪，历史事实会被抹掉；
- **只看文档是否现行**：废止的是“文件”，不是“文件描述的历史事件”；已废止文件仍是历史事实的证据。

因此：

- 文档时效是独立层：`DocumentValidity` + 生命周期事件；
- 事实有效时间仍由文本/人工/查询规则决定；
- 只有本体声明 `validitySource=DOCUMENT_*` 的谓词才继承文档/条款窗口；
- 已废止文档不删除、不清空，仍可作为历史证据与审计依据。

#### 5.7.2 `DocumentValidity`

```java
record DocumentValidity(
    String documentId,
    String workspaceId,
    String documentFamilyId,            // 事项/政策族；latest 选择先在族内进行
    String topicKey,                    // 规范化主题（如 housing_fund.withdrawal）
    DocumentType documentType,          // LAW / REGULATION / POLICY / CONTRACT / STANDARD / REPORT / OTHER
    String title,
    String issuer,                      // 发布机关
    String jurisdiction,                // 适用地域/层级
    String documentNumber,              // 文号
    String versionLabel,                // 版本/修订号
    Instant publishedAt,                // 发布日期；只是元数据，不是生效时间
    List<TimeInterval> inForceWindows,  // 生效区间集合，支持暂停后恢复、多次修订
    TimePrecision precision,
    String timeZone,
    boolean validityUnknown,            // 存在无法确定的时间段（不等于全程未知）
    DocumentStatus status,              // DRAFT / EFFECTIVE / SUSPENDED / REPEALED / SUPERSEDED / UNKNOWN
    String supersedesDocumentId,
    String supersededByDocumentId,
    List<String> amendsDocumentIds,
    long eventHighWatermark,            // 派生窗口对应的最后事件序号
    String sourceChunkId
)
```

语义：

- `inForceWindows` 为半开区间 `[from, to)`；`to=null` 表示截至当前仍有效；
- `inForceWindows` 是**当前已知窗口的物化缓存**，真相是 `DocumentLifecycleEvent` 序列（含初始 `PUBLISH` 基线）；每次追加事件在同一事务内确定性重算窗口，事件历史永不覆盖；`knownAsOf` 按事件 `recordedAt` 重建当时窗口；
- **所有派生窗口必须能只凭事件重建**，不得依赖文档行上的当前字段；`eventHighWatermark` 记录缓存对应的事件序号，便于校验与重建；
- 暂停/恢复/修订产生多个窗口，例如 `[2018-01-01, 2020-06-01)`、`[2021-01-01, null)`；
- 空窗口 + `validityUnknown=false` + `status=DRAFT` = 尚未生效；空窗口 + `validityUnknown=true` = 未知；
- `status` 只用于展示/筛选辅助，**是否现行一律由 `inForceAt(t)` 计算**，避免状态字段与窗口漂移；
- `status=EFFECTIVE` 且窗口为空 → `DOCUMENT_VALIDITY_INCONSISTENT` 审核项，不以状态强行推导窗口；
- **`validityUnknown` 的精确含义**：表示“存在无法确定的时间段”，不是“全程未知”。若事件重放得到包含 `t` 的已知窗口，则在该 `t` **可证明现行**，同时保留 `validityUnknown=true`；未知时间段只影响“其余时间是否现行”的判定与完整性声明，不得反过来否定已知窗口，也不得把文档当作已废止。查询必须同时返回未知标记与原文依据；不得仅凭 `validityUnknown=true` 把有已知命中窗口的文档排除出现行候选。
- `documentFamilyId/topicKey` 用于“最新政策”的候选族范围；为空时不参与分组淘汰，只作为普通文档参与相关性候选。

#### 5.7.3 生命周期事件

```java
record DocumentLifecycleEvent(
    String eventId,
    String workspaceId,
    String documentId,
    long sequence,                 // 同一文档内单调递增；同日事件排序依据
    String eventKey,               // 稳定幂等键：sha256(type|effectiveAt|null|effectiveTo|null|provisionId|null|overrideFlag|correctsEventId|null|sourceDocumentId|null|payloadHash)；不含 sequence
    DocumentEventType eventType,   // PUBLISH / AMEND / REPEAL / SUPERSEDE / SUSPEND / RESUME / CORRECT
    Instant effectiveAt,           // 有效时间：现实中何时生效；未知时 null（仅 PUBLISH 允许）
    Instant effectiveTo,           // PUBLISH/AMEND 的自然结束；null = 开放
    Instant recordedAt,            // 事务时间：系统何时记录
    TimePrecision precision,
    String sourceDocumentId,       // 依据的公告/决定/新版本
    String targetProvisionId,      // 条款级事件时非空
    boolean overrideDocumentWindow, // 条款事件：允许超出文档窗口（需依据）；文档事件恒 false
    String correctsEventId,        // CORRECT 指向被更正事件
    List<EventCorrection> corrections, // CORRECT 的结构化更正内容
    String reason,
    String operator
)

record EventCorrection(String field, String oldValueJson, String newValueJson) {}
// field 仅允许 effectiveAt / effectiveTo / overrideDocumentWindow / precision；其他字段拒绝
```

更正语义：多条 CORRECT 对同一目标事件按 `(recordedAt, sequence, eventId)` 依次应用字段补丁，同字段后写覆盖先写；写入期 `oldValueJson` 与“已应用此前更正后的值”比对，不一致拒绝。重放只依赖 `newValueJson`，因此任一 `knownAsOf` 下结果确定。
事件载荷规则：

- **基线事件**：每个文档必须以 `PUBLISH` 开始，可携带 `effectiveAt/effectiveTo/precision`；没有日期时 `effectiveAt=null`，reducer 置 `validityUnknown=true`，不产生窗口。**起点未知但自然结束已知时，`effectiveTo` 仍要保存**（例如“某年发布、2025 年废止，但发布日期不明”）：它作为后续 `SUSPEND/RESUME` 的上界，不因起点未知而丢弃。
- **基线唯一性**：每份文档最多一个文档级 `PUBLISH` 基线。写入期发现同一文档已有可见 `PUBLISH` 时拒绝（`DUPLICATE_PUBLISH_BASELINE`），修订/补录必须走 `AMEND` 或 `CORRECT`；该检查在同一文档的事件追加事务内串行（文档级锁/守卫行），并发首次写入只允许一条提交。迁移或外部导入产生的重复基线保留为历史，但 reducer 在**更正物化之前、按原始 `(recordedAt, sequence, eventId)`** 固定基线身份（CORRECT 补齐起点不改变基线选择），只采用最早的一条：其余**未知起点** `PUBLISH` 在归约与 `validityUnknown` 计算中都被排除、不得覆盖 `pendingEnd`；其余**有日期** `PUBLISH` 规范化为 `AMEND`。两者都产生 `DUPLICATE_PUBLISH_BASELINE` 审核项。
- **自然结束**：`PUBLISH/AMEND` 的 `effectiveTo` 是窗口结束的唯一来源；不得用“有效期 5 年”这类描述在 reducer 里临时推算——解析期必须把它折算成 `effectiveTo` 并标 `derived=true`。
- **CORRECT**：必须带 `correctsEventId` 与至少一条 `EventCorrection`；reducer 按排序**依次应用**所有事务可见更正（见下），旧事件保留、不原地修改。`EventCorrection` 是**字段补丁**：同一字段后应用的更正覆盖先应用的；`oldValueJson` 仅用于写入期校验（可为 null 表示不校验），校验基准是“已应用此前全部更正后的物化值”，不参与重放结果。
- **排序**：有日期事件按 `(effectiveAt, sequence, eventId)`；未知起点的 `PUBLISH` 基线先于所有有日期事件归约（内部按 `recordedAt, sequence, eventId`）。`sequence` 由写入方在同一事务内分配。
- **无日期记录**：只有 `PUBLISH` 允许 `effectiveAt=null`（表示“生效时间未知”，不产生窗口）；`AMEND/REPEAL/SUPERSEDE/SUSPEND/RESUME/CORRECT` 必须有 `effectiveAt`，否则无法排序/关闭窗口，拒绝写入。起点未知的 `PUBLISH` 仍可带 `effectiveTo`；DDL 只要求 `effectiveTo > effectiveAt`（两者都有值时）。
- **条款例外标志**：`overrideDocumentWindow=true` 只允许出现在带 `targetProvisionId` 的非 `PUBLISH` 事件上；窗口重建取该条款**更正物化之后**最后一个可见事件的标志值，`CORRECT` 可更正该标志。文档级事件恒为 `false`，否则拒绝写入。
- append-only；不原地修改/删除事件；
- `effectiveAt < recordedAt` 合法（溯及既往），但必须显式记录并带依据；
- `REPEAL`/`SUPERSEDE` 只结束文档或条款的有效性，不删除文档、切片、断言；
- `AMEND` 关联新文档版本（`supersedesDocumentId`/`amendsDocumentIds`），旧版本永久保留；
- 事件写入幂等：`eventId` 与 `(workspaceId, documentId, eventKey)` 双唯一；`eventKey` 由内容派生（不含 `sequence`，重放/重复导入稳定），`null` 字段用 `null-sentinel` 字符串避免唯一索引差异；调用方也可提供等价稳定键。

**窗口 reducer（规范）**：

```text
reduce(events, knownAsOf):
  # 阶段 1a：先固定基线身份（在更正物化之前，按原始记录顺序）
  visible = [e for e in events if e.recordedAt <= knownAsOf]
  docPublishes = [e for e in visible if e.eventType == PUBLISH and e.targetProvisionId == null]
  baselineEventId = argmin(docPublishes).eventId by (recordedAt, sequence, eventId)
                    # 无 PUBLISH 时为空，按 AMEND 语义从首个事件开窗
  # 阶段 1b：更正物化（CORRECT 不生成窗口）
  effective = materializeCorrections(visible)
     - 先按 `(recordedAt, sequence, eventId)` 排序所有 CORRECT；
     - 每个 CORRECT 必须能解析到可见的目标事件；
     - 同一目标事件可有**多条**事务可见 CORRECT（连续纠错）：按上述顺序**依次应用字段补丁**，同字段后写覆盖先写；不得只取最后一条（否则先前更正过的字段会被回退）；
     - 更正链不得成环；CORRECT 不能指向另一个 CORRECT（只直接更正原始事件）；
     - CORRECT 与其目标事件必须处于同一作用域（同为文档级或同一 `targetProvisionId`），跨作用域更正拒绝；
     - 应用全部 EventCorrection 后，目标事件参与后续排序；CORRECT 本身不再进入 reducer。
  # 阶段 1c：在日期分组之前规范化重复基线
  for e in effective where e.eventType == PUBLISH and e.targetProvisionId == null
                       and e.eventId != baselineEventId:
      audit(DUPLICATE_PUBLISH_BASELINE)
      if e.effectiveAt == null:
          remove e from effective        # 不参与窗口，也不参与 validityUnknown 计算
      else:
          e.normalizedType = AMEND       # 按 AMEND 归约
  baseline = effective[eventId == baselineEventId]   # 已物化；可能被 CORRECT 补齐起点
  anyMaterializedPublishWithoutStart = (baseline != null and baseline.effectiveAt == null)
  # 阶段 1d：未知起点基线必须先于所有有日期事件归约，
  # 否则晚到的 PUBLISH 只能设置 pendingEnd，无法约束已经关闭的窗口。
  undated = [e for e in effective
             if (e.normalizedType ?? e.eventType) == PUBLISH and e.effectiveAt == null]
            .sortBy(recordedAt, sequence, eventId)   # 至多一条（baseline）
  dated   = [e for e in effective
             if not ((e.normalizedType ?? e.eventType) == PUBLISH and e.effectiveAt == null)]
            .sortBy(effectiveAt, sequence, eventId)
  ordered = undated ++ dated
  # 约定：null 结束时间表示 +∞；min(null, x) = x，null 不参与大小判断。

  # 阶段 2：按作用域分流（文档与条款互不消费对方事件）
  docEvents  = ordered where targetProvisionId == null
  provEvents = ordered where targetProvisionId != null, groupBy(targetProvisionId)

  # 阶段 3：同一 reducer 分别归约
  # 条款作用域默认以隐式起点 Instant.MIN 开窗（条款没有 PUBLISH），最终由文档窗口求交裁剪；
  # overrideDocumentWindow 从更正物化后的 effective 事件重放（取该条款最后一条），不读 visible/当前行。
  p.overrideFromEvents = (ordered 中最后一条 targetProvisionId == p 的事件).overrideDocumentWindow ?? false
  docWindows  = reduceScope(docEvents, baseStart = null, inheritUnknown = false)
  provWindows = { p: reduceScope(provEvents[p], baseStart = (p.overrideFromEvents ? null : Instant.MIN),
                                 inheritUnknown = anyMaterializedPublishWithoutStart) }
  # provWindows[p] = { windows, validityUnknown }

  # 阶段 4：条款与文档合成
  for p: if p.overrideFromEvents == false:
             provWindows[p] = intersect(provWindows[p], docWindows)   # validityUnknown 取并集
          else:
             provWindows[p] 保留独立窗口，并生成审核项
  return { document: { windows: docWindows, validityUnknown: anyMaterializedPublishWithoutStart },
           provisions: { p: { windows: provWindows[p].windows, validityUnknown: provWindows[p].unknown } } }

reduceScope(events, baseStart, inheritUnknown):
  state = { openStart:baseStart, pendingEnd:null, ended:false, unknown:inheritUnknown, windows:[] }
  for e in events:
    switch (e.normalizedType ?? e.eventType):
    PUBLISH:
      if e.targetProvisionId != null -> error(PROVISION_PUBLISH_UNSUPPORTED)
      if e.effectiveAt == null:
        unknown = true
        pendingEnd = e.effectiveTo   # 起点未知仍保留已知自然结束；null = 无上界
        continue                     # 不开窗；可被后续 CORRECT 补正
      if openStart != null -> close(openStart, min(pendingEnd, e.effectiveAt))
      openStart = e.effectiveAt; pendingEnd = e.effectiveTo; ended = false
    AMEND:
      if e.effectiveAt == null -> error(DOCUMENT_VALIDITY_INCONSISTENT)
      if openStart != null -> close(openStart, min(pendingEnd, e.effectiveAt))
      openStart = e.effectiveAt; pendingEnd = e.effectiveTo; ended = false
    SUSPEND:
      if openStart != null -> close(openStart, min(pendingEnd, e.effectiveAt))
      openStart = null
      # pendingEnd 保留：恢复时仍受原自然到期上界约束
    RESUME:
      if ended -> error(RESUME_AFTER_REPEAL)
      if openStart == null:
        if pendingEnd != null and pendingEnd <= e.effectiveAt -> error(RESUME_AFTER_NATURAL_END)
        openStart = e.effectiveAt   # 起点未知时也只在恢复日开窗：恢复日之后可确定现行，之前保持 validityUnknown
    REPEAL / SUPERSEDE:
      if openStart != null -> close(openStart, min(pendingEnd, e.effectiveAt))
      openStart = null; pendingEnd = null; ended = true
    CORRECT: error(CORRECTION_NOT_MATERIALIZED)
  if openStart != null -> close(openStart, pendingEnd)   # pendingEnd 可为 null（开放）
  merge overlapping/adjacent windows; keep all disjoint windows

close(start, end):
  if end != null and end <= start -> error(TEMPORAL_INVALID_INTERVAL)
  append [start, end)   # end=null 表示开放窗口，直到 END-OF-TIME
```

- reducer 是纯函数，输入事件序列与 `knownAsOf`，输出文档窗口、`validityUnknown` 与各条款 `{windows, validityUnknown}`；不得读取文档行或条款行的当前值。
- **null 的语义统一**：`effectiveTo=null` 表示 +∞；`min(null, x)=x`；`close` 只校验“两者都有值且 `end <= start`”。开放窗口一直延续到 `END-OF-TIME`，直到被后续事件关闭。
- **暂停/恢复保留自然结束**：`PUBLISH [2020,2025)` + `SUSPEND 2022` + `RESUME 2023` → `[2020,2022)`、`[2023,2025)`，不得把恢复窗口变成开放区间。
- **未知起点 + 暂停/恢复**：`PUBLISH effectiveAt=null, effectiveTo=2025` + `SUSPEND 2022` + `RESUME 2023` → 只得到 `[2023,2025)`，`validityUnknown=true`（2022 之前无法确定；`[2022,2023)` 是确定暂停期，可证明不适用；恢复后 `[2023,2025)` 确定现行）。起点未知且 `effectiveTo=null` 时，`RESUME` 只能开开放窗口；`validityUnknown` 保持 `true`。`validityUnknown` **只由基线事件决定**：基线经 CORRECT 物化后 `effectiveAt` 为空才为 true；被排除的重复基线不参与该计算，CORRECT 补齐基线起点后应变为 false。
- **未知基线先归约（顺序不可交换）**：唯一基线（`effectiveAt=null` 时）先于所有有日期事件归约，只设置 `unknown=true` 与 `pendingEnd`；重复基线已在阶段 1c 规范化，不参与此步；随后才按 `(effectiveAt, sequence, eventId)` 处理有日期事件。否则晚于 `SUSPEND/RESUME/REPEAL` 执行的基线无法约束已关闭窗口（反例：未知起点 + `effectiveTo=2025` + `SUSPEND 2022` + `RESUME 2023` + `REPEAL 2026` 必须得到 `[2023,2025)`，而不是 `[2023,2026)`）。
- **先定基线，再更正，再排序**：基线身份在更正物化前按原始记录顺序固定（阶段 1a），`CORRECT` 补齐起点只改变事件值、不改变基线身份；随后累计应用 `effectiveAt/effectiveTo/overrideDocumentWindow`，更正后的值才参与 `undated/dated` 分组与排序；不得边排序边原地改，也不得用“先分组后选基线”的顺序。
- **条款事件独立作用域**：条款 `REPEAL/SUSPEND/RESUME` 只改该条款窗口，不改文档窗口；文档 `REPEAL/SUPERSEDE` 通过阶段 4 的文档窗口交集关闭未显式恢复的条款。
- **条款隐式起点**：条款没有自己的 `PUBLISH`，默认以 `Instant.MIN` 开窗，再与文档窗口求交；只有 `SUSPEND/REPEAL` 的条款事件也必须能正确裁剪文档窗口（例：文档 `[2000,2025)` + 条款 `SUSPEND 2020` → `[2000,2020)`，不得得到空集）。`Instant.MIN` 只用于本地重放，不落库、不出现在 API；`override=true` 的条款不使用隐式起点（避免 `Instant.MIN` 外泄），其窗口只能由显式事件开启。
- **自然到期上界贯穿所有关闭分支**：`PUBLISH/AMEND/SUSPEND/REPEAL/SUPERSEDE` 关闭当前窗口时一律用 `min(pendingEnd, eventAt)`，不得用 `eventAt` 越过自然结束（例：`PUBLISH [2020,2025)` + `REPEAL 2026` → `[2020,2025)`）；`RESUME` 仅在 `pendingEnd == null`（+∞）或 `pendingEnd > effectiveAt` 时恢复，否则 `RESUME_AFTER_NATURAL_END`。
- **连续更正（累计补丁）**：同一目标事件的多次 `CORRECT` 都保留并按 `(recordedAt, sequence, eventId)` 依次应用；同字段后写覆盖先写，早期更正过的字段不会被最后一条补丁回退。`oldValueJson` 仅做写入期校验，不参与重放；写入方校验时给出的基准是“已应用此前全部更正后的物化值”，不一致则拒绝写入。
- **override 由事件重建**：`overrideDocumentWindow` 取该条款**更正物化后** effective 事件中最后一条的标志值（事件载荷），不得读当前条款行或原始 `visible` 行；无该标志的事件视为 `false`。条款从未出现该标志时默认与文档窗口求交。
- 任何无法重建的情况（缺 PUBLISH、REPEAL 无生效时间、CORRECT 指向不存在事件、恢复晚于自然结束）→ `DOCUMENT_VALIDITY_INCONSISTENT` / 对应诊断，不猜测。
- 确定性验收序列：①暂停恢复保留上界；②更正生效日期后重排；③条款废止不影响文档；④文档废止关闭未恢复条款；⑤REPEAL 之后仍能应用对更早事件的 CORRECT（不得因 `stop` 跳过）；⑥`PUBLISH [2020,2025)` + `REPEAL 2026` 仍为 `[2020,2025)`；⑦同一 PUBLISH 连续两次 CORRECT（C1 改起点、C2 改结束），两者都生效且无歧义错误；⑧文档 `[2000,2025)` + 条款只有 `SUSPEND 2020` → 条款 `[2000,2020)`；⑨起点未知但 `effectiveTo=2025` + 暂停/恢复 + `REPEAL 2026` → `[2023,2025)` 且 `validityUnknown=true`（基线先归约，不得得到 `[2023,2026)`）；⑩CORRECT 把条款 override 置为 true 后，窗口合成按物化值处理；⑪两条未知起点 `PUBLISH`（P1 `effectiveTo=2025`、P2 无上界，P2 后记录）必须只采用 P1 上界并产生 `DUPLICATE_PUBLISH_BASELINE` 审核，最终为 `[2023,2025)`；⑫在⑪的数据上追加 CORRECT 把 P1 起点补齐为 2020：基线身份不变、P2 仍被排除，结果 `[2020,2025)` 且 `validityUnknown=false`；⑬混合基线：P1（先记录、未知起点、`effectiveTo=2025`）+ P2（后记录、有日期 2024、`effectiveTo=null`），P2 规范化为 AMEND，序列仍以 P1 的未知基线先归约并产生审核。

#### 5.7.4 条款级时效

```java
record DocumentProvisionValidity(
    String workspaceId,
    String documentId,
    String provisionId,          // 条/款/项 ID；由宿主/解析器稳定生成
    String provisionLabel,       // 展示用“第 X 条”
    String chunkId,              // 与切片映射
    List<TimeInterval> inForceWindows,
    TimePrecision precision,
    String timeZone,
    boolean validityUnknown,
    boolean overrideDocumentWindow, // true = 显式条款级例外（需依据事件与审核）
    String sourceEventId
)
```

- 条款窗口与文档窗口的关系：默认**取交集**；只有 `overrideDocumentWindow=true` 且带独立依据事件时才允许超出文档窗口，并进入审核。该标志必须从事件重放读取（§5.7.3），不得读当前条款行；`DocumentProvisionValidity.overrideDocumentWindow` 只是当前重放结果的展示缓存。
- 文档被 `REPEAL`/`SUPERSEDE` 关闭时，所有未显式恢复的条款同时失效；不存在“文档废止但条款仍现行”的隐式状态。
- 条款级修订只影响该条款，不关闭整份文档；
- 条款 ID 与 chunk 的映射随文档版本保存，不跨版本复用错位；
- **候选筛选必须考虑条款**：先选“文档窗口或任一有 `overrideDocumentWindow=true` 的条款窗口”与查询区间相交的 `documentIds`，再在切片/断言通道按条款窗口精确过滤；不得只按文档窗口预筛而漏掉有效条款；
- UI 默认展示文档级，条款覆盖以表格/抽屉展开（见 §11.2）。

#### 5.7.5 与断言有效期的四种关系

本体 `TemporalProfile.validitySource`：

| 取值 | 断言有效时间来源 | 文档废止/修订时 | 适用 | 首发 |
|---|---|---|---|---|
| `ASSERTION_ONLY`（默认） | 只来自文本/人工 | 不改变断言 | 人物任职、历史事件、与文档现行性无关的事实 | 支持 |
| `DOCUMENT_ONLY` | 完全取来源文档/条款窗口 | 关闭旧断言或生成新窗口版本 | “某政策适用于某群体”“某法规要求某事项” | 支持 |
| `DOCUMENT_FALLBACK` | 文本显式时间优先；缺失才取文档窗口 | 只影响缺失时间的断言 | 合同覆盖期、政策适用对象 | 保留枚举，首发拒绝 |
| `DOCUMENT_CLIPPED` | 文本时间与文档/条款窗口的交集 | 交集变化 → 新断言或审核 | “该规定在生效期间要求的阈值” | 保留枚举，首发拒绝 |

核心规则：

1. 默认 `ASSERTION_ONLY`；新增字段不改变旧本体/旧断言语义；
2. 只有声明 `DOCUMENT_*` 的谓词读取文档时效；首发只实现 `ASSERTION_ONLY` 与 `DOCUMENT_ONLY`，声明其余值 → `UNSUPPORTED_VALIDITY_SOURCE`；
3. `DOCUMENT_ONLY` 下文本给出不同时间 → 诊断 `TEXT_TIME_IGNORED_BY_DOCUMENT_SCOPE`，原文与解析结果存入 `textValidFrom/textValidTo`；
4. 预留 `DOCUMENT_CLIPPED` 时：必须同时保存文本时间与文档窗口快照；交集为空 → `TIME_OUTSIDE_DOCUMENT`，默认审核，不静默丢断言；窗口后续扩大时按文本时间重算新版本，不从被裁掉的区间“恢复”；
5. 继承只影响该谓词断言；实体生命周期、其他谓词、chunk 时间均不变；
6. 断言创建时保存 `documentValiditySnapshot`（窗口、精度、unknown、事件 ID、捕获时间），后续文档变更不改写已有断言；
7. 文档时效变化 → 生成新断言版本或关闭旧断言，走 supersede/outbox，历史保留；同一事实的版本共享 `factId`。

#### 5.7.6 废止 / 修订 / 暂停 / 恢复如何作用于断言

传播只做两件事：**追加断言版本**（同一 `factId`）或**追加替代/更正链接**；任何情况下不 UPDATE 历史断言的参与者、时间、证据和幂等键。

| 事件 | `DOCUMENT_*` 断言 | `ASSERTION_ONLY` 断言 |
|---|---|---|
| 2024-06-01 废止生效 | 该 `factId` 追加版本：`validTo=2024-06-01`、`endReason=NATURAL`，链接 `supersedes=[旧版本]`；旧版本保留 | 不变；事实是否结束由文本决定 |
| 2022 年暂停、2023 年恢复 | 同一 `factId` 拆成两个窗口版本：`[…,暂停日)` 与 `[恢复日,…)`；两者共用一个 `factId`、各自独立 `versionNo`；暂停期无命中 | 不变 |
| 修订扩大/缩小适用范围 | 新文档版本 + 对应新断言；受影响的 `factId` 追加新版本并链接旧版本 | 不变 |
| 更正生效日期（2023-01-01 → 2022-07-01） | 新事件 `CORRECT` 带 `correctsEventId` + 载荷；由事件 reducer 追加新断言版本并链接旧版本；`knownAsOf` 可复现旧认知 | 不变 |
| 文档被替代（新文件取代旧文件） | 旧文档 `SUPERSEDED`；旧断言按新文件生效日关闭（追加版本）；新文件对**同一内容**的断言仍是同一 `factId`；仅当新文件明示更正/替代时才写 supersede link，否则作为并发佐证保留 | 不变 |

规则：

- **多窗口是同一逻辑事实的多个版本**，共享 `factId`；不允许一个断言版本携带多个不连续区间（`RelationAssertion` 只有一对 `validFrom/validTo`）。查询按 `factGroupId` 聚合命中版本；
- 拆窗、合并窗、恢复被裁剪区间都必须能从生命周期事件重放：断言保留 `textValidFrom/textValidTo`（文本原意）与派生窗口，**投影裁剪不销毁原始事实时间**（避免文档窗口再次扩大后无法恢复）；
- 断言必须携带 `sourceProvisionId`（可为空）；条款事件只影响引用该条款的断言，无法确定条款归属的断言按文档级处理并标注 `provisionUnresolved=true`；
- 更正只通过 `CORRECT` 事件 + 载荷表达（`field/oldValueJson/newValueJson`），禁止仅靠自由文本 `reason` 重放；
- 废止不是删除：文档、chunk、断言、证据、本体版本全部保留；
- 投影器只更新当前边视图；历史 as-of 从断言层重建；
- 同一文档多次修订 → 多版本文档 + 多组断言版本，不覆盖；
- 任何传播失败进 outbox 重试/死信，不静默丢失。

#### 5.7.7 溯及既往与事务时间

- 允许 `effectiveAt < recordedAt`（例如 2024 年发布、追溯至 2022 年施行）；
- `asOf=2022` 按有效时间命中；`knownAsOf=2023` 在系统尚未记录时不命中；
- 溯及既往必须：
  - 有依据文档/公告（`sourceDocumentId`）；
  - 生成新版本 + `CORRECT`/`AMEND` 事件，不原地改旧断言；
  - UI 标注“溯及既往”及依据；
- `knownAsOf` 永远可复现“当时系统知道什么”，不因后来追溯而改写。

#### 5.7.8 有效期解析与缺失

入库时从文档元数据/正文解析，**解析结果必须落成显式事件载荷**，而不是只留在当前文档行上：

- “自发布之日起施行” → 基线事件 `PUBLISH.effectiveAt=publishedAt`，标 `derived=true`；
- “自 2024 年 1 月 1 日起施行” → 基线事件显式 `effectiveAt`；
- “有效期至 2026 年 12 月 31 日” → 基线事件 `effectiveTo=2027-01-01`（半开），精度按原文；
- “有效期 5 年” → 基线事件同时写 `effectiveAt` 与 `effectiveTo = effectiveAt + 5 年`（按精度桶取整），标 `derived=true`；**不允许**只在派生层“按自然到期计算”而事件里没有 `effectiveTo`；
- “废止/停止执行” → `REPEAL` 事件；“暂停实施/恢复实施” → `SUSPEND`/`RESUME`；“修订/修正” → `AMEND`；
- 无法解析或缺日期 → 基线事件 `effectiveAt=null` + `validityUnknown=true` + 原文 + `DOCUMENT_VALIDITY_MISSING` 审核项；**不猜测、不用发布日期代替生效日期、不抓取外部法规库**；
- 无日期记录的 DDL 约束：`effective_at_ms` 允许为 `NULL`，`validity_unknown=1` 与 `effective_at_ms IS NULL` 必须同时成立（`CHECK`）；有 `validity_unknown=0` 时必须非空；
- 事件排序：`(workspace_id, document_id, sequence)` 唯一；同一 `effectiveAt` 的事件按 `sequence` 排序，`sequence` 由写入方在事务内单调分配；同一文档同一秒的多次更正不得依赖 `recordedAt` 顺序；
- 解析结果与原文同时保存；人工可追加事件更正，不覆盖解析记录；
- 所有派生窗口必须**只凭事件序列**重建（reducer 见 §5.7.3）；当前文档行只是物化视图，可随时从事件重建。

#### 5.7.9 多份现行文档冲突

- **先划范围再取最新**：`LATEST_IN_FORCE` 的选择域是查询显式给出的 `documentScope`（`documentFamilyId` / `topicKey` / `provisionKey`），不是“同机关同类文件全部”：

  - 未给范围时只能按调用方提供的 `documentIds` 工作；缺失范围返回 `SCOPE_REQUIRED`，服务端不猜测事项；
  - 同机关新发布的另一事项文件不得淘汰本事项的现行文件（避免“最新交通政策挤掉现行公积金政策”）；
- **最新排序必须从事件重建的窗口计算**：候选先按 `documentScope` + `IN_FORCE(asOf)` 取交集，再对每个候选按生命周期事件重放得到窗口，取**包含 `asOf` 的窗口起点**倒序；`current_window_from_ms` 只是物化缓存，只能用于候选粗筛（例如 `last_in_force_ms < asOf` 可直接排除），**不得直接决定最终“最新”**，也不得用于显式历史 `asOf/knownAsOf` 的排序；
- **历史查询不得用当前窗口派生列预筛**：`first/last/current_window_*` 是按“当前全部事件”算的，后到的 `CORRECT` 可能把历史窗口改早或改晚，用它预筛会误排“旧认知下有效”的文档。`knownAsOf != null` 时必须按 `recordedAt <= knownAsOf` 的事件重放选候选；如要预筛，只能用覆盖**全部事件值**的包络（对所有 append-only 事件取 min(start)/max(end)，含被更正前的原值），且 `validityUnknown=true` 文档一律放行。
- 反例验收：D1 已知窗口 `[2020-01-01, 2021-01-01)` 与 `[2024-01-01, open)`，D2 为 `[2023-01-01, open)`；跨入 2024 后没有任何新写入，缓存可能仍指向 D1 的旧窗口；`asOf=2024-06-01` 的正确结果应命中 D1 的 2024 窗口，D1 为最新；
- 同一事项存在多份现行文件且结论不一致：
  - 保留双方断言/文档；
  - 边 `status=CONFLICT`；
  - 生成 `DOCUMENT_CONFLICT` 审核项；
  - 默认查询不把冲突结论当确定事实；较早但仍现行、且被“最新”淘汰出主结果的同范围文件，以 `relatedInForceDocumentIds` 附带返回用于冲突提示；
- 可选本体 `conflictPolicy`（默认 `NONE`，仅审核）：
  - `PREFER_LATER`：较晚生效者优先展示（仅排序提示，不删除旧断言）；
- `PREFER_SPECIFIC` / `PREFER_HIERARCHY` **不在首发**：它们需要宿主提供可验收的具体性/层级评分输入，没有该输入时服务端不猜测；出现真实需求再以显式 `conflictPolicyInput` 扩展；
- 任何策略都不做自动法律裁决；审核动作记录操作者/理由/时间。

#### 5.7.10 查询语义

- “某法规/政策现在有效吗” → 查 `DocumentValidity.inForceAt(asOf)`，不看事实断言；
- “2022 年这项政策适用吗” → 查 `DOCUMENT_*` 断言 + 文档窗口；
- “某事实成立吗” → 查断言有效时间；文档是否废止不改变 `ASSERTION_ONLY` 事实；
- `TemporalQuerySpec.documentStatusFilter` 按查询时间形态判定，不看编辑当前状态：
  - **时间点（`asOf` 非空）**：`IN_FORCE` 要求 `inForceAt(asOf)=true`；`REPEALED` 要求 `inForceAt(asOf)=false` 且已有 `REPEAL`/`SUPERSEDE` 事件在 asOf 当日或之前生效；`ANY` 不限；
  - **时间区间（`from/to` 非空，半开 `[from,to)`）**：`IN_FORCE` 要求至少一个 `inForceWindows` 窗口与查询区间相交；`REPEALED` 要求查询区间内存在生效的 `REPEAL`/`SUPERSEDE` 事件（“这段时间内被废止/替代”），而不是“今天已废止”；`ANY` 不限；
  - `asOf` 与 `from/to` 互斥，同时出现时校验失败，不做隐式优先级；
  - 条款级窗口优先于文档窗口，未被条款覆盖的条文回退到文档窗口；
- “最新政策”不是 `asOf` 查询，而是 `documentSelection=LATEST_IN_FORCE`：**先**用 `documentScope`（`documentFamilyId` / `topicKey`，见 §8.5.1）把候选限到相关事项，**再**在该范围内按事件重建的、包含 `asOf` 的生效窗口起点倒序取最新；不做法律效力/层级判断；
- “2023 到 2025 这三年公积金提取有什么变化”不做服务端变更分析：宿主智能体分别发起 2023/2024/2025 三次年度查询（各自 `[YYYY-01-01, YYYY+1-01-01)`），再自行比较结果；服务端只保证单次年度查询的窗口与生命周期正确，详见 §8.5.2；
- `ASSERTION_ONLY` 谓词不受 `documentStatusFilter` 影响；
- 结果必须同时给出：事实有效时间、来源文档、查询形态（asOf/区间）、文档状态、生效/废止日期、依据事件；Prompt 明确区分“文档现行”与“事实成立”（见 §8.8）。

#### 5.7.11 明确不做（文档时效）

- 不做法条竞合、效力等级、特别法优于一般法、溯及力等法律推理；
- 不自动抓取/同步外部法规库；
- 不做全文/条款 diff，也不提供跨期变化分析/净差异/变更归因引擎；跨年比较由宿主智能体逐年查询后自行完成；
- 不因废止/替代删除文档、chunk、断言或本体版本；
- 不用定时任务计算/清理过期文档；`inForceAt(t)` 是纯函数；
- 不把 `status` 字段当作现行性真相源（以窗口+事件为准）。

### 5.8 明确不做

- 不把 `validFrom/validTo` 拼进边 ID；
- 不为每个断言建图边；
- 不只做旁路事实表而图边无时间；
- 不把未知时间当“现在”；
- 不把发布时间/入库时间当有效时间；
- 不把文档有效期当事实有效期；
- 不把“文档已废止”等同于“文档陈述的事实从未成立”；
- 不对文档/断言做定时过期清理；
- 不在时间过滤后结果不足时放宽过滤；
- 不对本体版本做 TTL/prune。

---

## 6. 抽取与校验

### 6.1 单管线流程

```text
parse (+ document validity) → contract load → sanitize raw → bind attributes
      → resolve validitySource (DOCUMENT_* only) → validate structure/roles/time/evidence
      → build Assertion (+ documentValiditySnapshot) → admission (idempotency/cardinality/supersede)
      → persist + outbox
```

顺序不可交换：

1. `sanitizeRaw` 保留全部原始键值对（含 trim/identity 撞键）；
2. 属性绑定在**记录构造前**完成；
3. 类型/角色/方向/基数/时间/证据校验在构造前或构造时；文档时效继承（首发 `DOCUMENT_ONLY`）在断言构造前完成；
4. 断言构造不可变；文档时效快照随断言一起写入；
5. 写入与 outbox 同事务；
6. 投影异步/幂等。

### 6.2 `ExtractedAssertion`

```json
{
  "relationType": "works_for",
  "participants": [
    {"role": "SUBJECT", "entityName": "张三", "entityType": "Person"},
    {"role": "OBJECT", "entityName": "某公司", "entityType": "Organization"}
  ],
  "temporal": {
    "kind": "STATE",
    "from": "2020-01-01",
    "to": null,
    "precision": "DAY",
    "expression": "2020 年入职，目前在职",
    "referenceTime": "2024-01-10"
  },
  "attributes": {"position": "工程师"},
  "description": "张三在某公司担任工程师",
  "evidence": [
    {"chunkId": "chunk-1", "quote": "张三 2020 年入职某公司，目前在职", "start": 120, "end": 145}
  ],
  "confidence": 0.92
}
```

- `participants` 是权威结构；二元关系可用 `sourceEntityName/targetEntityName` 便捷字段，适配器转 participants；身份角色（`SUBJECT`/`OBJECT`）必须单值，辅助角色可多值。
- `temporal` 可空；空表示 `timeUnknown=true`；**但 `TIMELESS` 谓词的空表示“有效时间不适用”，不是未知**：落库为 `timeKind=TIMELESS, timeUnknown=false, validFrom/validTo=null`，仍走断言版本与事务时间。是否允许由本体 temporalProfile 决定。
- `evidence` 在 STRICT 下必填；PREFER/OPEN 可诊断后接受。
- `confidence` 由模型给出，校验器只做范围检查，不用它替代证据。
- 文档时效不由 LLM 直接给最终值：模型可输出文号/生效表达，由 Java 解析并校验；`DOCUMENT_*` 谓词的最终时间以文档/条款窗口为准。

### 6.3 旧 `ExtractedRelation` 兼容

- 保留 `ExtractedRelation.java:9` 的 6 字段 record 与旧构造器；
- 新增适配器：
  - 默认角色 SUBJECT/OBJECT；
  - `relationType` 从 keywords 解析；解析失败按 mode 处理；
  - `timeUnknown=true`；
  - `validitySource=ASSERTION_ONLY`（旧关系不继承文档时效）；
  - `contractHash="legacy"`；
  - 证据为空则按 mode 诊断。
- 旧抽取器/第三方扩展不强制迁移；新能力只在新契约路径启用。

### 6.4 关系类型解析

| 模式 | 解析规则 | 失败行为 |
|---|---|---|
| STRICT | 必须恰好命中一个声明的关系类型；方向/角色/domain-range 全部满足 | 拒绝该关系，诊断 `RELATION_TYPE_AMBIGUOUS` / `DIRECTION_VIOLATION` |
| PREFER | 优先命中一个；多个命中取排序第一并标记；无命中用 keyword identity 作为临时谓词 | 保留，诊断；边 `unmatched=true` |
| OPEN | 不做本体约束；用 keyword identity 或 `related_to` | 保留，诊断 |

- 抽取 Prompt 要求模型直接输出 `relationType`（枚举），不要只给 keywords；
- keywords 仍保留用于召回/展示/兼容；
- 同一关系多个关键词命中多个类型时，不得静默合并为一条边；按上述策略处理。

### 6.5 时间归一化

1. LLM 只负责输出时间表达 + 归一化候选 + 精度；**不信任 LLM 直接给的 epoch**。
2. Java `TemporalNormalizer`：
   - 解析 ISO/中文日期/相对表达；
   - 锚定文档 `referenceTime`；
   - 输出 `validFrom/validTo/timeKind/precision/timeZone/timeUnknown`；
   - 解析失败 → `timeUnknown=true` + 原文 + 诊断；
   - 不做“猜测性补全”（如只写“去年”但无参考时间 → 未知）。
3. 相对时间规则：
   - “去年/今年/上个月” → 文档 referenceTime 或查询 anchor；
   - “目前/现在” → 抽取时用文档 referenceTime，查询时用查询时间；
   - “2020 年入职，2023 年离职” → STATE，`[2020-01-01, 2024-01-01)`（按精度）；
   - “2020 年 5 月” → MONTH 精度；
   - “2024 年底离职” → YEAR 精度，exclusive end = `2025-01-01`（**不是** `2024-12-31`；按 §4.2.5 精度桶归一化）；
   - “未来将加入” → PLAN，validFrom 未来。
4. 区间校验：from < to；EVENT 按精度桶表达（DAY 桶为 `[d, d+1)`、YEAR 桶为 `[y-01-01, y+1-01-01)`），**不使用闭区间**；精度与区间一致性检查。
5. 证据不足的时间表达不进入当前事实；只作为 `timeUnknown` 或候选。
6. 文档时效继承（仅 `DOCUMENT_*`）：
   - `DOCUMENT_ONLY`：取来源文档/条款的有效期；文本时间不一致 → 诊断 `TEXT_TIME_IGNORED_BY_DOCUMENT_SCOPE`，文本时间仍保存在 `textValidFrom/textValidTo`；
   - `DOCUMENT_FALLBACK` / `DOCUMENT_CLIPPED`：首发未实现，写入时返回 `UNSUPPORTED_VALIDITY_SOURCE`（见 §5.7.5）；不静默降级为 `DOCUMENT_ONLY`；
   - 继承时保存 `documentValiditySnapshot` 与 `documentLifecycleEventId`；后续修订/废止不改写该断言；
   - `ASSERTION_ONLY` 完全不读取文档有效期。
7. 文档有效期缺失 → `validityUnknown` + 原文 + 审核项；不得用发布日期、入库时间或“文件看起来旧”推断。
8. 所有时间归一化以请求级 `queryStartedAt`（查询）或提取上下文 `referenceTime`（抽取）为唯一锚点；同一请求内不得多次取 `now`。

### 6.6 证据要求

- 每条断言至少一条证据：`chunkId + quote + start/end`；
- `quote` 必须能在 chunk 原文中定位；定位失败 → `EVIDENCE_SPAN_INVALID`；
- STRICT：缺失/无效证据拒绝该断言；
- PREFER：保留断言，诊断，边标记 `evidenceWeak=true`；
- OPEN：保留，诊断；
- 证据不复制整篇文档，只存必要片段 + 偏移；权限跟 chunk 一致；
- RDF 导出时证据用 PROV-O 关联，不默认导出敏感原文（可配置）。

### 6.7 属性绑定与约束

沿用 Phase 2 的 `OntologyAttributeBinder`：
- `OntologyAttributeBinder.java:42`、`:87`、`:135`

新增：

- 实体/关系属性都从继承闭包后的 schema 取声明；
- coerce 后执行 required/min/max/unique/enum/regex/range/default；
- 关系属性按断言维度绑定；
- 诊断不抛异常、不丢 owner；
- 属性冲突：
  - 同一断言内重复 identity、值不同 → `ATTRIBUTE_DUPLICATE_KEY`；
  - 多断言合并到边时 → `attributeConflicts`，不覆盖来源；
- `AttributeValues.merge` 当前“后者覆盖”只保留给非时间、非冲突的展示合并；断言层必须保留来源值：
  - `AttributeValues.java:203`。

### 6.8 STRICT / PREFER / OPEN 行为矩阵

| 问题 | STRICT | PREFER | OPEN |
|---|---|---|---|
| 未知实体类型 | 拒绝实体 | 保留 + 诊断 | 保留 |
| 抽象类型实例 | 拒绝 | 保留 + 诊断 | 保留 |
| 关系类型无法唯一解析 | 拒绝关系 | 保留 + 临时谓词/诊断 | 保留 |
| 方向/角色/domain-range 不符 | 拒绝关系 | 保留 + 诊断 | 保留 |
| 必填属性缺失 | 拒绝记录 | 保留 + 诊断 | 保留 |
| 属性约束不符 | 拒绝该属性键 | 保留记录 + 丢键 + 诊断 | 保留 + 诊断 |
| 时间必填但缺失 | 拒绝 | 保留 + `timeUnknown` + 诊断 | 保留 |
| `DOCUMENT_*` 文档有效期缺失 | 拒绝该断言 | 保留 + `validityUnknown` + 诊断 | 保留 |
| `DOCUMENT_*` 来源文档当前已废止（入库时） | 照常入库 | 照常入库 | 照常入库 |
| 文本时间与文档作用域冲突 | 保留 + 诊断（不采用文本时间） | 保留 + 诊断/审核 | 保留 |
| 证据缺失 | 拒绝 | 保留 + 诊断 | 保留 |
| 基数冲突（同一 `keyRoles` 作用域出现不同 `factGroupId` 且违反 ONE） | 拒绝新事实 | 保留 + CONFLICT + 审核 | 保留 + 审核 |

> 准入规则集中在下表，各章只引用、不另立规则（对应评审 S8）。来源文档“当前已废止”只影响**查询时**的可见性（由 `DocumentStatusFilter` 判定），不影响历史事实入库。

| 准入维度 | 判定依据 | STRICT | PREFER / OPEN | 备注 |
|---|---|---|---|---|
| 重复 vs 更正 | `idempotencyKey` 含来源版本/内容指纹（§7.2） | 命中即跳过 | 同左 | 显式修订走 `CORRECT`/新版本，不算重复 |
| 基数 | 按 `factGroupId` 计不同事实，**不按断言行/证据条数** | 超限即拒绝 | 保留 + CONFLICT + 审核 | 同事实多来源佐证不触发冲突；并发见 §7.3 锁 |
| 有效时间未知 | `timeUnknown=true` | 按该关系 `required` 判定 | 保留 + 审核 | 未知不参与“当前有效”判定 |
| 抽象类型/未知类型 | 本体契约 | 拒绝 | 保留 + 诊断 | 同 §6.8 上表 |
| 文档有效期缺失 | 基线事件无 `effectiveAt` | 拒绝该 `DOCUMENT_*` 断言 | 保留 + `validityUnknown` | 不影响 `ASSERTION_ONLY` |

> “丢键不丢 owner”仍是默认；STRICT 的 required/证据/角色失败才拒绝整个记录。策略在抽取契约中显式声明，UI 可预览。

### 6.9 Prompt 规则

Prompt 必须包含：

1. 局部本体：实体类型、父类型、关系类型、角色、方向、domain/range、基数、时间画像；
2. 输出 JSON Schema 的严格形状；
3. 时间规则：必须输出表达与精度；不确定用 unknown；不得把文档发布时间当事实有效时间；
4. 证据规则：每条断言引用原文片段；
5. 历史规则：**不要调和历史冲突**；当前/历史/计划分别输出；
6. n 元规则：参与者必须带角色；二元关系用 SUBJECT/OBJECT；
7. 关系类型必须从允许枚举中选择；无法选择时输出 unknown/空，不要臆造；
8. 禁止把旧描述中的过期事实复制到新断言；
9. 文档元数据：输出文档类型、文号、发布机关、发布/生效/废止原文表达；不得把发布日期当生效日期，不得编造缺失日期；
10. `DOCUMENT_*` 谓词：模型只输出文档/条款引用与时间表达，继承/窗口由 Java 决定（首发仅 `ASSERTION_ONLY`/`DOCUMENT_ONLY`，`DOCUMENT_CLIPPED` 未实现）；文档已废止或有效期未知必须显式输出，不得当作现行。

`DescriptionSummarizer` 同步改造：
- 只接收当前有效断言；
- 历史描述单独存放/渲染；
- 不再要求“调和历史差异”；
- 冲突当前断言 → 标记冲突，不自动合并。
- 现状证据：`DescriptionSummarizer.java:55`。

---

## 7. 写入、投影与治理

### 7.1 入库序列

1. 解析文档 → chunk + `referenceTime` + `DocumentValidity`（类型/发布/生效/废止/修订）+ 条款级时效；
2. 加载本体版本 + 生成/缓存抽取契约；
3. LLM 抽取 → `ExtractedEntity` + `ExtractedAssertion`（或旧 `ExtractedRelation`）；
4. sanitize → 属性绑定/coerce → 结构/角色/方向/时间/证据校验；
5. 应用 `validitySource`（`DOCUMENT_ONLY` 取文档/条款窗口；`ASSERTION_ONLY` 不读文档）→ 保存文档时效快照；构造断言，计算 `idempotencyKey`；
6. **事务作用域**（`TemporalWriteTransaction`，见 §9.1）内，三个 store 共用同一连接/事务：
   - upsert `document_validity`，追加 `document_lifecycle_event`（`sequence` 在事务内分配）；
   - 由事件 reducer 求出受影响的 `factId`，追加断言版本并写 `assertion_supersede_link`；
   - 插入 participants/evidence；
   - 按 `factGroupId` 做基数/时间冲突检测（§7.3），必要时标记冲突；
   - 插入 `relation_projection_outbox`（文档事件在同一事务内**展开成边任务**，一行一个 `edgeId`；不为文档事件单列一种无 payload 的事件类型）；
   - 更新文档/切片归属；
7. 事务提交；
8. 投影器消费 outbox（带租约，见 §7.4）：
   - upsert/delete 图边；
   - 更新边/断言向量索引；
   - 更新投影状态；
9. 快照/导出按需生成。

> 事务范围固定为“单 workspace 单次写入”。跨 workspace 写入必须拆成多个事务，不做分布式事务；投影依赖 outbox 最终一致。

### 7.2 幂等键

```text
idempotencyKey = sha256(
  workspaceId | ontologyVersion | contractHash |
  relationType | sorted(role:ordinal:entityId) |
  normalizedValidFrom | normalizedValidTo | timeKind |
  sourceDocumentId | sourceRevisionId | sourceChunkId | evidenceSpan |
  normalizedFactFingerprint       // 属性值 + 规范化描述 + 参与者
  documentValidityFingerprint     // 仅 DOCUMENT_*；ASSERTION_ONLY 为空
)

normalizedFactFingerprint = sha256(
  sorted(normalizedAttributeKey:value) | normalizeText(description)
)

documentValidityFingerprint = sha256(
  documentId | sorted(inForceWindows) | validityUnknown | latestDocumentLifecycleEventId
)
```

- 重复入库（重试、断点续跑、重复文档）→ 返回已有断言，不重复加权、不重复建边；
- 内容相同但来源不同 → 不同幂等键，允许多条证据；基数按 `factGroupId` 计，不因此判冲突；
- 同一来源、同一跨度但**属性或描述值不同** → `normalizedFactFingerprint` 变化 → 视为显式修订：生成新版本 + `supersedesAssertionIds`/`CORRECT` 事件，不当作重复丢弃；
- 来源文档有版本号/修订号时写入 `sourceRevisionId`；无版本号时以 `documentFingerprint`（解析后的规范化正文哈希）代替，二者都无则显式记录 `sourceRevisionId=null` 并在诊断中标注；
- 同一来源但时间更正 → 新断言（不同 valid/time/evidence），走 supersede；
- 文档时效变化（`DOCUMENT_*`）→ 指纹变化 → 新断言版本，不覆盖旧断言；
- `ASSERTION_ONLY` 的指纹为空，文档修订不产生重复断言；
- 幂等键唯一索引兜底：`UNIQUE(workspace_id, idempotency_key)`。

### 7.3 基数/时间准入

- **基数按逻辑事实（`factGroupId`）计**，不按断言行、证据条数或来源文档数计：同一事实两个来源 → 仍是一个事实，不触发 ONE 冲突；
- 比较对象是同一 `workspace`、同一谓词、同一 `keyRoles` 赋值下的**不同 `factGroupId`**；
- 时间判定按本体 `perTimePoint`：
  - `perTimePoint=true`：仅当新事实与既有事实在 `[from,to)` 上相交（EVENT 用精度桶，见 §5.3）才构成冲突；
  - `perTimePoint=false`：在整个历史范围内最多一个事实（例如“出生日期”“身份证号”）；不看时间重叠，出现第二个不同 `factGroupId` 即冲突；`timeUnknown` 同样参与冲突判定；
- `timeUnknown=true` 参与冲突判定且默认标记冲突/审核，不静默通过；
- 基数 ONE + 冲突，按抽取策略（§6.8）：
  - `STRICT`：拒绝新事实（`CARDINALITY_CONFLICT`），不写入；
  - `PREFER`/`OPEN`（抽取默认）：标记 `CONFLICT`，双方保留，不自动 supersede；
  - 显式治理：允许 supersede/reject；
- **不按 `validitySource` 隔离冲突检查**：`DOCUMENT_ONLY` 与 `ASSERTION_ONLY` 表达同一函数依赖时同样受 ONE 约束；比较用各自最终生效窗口（`DOCUMENT_*` 用文档/条款窗口；首发无裁剪语义）；
- 基数 MANY：不阻止；一个角色有多个参与者时必须是**多行参与者**（`role` 相同、`ordinal` 不同），不允许用 `Map<String,String>` 把多值压成单值；
- **并发准入**：`perTimePoint`/ONE 检查不能只靠“先查后写”。写路径必须：
  1. **先加锁，再在锁内取当前身份视图**：事务开始后先对 workspace 的 `alias_version` 行加共享锁（该行随 workspace 初始化创建；缺失时补建后重试一次；正常路径不做 upsert，避免 MySQL 排他锁把无关写入串行化），然后在**同一事务内做锁定当前读**（MySQL `SELECT ... FOR SHARE`/`FOR UPDATE` 读最新已提交版本；PostgreSQL 同等），按该视图把 `keyRoles` 引用的实体解析为规范 ID 并计算 `factGroupId`，再按规范锁键 `(workspace_id, relationType, sha256(sorted(rule.keyRoles[i]:canonicalEntityId)))` 锁 `assertion_cardinality_guard` 行，并在**取得守卫锁之后用当前读重新执行基数检查**。不得用请求入口的 `queryStartedAt` 或加锁前建立的快照作为准入视图：`A→B` 提交后，按旧快照解析的 `A` 与按新快照解析的 `B` 会锁到不同守卫行而绕过同一约束；锁后仍读旧快照则看不到等待期间已提交的事实。锁键只含该规则的 `keyRoles` 规范值，不得用完整 `factId` 身份角色（含 `OBJECT`）或原始 ID 代替：否则 `keyRoles={SUBJECT}` 时不同对象并发插入、或 `A→B` 合并前分别写 `A`/`B`，都会锁到不同守卫行而绕过串行化；多条规则时按规则分别加锁；
  2. 若后端无法提供“锁后当前读”（例如 `REPEATABLE READ` 下的快照读），必须以 `SERIALIZABLE` 执行并允许重试；**不得假设复用现有事务入口就自动获得该隔离保证**（`MySqlRelationalStorageAdapter.java:317` 只关闭自动提交，不改变可重复读快照语义）；
  - 两个并发首次插入只有一个能提交，另一个得到 `CARDINALITY_CONFLICT` 后按 PREFER/OPEN 转 `CONFLICT`；
- **alias 变更的原子边界**：合并/撤销在单事务内写 alias 历史、递增 `alias_version`、重算受影响 `factGroupId` 分组并写 outbox；准入事务先持有共享锁，alias 变更等待其提交，因此准入的当前读、规范锁键、分组与基数检查使用**同一提交版本**，不出现跨快照漏判。
- 跨 workspace 不比较。

### 7.4 Outbox 与投影一致性

- 断言与 outbox 同事务写入；图/向量写入不在业务事务内。
- outbox 字段：`workspaceId/eventId/edgeId/assertionId/factId/eventType/eventKey/payloadVersion/sourceWatermark/projectionVersion/attempts/nextAttemptAt/lastError/leaseOwner/leaseUntil/leaseGeneration/deadLetter/processedAt`。
- `edgeId` 必填（每条边一个任务）；`assertionId` 可空（全量 rebuild 等边级任务）；`eventKey` 唯一，用于幂等插入。
- 文档时效事件**在业务事务内展开**：reducer 求出受影响的 `factId` → 受影响 `edgeId` → 逐边写 outbox 任务。不存在“只带 documentId/eventId、没有边载荷”的事件行；文档事件本身只留在 `document_lifecycle_event`。
- **认领与租约**：消费方用 `UPDATE ... SET lease_owner=?, lease_until=?, lease_generation=lease_generation+1 WHERE processed_at IS NULL AND dead_letter=0 AND (next_attempt_at IS NULL OR next_attempt_at <= now()) AND (lease_until IS NULL OR lease_until < now())` 原子认领，并在同一语句/返回行中取回新的 `lease_generation`。崩溃后租约过期可被重新认领；`attempts` 超限进入死信（`dead_letter=1`）并告警，不无限重试。认领条件缺少 `next_attempt_at/dead_letter` 会绕过退避并复活死信。
- **认领凭证的作用域**：
  - `lease_generation`：**按 outbox 事件行**递增，只用于认领/状态更新的本地条件写（`markProcessed/markFailed/releaseLease` 以 `event_id + lease_owner + lease_generation` 匹配，0 行即 `LEASE_LOST`）；不同事件之间不可比较，**禁止**作为边级 fencing token。E1 重试到 generation=3 不影响 E2 的合法写入；
  - 跨事件的正确性只由远端 `(source_watermark, projection_version)` 条件写承担（见下）；不再维护 workspace 级计数器。
- **远端写入契约（可执行的部分）**：
  - 每条边/向量的写入携带 `(source_watermark, projection_version)`，**条件写入仅当库中值严格更旧或不存在**才接受；删除写**墓碑并保留同一版本键**，否则删除后旧 upsert 会复活边；
  - 由此提供的是**单调最后写入者胜（monotonic last-writer-wins）**：任何旧版本都不能覆盖新版本；失锁写者可能在新写者落库之前短暂写入（查询不读边作答，见 §5.4），但新写者落库后必然覆盖。**不得承诺“接管后所有在途旧写都被远端拒绝”**——仅靠版本条件无法撤回已发出的请求；
  - 版本分配：在该 `edgeId` 的守卫行上原子分配 `projection_version = max(stored, outbox.projection_version)+1`，分配 SQL 条件于 `lease_generation` 匹配；失锁后不得再分配或提交版本；
- **远端能力分级**（写入能力矩阵，禁止笼统承诺）：
  - A 级（条件写 + 墓碑）：满足上述单调契约，接管后旧写不能覆盖新写；故障验收按“旧写先落、新写后落”与“旧写后落”两种交错验证最终一致；
  - B 级（条件写、无墓碑）：只能用于**不会发生删除**的谓词；一旦某 `edgeId` 需要删除，按 C 级处理（关闭该投影读取并静默重建，重建后不得自动恢复读取），或后端升级为 A。不得用“删除后复查不存在”冒充墓碑——晚到的旧 upsert 仍可复活边；
  - C 级（无任何条件写）：只能单写者运行；advisory lock 内校验 token → 写图 → 记版本。任一次失锁即把该 `edgeId` 标 `projection_dirty` 并**关闭该投影的读取**。恢复屏障必须同时证明：**①所有旧执行者已不可能再提交写入**（仅“暂停消费者”或“等待最大在途时长”不够：尚未发出的旧请求仍可能迟到）；**②已提交请求已完成或被可靠终止**。可接受的做法是**进程级隔离 + 远端排空证明**：停止旧执行者进程并确认其退出（证明①）→ 通过远端侧可验证手段确认已接受的请求均已执行完毕或被终止（例如终止该投影使用的远端会话并确认无活跃操作，或等待超过远端最大执行时限后查询远端在途队列为空；**客户端超时或进程退出本身不算**，证明②）→ 以新进程重启 → rebuild → 校验版本/边数 → 再开放读取。无法同时证明①②时，该投影保持绕过（永久读断言层），不做自动恢复。本约束只影响派生投影，与本体/断言/文档历史永久保留无关；
  - 向量存储同理：优先 `saveIfNewer(versionKey=(source_watermark, projection_version))`；现有 `VectorStore` 只有 `saveAll`，未实现条件写的后端标记 `VECTOR_FENCING_UNSUPPORTED`，向量召回标 `recallGuarantee=NONE`，或降级为 C 级静默重建；
  - 故障验收必须覆盖：①token 校验通过后消费者暂停、接管者完成写入、旧消费者再写；②外部请求在途时失锁；③删除后旧 upsert 晚到；④C 级 rebuild 期间旧请求延迟落地。
- 失败重试 + 指数退避 + 最大尝试；进入死信后告警；
- 支持全量 rebuild/repair（按 workspace/时间范围），rebuild 不删除断言，只重建边。
- 跨存储：
  - 断言库与图库可能不同；outbox 是唯一跨库一致性机制；
  - 图写入成功、向量失败 → 重试；不重复建边；
  - 向量写入成功、图失败 → 重试；查询以图/断言为准，向量可重建。
- 无关系型元数据库的图后端：
  - 提供 `RelationAssertionStore` SPI 的图实现，或明确声明 temporal 能力不支持；
  - 不支持时查询返回明确错误，不静默降级为无时间边。
- **重启恢复**：服务启动时不做全量重放；只扫描 `processed_at IS NULL` 的未过期/过期租约任务继续消费；全量一致性由 `rebuild` 命令显式触发。

### 7.5 边 upsert / delete

- 投影输入：该 `edgeId` 的**全部事务可见断言**（含尚未开始/已自然到期的版本）；
- 边是**稳定引用**：只存 `edgeId`、端点、谓词、`assertionIds`、`factIds`、`ontologyVersion`、`status`；完整 `validityWindows` 保留用于**候选剪枝与展示**；
- 边上最多保留**最近投影缓存**（属性/描述/主窗口，见 §5.4），一律标记为非权威；查询按命中断言重算，**最新排序值不落边**；不同时间点查询可得到不同属性快照，不会把不同时期的值合并；
- 删除边仅当该 `edgeId` 下**没有任何事务活跃断言**（全部被撤回/被删除）；自然到期、未来生效、暂停都不删除边；
- 文档状态变化（`DOCUMENT_*`）先由事件 reducer 生成新断言版本，再由 outbox 重投影受影响 `edgeId`；边本身不存文档状态（查询时从文档时效层读取），`ASSERTION_ONLY` 边不重投影；
- 边向量：`embeddingText` 只包含时间无关部分（谓词 + 端点 + 稳定描述）；时间信息放元数据，不因窗口变化反复重建向量；描述确实是时间相关时按 `descriptionFrom/descriptionTo` 分版本存储并参与检索过滤；
- `(sourceWatermark, projectionVersion)` 单调递增；并发投影按该字典序比较，删除写墓碑并保留版本键；
- 修复命令：`rebuildEdges(workspace, predicate?, timeRange?)`，幂等。

### 7.6 合并、删除、撤回

#### 实体合并

- 先预览：受影响断言/边、属性冲突、类型兼容、约束预检；
- **不原地改写历史参与者**：合并写入不可变的 `entity_alias_map(workspace_id, from_entity_id, to_entity_id, effective_from, recorded_at, revoked_at, audit_id)` 行，历史断言保持原 `participants.entityId` 与幂等键不变；
- 查询/投影按 alias map 解析身份：`knownAsOf` 早于合并记录或早于撤销记录时按当时有效的映射解析，保证历史可复现；
- **撤销 = 终止该条映射的适用性**：写 `revoked_at`（事务时间）+ 操作者/理由，不追加反向映射、不硬删；映射在 `knownAsOf` 的适用性为 `recorded_at <= k AND (revoked_at IS NULL OR revoked_at > k)`；
- **禁止环**：写入前做可达性检查，`to` 可达 `from` 时拒绝（`ALIAS_CYCLE`）；读取时若遇到环（脏数据）直接报错，不做“取最新方向”的任意解析；
- **先反查再遍历**：`TemporalGraphView` 展开实体前，先按 `knownAsOf` 反查所有可解析到该规范 ID 的原始 ID 集合，再以原始 ID 集合做历史邻接/逐跳查找，最后统一规范化输出；不能只在返回结果上改名；
- 新写入**保留原始实体 ID**（与来源原文一致），投影/查询再按 alias map 解析规范 ID；不得只存规范 ID，否则撤销后无法判断该断言原本属于哪个实体；
- **合并后的事实身份（按快照计算，不存第二套身份）**：`factId` 仍按原始 ID 计算、不可变；查询、投影与基数在同一 alias 快照下把身份角色解析为规范实体 ID，再确定性计算 `factGroupId`。查询去重与基数 ONE 按 **`factGroupId`** 计 distinct，不按源 `factId`；每条 hit 仍保留自己的 `factId`、原始参与者与证据。连续合并（`A→B→C`）与部分撤销（撤销 `B→C` 后 `A` 仍解析到 `B`）都由快照的传递解析自然得到，不需要逐条维护映射，也不会“一概回退到源 `factId`”；历史分组按当时的 alias 快照重算，不额外保存第二套分组记录；
- 需要“合并后重新归属”的边，按 alias map 生成新的投影边 ID（`rel-md5(workspace, canonicalSrc, predicate, canonicalTgt)`），旧边保留墓碑，不删除历史断言；撤销后重新投影回原始端点；
- 写审计 + outbox；审核通过才执行；自动路径仅限保守条件（§4.10）。

#### 文档时效生命周期

- 发布/修订/废止/替代/暂停/恢复/更正都是**追加事件**；文档行上的窗口是派生缓存，随事件确定性重算，不覆盖事件历史；
- 事件影响 `DOCUMENT_*` 断言：生成新版本、关闭旧版本、写 outbox 重投影；`ASSERTION_ONLY` 不受影响；
- 文档 `REPEALED`/`SUPERSEDED` 不删除文档、chunk、断言、证据；
- 事件重放按 `(workspace_id, document_id, sequence)` 与 `eventKey` 双幂等；同一事件重复导入不重复生成断言版本；
- 文档时效变化导致派生窗口为空（例如暂停期跨越整个有效时段）→ 审核，不静默丢断言；首发未实现 `DOCUMENT_CLIPPED`，因此不涉及“裁剪后为空”的自动拆分；
- 生命周期事件与断言版本都可从 `knownAsOf` 复现；
- 与“文档删除”区分：删除是来源撤回（证据消失），废止是法律状态变化（证据仍在）。

#### 文档删除

- 默认：撤回该文档来源的断言（`status=RETRACTED`，reason=DOCUMENT_DELETED），保留审计；
- 投影器更新/删除边；
- 向量索引删除对应条目；
- 如宿主执行隐私硬删除：单独 admin 流程 + 审计 + 备份策略；不影响本体版本历史；
- 不因删除文档删除本体版本。

#### 关系删除 API

- `deleteByRelation` 当前按端点删除：
  - `LightRag.java:556`
- 目标：
  - 默认按谓词级边撤回断言，不硬删除；
  - 新增按 `relationType`/`assertionId`/时间范围删除；
  - 旧 API 保留兼容，删除该端点对所有谓词的边（明确文档化）；
  - 返回受影响的断言/边数量；
  - 审计 + outbox。

### 7.7 向量与 `embeddingText`

- 边向量：**只含时间无关文本**（`relationType + srcName + tgtName + 本体标签/稳定描述`），不嵌入当前属性/当前描述/时间表达；时间信息只放元数据；
- 断言向量：`normalized fact + evidence quote`（含该版本的时间表达与属性值，用于历史/证据召回）；
- 实体向量：保持现有；
- chunk 向量：保持现有；
- 重新嵌入触发：仅当谓词、端点名称或本体标签变化时重建边向量；时间窗口/属性/描述变化只新增或更新断言向量，不重建边向量；
- 向量元数据：`workspace/relationType/status/timeKind/validFromMs/validToMs/timeUnknown/ontologyVersion/assertionId/edgeId`（不写 `documentStatus`）；
- 嵌入模型版本记录；模型切换需重建索引；
- 不在主表存 VECTOR 列；向量存储独立。

### 7.8 本体版本升级/重新绑定

- 已有断言保持 `ontologyVersion/contractHash` 原值；
- 本体升级改变 `validitySource` 只影响新断言；存量断言保持原时效来源，如需重算走显式迁移任务并生成新版本；
- 不回溯改写历史断言；
- 新抽取使用新契约；
- 查询可过滤 `ontologyVersion`（默认不限）；
- 升级绑定不触发全量重抽取；如需重抽取，作为显式迁移任务，生成新断言并保留旧断言；
- 版本永久保留，pinned version 归宿主。

---

## 8. 查询与检索

### 8.1 `TemporalQuerySpec`

```java
record TemporalQuerySpec(
    Instant asOf,                    // 有效时间点；null = 当前
    Instant knownAsOf,               // 事务时间点；null = queryStartedAt
    Instant from,                    // 有效时间范围起点（含）
    Instant to,                      // 有效时间范围终点（不含）
    Instant anchorTime,              // 相对时间解析锚点；null = queryStartedAt
    String timeZone,                 // 日期/年度边界解释时区；null = KB 时区
    TimeAxis timeAxis,               // VALID / TRANSACTION / BOTH；默认 BOTH
    TimeUnknownPolicy timeUnknownPolicy, // INCLUDE / EXCLUDE / REQUIRE
    boolean includeSuperseded,       // 仅审计输出，不参与事实融合
    boolean includeConflicts,        // 默认 false
    boolean includePlans,            // 默认 false；asOf 在未来时自动 true
    Set<TimeKind> timeKinds,         // 空 = 不限
    DocumentStatusFilter documentStatusFilter, // IN_FORCE / REPEALED / ANY；默认 IN_FORCE
    DocumentSelection documentSelection, // ALL / LATEST_IN_FORCE；默认 ALL
    DocumentSort documentSort,       // RELEVANCE / EFFECTIVE_FROM_DESC / EFFECTIVE_FROM_ASC；默认 RELEVANCE
    DocumentScope documentScope,     // documentFamilyId / topicKey / provisionKeys；可为空
    Set<DocumentType> documentTypes, // 空 = 不限；仅约束文档层
    int documentTopK,                // 0 = 沿用 topK
    boolean includeDocumentLifecycle,// 结果中带生命周期事件；默认 false
    int factTopK,
    int minResultsAfterFilter,
    TemporalFallback fallback,       // NONE / EXPAND_HOPS / CHUNK_ONLY
    CompletenessPolicy completeness  // EXACT_CANDIDATES / APPROXIMATE；默认 APPROXIMATE
)
```

默认值：

- `asOf=null` 表示当前（`queryStartedAt`）；
- `knownAsOf=null` 表示 `queryStartedAt`；**先按事务可见性选版本，再判有效时间**（§5.3）。`knownAsOf` 只改变“看哪些版本”，不隐式改变有效时间：只给 `knownAsOf` 时，有效时间仍按 `asOf=queryStartedAt`；要复现“当时认知下的当时状态”需显式同时给 `asOf=knownAsOf`；
- `anchorTime=null` 表示 `queryStartedAt`；
- `timeZone=null` 表示 KB 时区；年度/日期边界按该时区解释，结果回显到 `timeInterpretation`；
- `timeAxis=BOTH`；只查有效时间时仍按 `knownAsOf ?? queryStartedAt` 选事务可见版本（即当前认知下的历史），**不是**回到“当时认知”；
- `timeUnknownPolicy=INCLUDE`（保持旧行为，不丢无时间数据），未知计数单独返回；
- `includeSuperseded=false`：只是不额外返回审计版本；历史查询也不因后来被 supersede 而返回旧认知版本（统一按 §5.3 算法）；
- `includeConflicts=false`；
- `includePlans=false`；
- `documentStatusFilter=IN_FORCE`：只约束 `DOCUMENT_*` 谓词，`ASSERTION_ONLY` 不受影响；
- `documentSelection=ALL`：不过滤文档版本；`LATEST_IN_FORCE` 只用于文档/政策类问题，且必须搭配 `IN_FORCE` 与 `documentScope`；
- `documentSort=RELEVANCE`；年度/最新政策查询显式设 `EFFECTIVE_FROM_DESC`；
- `documentScope=空`：不做事项范围限定；此时 `LATEST_IN_FORCE` 返回 `SCOPE_REQUIRED`；
- `documentTypes=空`：不限制文档类型；最新政策查询由解析器默认限 `LAW/REGULATION/POLICY`；
- `documentTopK=0`：沿用 `topK`；
- `includeDocumentLifecycle=false`；
- `minResultsAfterFilter=0`（与旧查询一致）；需要下限时由调用方显式设置，不足时按 `fallback` 扩展，但**不放宽时间**；
- `completeness=APPROXIMATE`：允许 topK/ANN 截断并如实标记；`EXACT_CANDIDATES` 要求文档候选集完整（可能更慢）；
- 跨年比较不增加请求字段：宿主对每个年度各发一次请求，服务端不合并多次查询结果。
- `TemporalQuerySpec.none()` = `asOf/from/to/knownAsOf/anchorTime/timeZone/documentScope=null`，`timeAxis=BOTH`，`timeUnknownPolicy=INCLUDE`，所有布尔为 false，`documentStatusFilter=ANY`，`documentSelection=ALL`，`documentSort=RELEVANCE`，`documentTopK=0`，`minResultsAfterFilter=0`，`fallback=NONE`，`completeness=APPROXIMATE`：**关闭全部时间/文档过滤**，等价旧查询。注意 `none()` 与“默认构造”不同：默认构造仍是 `IN_FORCE`。

校验规则：

- `asOf` 与 `from/to` 互斥；同时出现直接报错，不做“优先用 asOf”的隐式行为；
- `documentSelection=LATEST_IN_FORCE` 必须搭配 `documentStatusFilter=IN_FORCE` 且 `documentScope` 非空；首发**拒绝** `LATEST_IN_FORCE + from/to`（`LATEST_IN_FORCE_REQUIRES_AS_OF`），不新增“区间最新”算法；
- **显式参数优先于自然语言解析（按字段组，不按单字段）**：
  1. 入口先记录每个 temporal 字段是否**显式提供**（默认值填充前），并校验显式组合（`asOf` 与 `from/to` 互斥、`LATEST_IN_FORCE` 拒绝区间等）；
  2. 解析器只在**整个组**都未显式提供时补全：点查组 `{asOf}`、区间组 `{from,to}`、选择组 `{documentSelection}`、范围组 `{documentScope,documentTypes}`；任一组内有显式成员 → 整组忽略解析结果（例如显式 `asOf=2024-06-01` + 解析出“2024 年”区间时，保留点查、丢弃区间，不得因逐字段补齐触发互斥校验）；
  3. 默认值在解析之后填充；`documentSelection=ALL` 是默认值，不代表用户显式选择了 ALL，解析器仍可将省略的选择组补为 `LATEST_IN_FORCE`；
  4. 解析结果与显式值冲突时保留显式值，并在 `timeInterpretation`/诊断中标 `parserIgnored`，不得静默改变时间口径；
- `documentTypes/documentSelection/documentSort/documentTopK/documentScope` 只作用于文档层，不改变 `ASSERTION_ONLY` 事实；
- 年度/日期表达精度不足时按 KB 时区补全，并在 `timeInterpretation` 中回显；
- `queryStartedAt` 在请求入口取一次，贯穿解析、选版本、过滤和结果标注；禁止在下游重复取 `now`。

#### 8.1.1 时间语义真值表

对每条断言版本，先做**事务可见性**判定，再做**有效时间/未知策略**判定。记 `k = knownAsOf ?? queryStartedAt`：

| 请求形态 | 事务可见性 | 有效时间判定 | 未知时间 |
|---|---|---|---|
| `none()` / `temporal` 缺省（旧客户端） | 沿用旧查询路径（当前投影/当前认知） | 不做额外有效时间过滤 | 保留 |
| 默认构造（显式 new，非 none） | `recordedAt <= k` 且未被 `supersededAt/retractedAt <= k` 关闭 | `asOf=k` 时必须命中当前有效窗口 | 按 INCLUDE |
| `asOf=t` | `recordedAt <= k`，`supersededAt > k` 或空 | `[validFrom, validTo)` 含 `t`（EVENT 按精度桶） | INCLUDE（默认） |
| `asOf=t, knownAsOf=k0` | `recordedAt <= k0`，且版本未被 `k0` 前更正/撤回 | 同上用 `t` | INCLUDE |
| `from/to` 区间 | 同 `asOf=t` 用 `k` | 与 `[from,to)` 相交 | INCLUDE |
| `knownAsOf` 单独出现 | 按 `k0` 选版本 | 有效时间仍用 `asOf=queryStartedAt`；要查“当时状态”必须显式同时给 `asOf=k0` | INCLUDE |
| `timeAxis=TRANSACTION` | 只按 `k` 过滤，不判有效时间 | 不判 | 保留 |
| `timeAxis=VALID` | 仍按 `k` 选版本（当前认知） | 判有效时间 | 按策略 |
| `timeUnknownPolicy=EXCLUDE` | 同上 | 排除 `timeUnknown=true` | 排除 |
| `timeUnknownPolicy=REQUIRE` | 同上 | 只保留 `timeUnknown=true` | 只保留未知 |
| 永恒关系（TIMELESS） | 同上（仍受事务可见性约束） | 不判有效时间，永不被有效时间过滤 | 固定 `timeUnknown=false`；`INCLUDE`/`EXCLUDE` 均保留（不是未知），`REQUIRE` 不返回（只返回未知） |

- `INCLUDE` 包含未知；`REQUIRE` 只返回未知（用于“缺有效期”审计查询）；`EXCLUDE` 排除未知，三者互斥。
- `includeSuperseded=true` 只把被事务关闭的旧版本加入**审计列表**，不参与事实融合、不参与基数、不进入 Prompt 的当前事实段。

### 8.2 不新增 QueryMode

`QueryMode` 保持：
- `NAIVE/LOCAL/GLOBAL/HYBRID/MIX/BYPASS`
- `QueryMode.java:3`

时间行为：

| 模式 | 无 temporal | 有 temporal |
|---|---|---|
| NAIVE | 仅 chunk | 自动升级到 LOCAL 的实体/断言/边通道（除非 BYPASS）；chunk 仍保留 |
| LOCAL | 实体 → 关联边 → 关系 | 实体 + 边 + 断言 + chunk，全部先时间过滤；**含 OneShot 快捷路径** |
| GLOBAL | 关系召回 + 端点加载（不是社区摘要） | 关系/断言召回按时间过滤；历史不混入当前 |
| HYBRID | 本地+全局 | 四通道 + 时间融合 |
| MIX | HYBRID 与直召 chunk 并行融合 | 四通道 + 时间融合；直召 chunk 同样受文档/时间过滤 |
| BYPASS | 无检索 | 忽略 temporal；直接构造聊天请求，不召回 chunk（文档化） |

> 自动升级只改变召回通道，不改变用户选择的模式语义；结果中回显 `effectiveMode`。

> 文档/政策类问题在 MIX/HYBRID/LOCAL 下都先经过文档层候选筛选；MIX 的差异只是四通道融合，不是“先向量召回再按时间过滤”。

#### 8.2.1 快捷路径与多跳遍历的时间语义

现状有多条绕过通用图检索的快捷路径，必须统一收敛到时间图视图，否则时间条件会在这些路径上失效：

| 位置 | 现状 | 目标 |
|---|---|---|
| `LocalQueryStrategy.java:142` / `:147` | OneShot 与普通邻接两条路径 | OneShot 必须接收 `TemporalQuerySpec`；不支持时**禁用 OneShot** 并回退普通邻接，不得静默返回未过滤结果 |
| `MixQueryStrategy.java:58` / `:65` / `:112` / `:142` | OneShot MIX 与 HYBRID＋直召 chunk 并行 | 两条路径都带时间规格；直召 chunk 至少按 `documentIds`/文档现行性过滤 |
| `OneShotRetrievalStore.java:27` | 接口无时间参数 | 新增时间规格参数；后端不支持返回 `TEMPORAL_UNSUPPORTED` |
| `DefaultPathRetriever.java:37` / `:60` | 逐跳扩展直接 `findRelations` | 逐跳使用 `TemporalGraphView.neighbors(..., spec)`，历史路径从断言层重建 |
| `GraphStore.java:73` / `:95` / `:119` | 邻接/度数无时间参数 | 新增带时间的默认方法；旧实现默认拒绝（返回不支持），不做无时间兜底 |

**`TemporalGraphView`**（§9.1）是唯一时间图入口，覆盖：

- `neighbors(node, direction, predicate?, spec)`：按命中边返回；
- `degree(node, spec)`：按时间过滤后的度数，**不是**静态度数；
- `expand(path, hop, spec)`：逐跳过滤；
- `edgeView(edgeId, spec)`：单边当前/历史视图；
- **别名解析**：所有入口先按 `knownAsOf` 把规范实体 ID 解析成当时适用的原始 ID 集合，再遍历历史邻接，最后统一输出规范 ID；禁止只在结果上改名（见 §7.6）；
- OneShot 适配：内部转成 `TemporalGraphView` 调用。

历史拓扑：当当前边已不存在但历史断言存在时，由断言层重建临时邻接（`assertionIds` → endpoints），只在支持该能力的后端返回；不支持时返回 `HISTORICAL_TOPOLOGY_UNSUPPORTED`，不返回残缺路径。

验收必须包含：

- “两端当前有效、中间边已过期”的两跳路径不得命中；
- “当前不存在、历史存在”的两跳路径在历史查询中命中；
- OneShot 开/关结果的时间过滤一致性。

### 8.3 四通道

| 通道 | 召回对象 | 过滤 | 输出 |
|---|---|---|---|
| 实体 | 实体向量 | workspace/type/ontologyVersion | 候选实体 |
| 边 | 边向量（当前投影） | status/时间窗口/timeKind/timeUnknown/documentScoped/documentIds/文档现行性/ontologyVersion | 候选边 + assertionIds |
| 断言 | 断言向量（含历史） | valid time/transaction time/status/timeUnknown/validitySource/sourceDocumentIds/文档现行性 | 候选断言 + 证据 |
| 切片 | chunk 向量 | documentId(s)/条款窗口/文档时间/文档时效/元数据 | 证据切片 |

- 时间过滤在**打分/排序之前**；
- 文档/政策类查询先由 `document_validity` 选出候选 `documentIds`：点查按 `inForceAt(asOf)`，区间按窗口相交，最新在 `documentScope` 内按 `LATEST_IN_FORCE`；再把 `documentIds` 作为硬过滤下推到切片/断言/边通道；不允许先向量召回再按文档状态丢弃；
- 候选 `documentIds` 必须包含**条款级覆盖**：某文件整体已废止但某条款仍被其他文件延续时，按 `provisionId` 命中，不能只用文档窗口一刀切；
- **chunk 是证据，不是自动有效事实**：同一 chunk 可能混有多个条款、历史叙述与不同时期内容；切片通道命中只能说明“该段文字可作为证据”，不能把整段当作查询时点有效事实。
  - 结果中的 chunk 必须绑定命中断言的 `evidenceSpan`；渲染时以证据跨度为主，扩展的上下文必须标注为“上下文”；
  - 没有命中任何通过时间/文档过滤的断言的 chunk，只能标 `evidenceOnly=true`，不得进入 Prompt 的“当前有效事实”区；
  - 文档级/条款级过滤只保证文档合法，不保证 chunk 内每句话在 `asOf` 有效；
- 过滤条件（统一按 §5.3 顺序：先 `k=knownAsOf??queryStartedAt` 选事务可见版本，再判有效时间）：
  - as-of：`validFrom <= asOf` 且 (`validTo > asOf` 或开放)；EVENT 按精度桶；
  - 范围：区间相交；
  - knownAsOf：先按 `recordedAt <= k` 与 `supersededAt/retractedAt > k` 选版本；
  - 未知策略：INCLUDE/EXCLUDE/REQUIRE（见 §8.1.1）；
  - 状态：当前视图默认排除 SUPERSEDED/RETRACTED/CONFLICT；**历史查询也不返回后来被更正的旧版本**（除非 `includeSuperseded=true` 的审计区）；`includeSuperseded=true` 只额外返回审计版本，不参与融合；冲突按**命中的断言版本与该时点窗口**判定，不因整条边曾冲突就屏蔽其他时点的无冲突事实；
  - 文档现行性：点查按 `inForceAt(asOf)`，区间按窗口相交，最新在 `documentScope` 内按当前生效窗口起点；只约束 `DOCUMENT_*`，`ASSERTION_ONLY` 不参与；
- 每个通道输出过滤前后计数、`unknownExcluded`、`truncated` 原因，写入结果/日志（不泄露原文）。

### 8.4 过滤式 ANN 策略

按后端能力分级：

| 级别 | 能力 | 做法 |
|---|---|---|
| L1 前置过滤 | 向量库支持 EQ/IN 元数据 | 直接带 filter 查询 |
| L2 范围/分区 | 支持数值范围/时间分区 | 按 validFrom/validTo 范围过滤；必要时按时间分片 |
| L3 后置过滤 | 只支持 EQ/IN 或 nprobe 限制 | 过采样 `overFetch`，过滤后不足再扩大；有最大尝试次数 |
| L4 精确回退 | 不支持过滤 | 从断言库/图按时间条件取候选，再做向量/关键词排序；明确标记 |

规则：

- `FilteredVectorStore.MetadataFilter.isEarlyApplicable` 当前只认 EQ/IN：
  - `FilteredVectorStore.java:55`
- 新增范围算子的前置能力检测；后端不支持时走 L3/L4，不静默用字符串比较。
- `MetadataOperator` 已有 `BEFORE/AFTER/GT/GTE/LT/LTE`：
  - `MetadataOperator.java:3`
- 时间字段统一存 epoch millis（数值），避免字符串比较错误；
- 文档现行性通常无法直接下推向量库：先在断言库按 `documentScoped + inForceAt(asOf)` 选出候选 `edgeId`/`assertionId`，再走 L1–L3；不得把已废止文档的向量结果直接返回；
- 文档候选集（尤其 `LATEST_IN_FORCE`）先在 `document_validity` 上算出 `documentIds`，再作为切片/断言/边的硬过滤；向量库不支持 ID 过滤时走 L3/L4，不允许在结果里事后剪掉旧政策；
- 年度区间查询用文档窗口派生列的区间索引预筛候选，再解析完整窗口做精确相交；不按“文档当前状态”预筛历史区间；
- **L3/L4 的完整性边界**：L3（过采样后置过滤）只保证**最终返回的结果合法**，不保证召回完整；L4 从断言库按时间条件取候选，可保证候选合法但不保证语义排序与 L1 一致；两种级别都必须在结果中标记 `recallGuarantee=NONE|CANDIDATES_COMPLETE`，年度查询不得把“候选不完整”当作“该年确实没有政策”；
- **永不放宽时间过滤**；结果不足时：
  - 按 `fallback` 扩 hop / 加 chunk 通道；
  - 仍不足则返回少量结果 + `filteredOut` 统计；
  - 不返回窗口外事实。

### 8.5 时间解析

- 查询入口先做确定性解析：
  - ISO 日期/时间、中文日期、显式区间、`as of`/`before`/`after` 关键词；
  - 相对时间锚定 `anchorTime ?? queryStartedAt`（§8.1 的显式字段）；
- 可选 LLM 解析：
  - 只输出 `TemporalQuerySpec` 候选 + 证据短语；
  - 不得臆造日期；歧义 → `timeUnknownPolicy` 或澄清；
- 查询文本中的时间表达保留在结果中，便于解释；
- “最近/最新”默认不解释为事实时间过滤；仅当问题是文档/政策类（政策/法规/办法/规定/通知/合同/标准，或宿主显式传文档类型）时，按 §8.5.1 的 `LATEST_IN_FORCE` 规则解析；
- “2024 年”这类年度表达默认解释为“2024 年内有效/适用”的区间；只有原文明确说“2024 年发布/印发/出台”才用 `publishedAt` 做元数据过滤，且不得当作生效时间；
- “2023 到 2025 这三年/2023–2025 年”默认解释为 `[2023-01-01, 2026-01-01)`：自然语言中的末年份含全年；宿主再按自然年拆成逐年查询；只有原文明确“截至 2025 年初/2025 年底”才调整边界；
- “有什么变化/变化/演变/调整/修订/新增/取消/废止了什么”不启用特殊查询模式：解析出年份后由宿主逐年调用年度政策查询，再自行比较；服务端只回显每个年度的解析区间；
- 解析结果回显 `timeInterpretation`（如“2024 年按 2024-01-01..2025-01-01 内有效解释”“2023 到 2025 按三个完整自然年、逐年查询解释”）；有歧义时在答案中说明，不静默选择。

#### 8.5.1 文档/政策查询意图

| 用户表达 | 解析 | 规格 |
|---|---|---|
| “现在还有效吗 / 现行政策” | 时间点 | `asOf=now`，`documentStatusFilter=IN_FORCE`，`includeDocumentLifecycle=true` |
| “2024 年的公积金提取政策” | 年度有效区间 | 先从问题抽取 `documentScope`（`topicKey=公积金提取`）；`from=2024-01-01`，`to=2025-01-01`，`IN_FORCE`（窗口相交），`documentSort=EFFECTIVE_FROM_DESC`，`includeDocumentLifecycle=true` |
| “2024 年发布了哪些政策” | 发布区间 | 用 `publishedAt` 做元数据区间过滤，`documentStatusFilter=ANY`，仍返回每份文档的生效/废止状态；不用 `publishedAt` 代替 `effectiveAt` |
| “公积金最新政策” | 最新现行 | 先从问题抽取 `documentScope`（`topicKey=公积金提取` 或宿主给定 `documentFamilyId`）；`asOf=now`，`IN_FORCE`，`documentSelection=LATEST_IN_FORCE`，`documentSort=EFFECTIVE_FROM_DESC`，`documentTypes={LAW,REGULATION,POLICY}`，`documentTopK=N` |
| “2023 到 2025 这三年公积金提取有什么变化” | 逐年查询 | 宿主拆成 2023/2024/2025 三次“年度有效区间”查询（`from=YYYY-01-01`，`to=YYYY+1-01-01`，`documentScope={topicKey:公积金提取}`，`IN_FORCE`），再自行比较；服务端不合成变化 |
| “有哪些已废止政策” | 废止/历史 | `documentStatusFilter=REPEALED`（点查或区间按 §5.7.10），`includeDocumentLifecycle=true` |
| “这项政策什么时候生效/废止” | 文档生命周期 | 文档时效查询，不走向量事实召回 |

规则：

1. 只有文档/政策类问题才启用上述解析；普通事实问题中的“最新”不自动变成时间过滤。不扩展既有 `QueryIntent` 枚举，文档意图只用于生成 `TemporalQuerySpec`，不改变 `NAIVE/LOCAL/GLOBAL/HYBRID/MIX` 的选择。
2. “最新”默认指“当前现行中生效时间最新”，不是“发布时间最新”，也不是“法律效力最高”。**先按 `documentScope` 把候选限到相关事项/政策族**，再在该范围内按 `(jurisdiction, issuer, documentType)` 分组取最新；不得先在全库按机关/类型取最新再下推检索——同机关的另一事项文件会把本事项现行文件挤掉。`documentTopK` 是文档总数上限（软上限）：先每组取最新，再按组内最新生效时间倒序取前 N；并列组整组保留，不因截断只留一个；被截断时返回 `truncated=true` 与候选总数。
3. **选择策略与时间点正交**：`LATEST_IN_FORCE` 可与 `asOf=now` 组合，但“最新”本身不是 as-of 查询；`asOf` 只决定“以哪个时间点的现行性为准”，`LATEST_IN_FORCE` 决定“范围内选哪份”。
4. 分组内没有任何 `IN_FORCE` 文档：返回空结果 + `noInForceDocument=true`；可选返回该组最后一份文档的状态/废止日期作为说明，不标为“现行”。
5. 最新一份尚未生效（`DRAFT` 或未来窗口）：不进入 `IN_FORCE` 现行列表；默认只在生命周期/说明中标注“即将生效”及生效日期，不计入现行结果；已废止则按“最后版本”说明返回，并给出废止日期与依据。
6. 同组多份现行文档并列最新（同一起始日/版本）或结论冲突：全部保留，标 `CONFLICT`/并列，进入审核，不自动选一个；同范围内较早但仍现行的文件以 `relatedInForceDocumentIds` 返回，避免被“最新”淘汰后无法做冲突提示。
7. 解析器先做确定性规则；LLM 仅可提出 `TemporalQuerySpec` 候选并给证据短语，不得编造日期；歧义时回显解释或要求澄清；无法确定 `documentScope` 时返回 `SCOPE_REQUIRED`，不降级为全库最新。
8. 跨年比较不引入服务端变更分析：宿主按年份分别调用本表“年度有效区间”查询，再自行比较返回的文档清单、生命周期与事实；服务端不合并多次查询，也不输出净差异/变更归因。

#### 8.5.2 跨年比较：智能体逐年查询

适用：文档/政策类问题包含“变化/演变/调整/修订/新增/取消/废止”等词，且给出区间或多年。

- **不新增服务端能力**：不增加 `change` 参数、变更引擎、净差异、归因、变更页面或变更 API；现有 `TemporalQuerySpec` 不变；
- **调用方式**：宿主拆出年份集合，对每个自然年各发一次标准年度政策查询：
  - `from=YYYY-01-01`，`to=YYYY+1-01-01`，半开区间；
  - `documentScope` 取问题中的事项（如 `topicKey=公积金提取`）；无法确定时先澄清，不降级为全库；
  - `documentStatusFilter=IN_FORCE`，按窗口相交判定；
  - `documentSort=EFFECTIVE_FROM_DESC`，`includeDocumentLifecycle=true`；
  - 需要历史废止文件说明时，该年查询可显式加 `REPEALED`/`ANY` 的补充查询；
- **智能体比较**：基于每年的文档清单、文号、版本、生效/废止日期与事实结果做对比；事实对比优先使用统一谓词/角色，文本差异只作说明；
- **口径约束**：
  - 每份文档只落在“年度窗口与有效期相交”的年份；2025 年发布、2026 年生效不计入 2025 年有效；
  - 年度查询结果为空时必须区分“确实没有”与“文档缺有效期/被截断”，不得直接说“未发现变化”；只有 `documentCandidatesComplete=true` **且** `applicabilityUndetermined=false` 的年度才可下“未发现适用政策”的结论；`scopeUnknownValidityDocumentCount>0` 时必须标注“该年度存在时效不可判定的文档”；
  - 跨年回答必须带每个年度的查询区间与文档生效/废止日期，不得把发布时间当生效时间；
  - 需要“最新”时单独调用 `LATEST_IN_FORCE`，不要用多年结果的最后一年代替；
- **持久化**：逐年结果只存在于智能体会话/编排上下文，不落“变更真相表”；审计与复现依赖各次查询的 `timeInterpretation` 与证据引用。

### 8.6 融合与排序

- 候选合并键：`assertionId` > `edgeId` > `chunkId`；
- 去重后统一打分：
  - 向量相似度；
  - 证据置信度；
  - 时间匹配度（as-of 命中窗口、精度匹配）；
  - 图结构分数（度数/权重，保持现有）；
  - 关系类型/本体匹配；
- 文档选择先于融合：`LATEST_IN_FORCE` 先确定候选文档组，再在组内融合；“最新”不参与跨文档向量打分，也不按相似度偷偷替换最新文档；
- `EFFECTIVE_FROM_DESC/ASC` 的键是**事件重放后包含 `asOf` 的窗口起点**（区间查询取相交窗口的起点；多个窗口取最新/最早命中者）；不得用 `published_at`、`first_in_force_ms` 或 `current_window_from_ms` 代替；`validityUnknown=true` 但有已知命中窗口的文档**可以进入候选**，并**只按该命中窗口起点参与排序与最新淘汰**；未知程度不参与排序、不降权、不作为淘汰依据（若 UI 想把完整时效排前，只能作为展示分组，不得改变 `LATEST_IN_FORCE` 的组内选择）；当 `scopeUnknownValidityDocumentCount>0` 时不得声称“唯一最新/已穷尽”，须以 `applicabilityUndetermined=true` 表达；完全无已知窗口（或在 `asOf` 无已知命中窗口）的未知文档不参与“最新”判定；并列按 `(jurisdiction, issuer, documentType, documentId)` 稳定排序；
- 时间一致性检查：
  - 同一事实的当前/历史版本不重复呈现；同一 `factId` 只展示命中的版本；
  - superseded 版本只在 `includeSuperseded=true` 的审计区出现；历史查询同样只返回当前认知下的版本（§5.3）；
  - 冲突边不进入确定事实；
  - 文档现行性是硬条件，不参与打分；已废止文档只能在历史/审计查询中出现；
  - 同组多份现行文档并列/冲突时全部保留，标 `CONFLICT`/并列，不按分数选一个；
- 结果预算：`QueryBudgeting` 需扩展关系行渲染时间/谓词/状态：
  - 当前只输出 entity1/entity2/description：`QueryBudgeting.java:46`
- Prompt 预算：时间事实单独分区，避免挤占实体/关系预算；可配置 `maxTemporalFactTokens`。

### 8.7 结果 API

`QueryResult` 新增：

```java
record DocumentValidityView(
    String documentId,
    DocumentType documentType,
    String title,
    String issuer,
    String documentNumber,
    String versionLabel,
    Boolean inForceAtAsOf,            // 点查时非空
    Boolean inForceInRange,           // 区间查询时非空
    boolean inForceNow,               // 始终按查询执行时刻计算
    List<TimeInterval> overlappingWindows, // 区间查询时返回
    boolean latestInGroup,            // LATEST_IN_FORCE 时可能为 true
    Instant effectiveFrom,
    Instant effectiveTo,
    DocumentStatus status,
    boolean validityUnknown,
    String basisEventId,
    List<DocumentLifecycleEventView> lifecycleEvents
)

record TemporalFactView(
    String factGroupId,                      // 分组身份：按 alias 快照确定性计算，不持久化；默认等于源 factId
    String relationType,
    List<TemporalFactHit> hits,              // 权威命中列表：多来源/多窗口逐条保留
    List<String> attributeConflicts,         // 辅助角色/属性值冲突描述（跨 hit 比较）
    List<String> evidenceChunkIds,           // 所有 hits 的证据并集（便于展示/预算）
    List<String> edgeIds,                    // 当前投影缓存提示，可为空；不作为答案
    String ontologyVersion
)

record TemporalFactHit(
    String assertionId,
    String factId,                           // 不可变源事实 ID；合并后同一组可有多条
    String edgeId,                           // 该源事实的投影边（若有）
    int versionNo,
    List<ParticipantView> participants,      // 该版本的原始参与者，不做 alias 改写
    Map<String, Object> attributes,          // 该版本自己的赋值；冲突时按 hit 归属
    Instant validFrom,
    Instant validTo,
    TimeKind timeKind,
    TimePrecision timePrecision,
    boolean timeUnknown,
    AssertionStatus status,
    boolean auditOnly,                        // includeSuperseded 的审计版本
    List<String> supersededByAssertionIds,   // 审计用；由 link 表反向查询，可多个
    ValiditySource validitySource,
    boolean documentScoped,
    List<String> sourceDocumentIds,
    String sourceProvisionId,
    DocumentValidityView documentValidity,    // 该 hit 自己的文档窗口快照；ASSERTION_ONLY 时为 null
    double confidence,
    List<String> evidenceChunkIds
)

record TemporalQueryEcho(
    Instant asOf,
    Instant knownAsOf,
    Instant from,
    Instant to,
    Instant anchorTime,
    Instant queryStartedAt,
    TimeUnknownPolicy timeUnknownPolicy,
    DocumentStatusFilter documentStatusFilter,
    DocumentSelection documentSelection,
    DocumentSort documentSort,
    DocumentScope documentScope,
    Set<DocumentType> documentTypes,
    String timeInterpretation,        // 如“2024 年按年内有效解释”
    boolean noInForceDocument,        // LATEST_IN_FORCE/IN_FORCE 未命中现行文档
    QueryMode effectiveMode,
    int filteredOut,
    int unknownExcluded,              // EXCLUDE 策略下因未知时间被排除的数量
    boolean fallbackUsed,
    // 文档候选完整性（M10）
    int documentCandidatesTotal,      // -1 = 未知/不保证
    int documentCandidatesReturned,
    boolean documentCandidatesComplete,// 候选集是否可证明完整
    boolean truncated,
    List<String> truncationReasons,   // TOP_K / ANN_MAX_ATTEMPTS / PROMPT_BUDGET / SCOPE_LIMIT
    RecallGuarantee recallGuarantee,  // NONE / CANDIDATES_COMPLETE
    int scopeUnknownValidityDocumentCount, // 点查 asOf<T0 / 区间 from<T0 且无已知窗口命中本次查询的时效未知文档数（T0 与完整条件见 §8.7）
    boolean applicabilityUndetermined,     // true = 不能证明“不存在适用政策”（存在未知时效候选）
    List<String> relatedInForceDocumentIds // 同范围较早但仍现行、被“最新”淘汰的文件
)

```

- `QueryResult` 增加 `List<TemporalFactView> temporalFacts`、`TemporalQueryEcho temporal`、可选 `List<DocumentValidityView> documents`（文档时效问答）；
- **事实聚合契约**：`TemporalFactView` 只按 `factGroupId` 分组，不设“代表版本”，也不设顶层代表 `factId/participants/attributes`。两来源重叠窗口 → 两条 hit；同一事实多个不连续窗口 → 每条 hit 保留自己的窗口，**禁止合并成跨越空档的大区间**。每条 hit 必须自带源 `factId/participants/attributes/sourceProvisionId/documentValidity/evidenceChunkIds/confidence`，展示、引用与冲突解释一律使用 hit 自己的身份与窗口；合并后 `A R X` 与 `B R X` 同组时，由 hit 分别标明原始归属。事实级排序分数取 `max(hits.confidence)`，不把不同来源的证据条数相加冒充置信度。`includeSuperseded=true` 时审计版本进入 hits 并标 `auditOnly=true`，不参与融合/排序。
- `DocumentValidityView.inForceAtAsOf/inForceInRange` 按查询形态二选一，由窗口计算，不作为持久化字段；`inForceNow` 始终按查询执行时刻计算；`overlappingWindows` 仅区间查询返回；`lifecycleEvents` 仅在 `includeDocumentLifecycle=true` 时返回；
- `latestInGroup` 只表示组内生效时间最新，不代表法律效力最高；并列/冲突时多份为 true 或标 `CONFLICT`；
- `timeInterpretation` 原样回显解析（年度/点查/发布 vs 生效），供解释与评测；`noInForceDocument=true` 时不得用已废止文档冒充现行文档；
- **完整性契约**：`documentCandidatesTotal=-1` 表示服务端不保证完整（例如 `L3` 召回或 Prompt 预算截断）；`documentCandidatesComplete=true` 仅在 `recallGuarantee=CANDIDATES_COMPLETE` 且未被截断时成立；`truncated=true` 必须给 `truncationReasons`。智能体做跨年比较时，只有 `documentCandidatesComplete=true` 的年度才能断言“新增/取消”；否则只能报告“已返回范围内观察到的情况”；
- `unknownExcluded` 只统计因 `EXCLUDE` 策略被排除的未知时间断言；`filteredOut` 统计因时间/文档条件被排除的总数；两者都来自过滤前后计数，不估算；
- **时效未知文档独立计数**：`validityUnknown=true` 只来自未知起点基线，因此未知段恰为一条初始射线。记 `T0` = 该文档在**同一 `knownAsOf` 下事件重放后的最早确定边界**（所有物化后**文档级**带日期事件（`targetProvisionId == null`）的 `effectiveAt` 与基线已知 `effectiveTo` 取最小；都不存在时为空；条款事件不参与文档适用性判断）：未知段为 `(-∞, T0)`，`T0` 为空时为整条时间轴；`T0` 之后由带日期事件完整决定（窗口内适用，窗口外的闭区间可证明不适用）。
  - 统一条件（已知命中优先，点查与区间同式）：`计入 = validityUnknown && 无已知窗口命中本次查询 && (T0 为空 || 点查 asOf<T0 / 区间 from<T0)`。只要存在与查询相交的已知窗口（点查 `asOf ∈ W`、区间 `W ∩ [from,to) ≠ ∅`），即已证明适用，`T0` 条件不再起作用；
  - 点查（`asOf`）：满足上式 → **计入**；否则不计入（有已知命中窗口者按候选返回并标 `validityUnknown`）；
  - 区间（`from/to`）：满足上式 → **计入**；否则不计入；
  - 该判断不得用 `queryStartedAt` 代替 `asOf`；`applicabilityUndetermined=true` 当且仅当本数 > 0。
  - `noInForceDocument=true` 且 `scopeUnknownValidityDocumentCount>0` 时，只能表达“未找到可证明现行的政策”，**不得**表达“不存在适用政策”；
  - `documentCandidatesComplete=true` 只表示“已找到的现行候选穷尽”，不表示“适用性可判定”；宿主跨年门禁必须同时要求 `applicabilityUndetermined=false`；
- `relatedInForceDocumentIds` 用于冲突提示：同 `documentScope` 内较早但仍现行、未进入 LATEST 主结果的文档；
- `validitySource=ASSERTION_ONLY` 的 `documentScoped=false`、`documentValidity=null`，不把文档状态混入普通事实；
- `Context` 可选增加 `validFrom/validTo/timeKind/assertionIds`，保留旧构造器；
- `QueryRequest` 增加 `TemporalQuerySpec temporal` 作为最后一个组件，并提供旧 26 参构造器委托 `TemporalQuerySpec.none()`；
- `expandChunkRequest` 必须复制 temporal（`QueryEngine.java:508`），加回归测试防止漏传；
- 结果 JSON 对旧客户端保持兼容：新字段可空/空列表，不改变旧字段语义。

### 8.8 Prompt 渲染

Context 分区：

```text
Entities:
...
Relations (effective view at <asOf|from..to>):
...
Temporal Facts:
  [ACTIVE, STATE] A works_for B, valid 2020-01-01..2024-01-01, assertion=..., evidence=chunk-1
  [DOCUMENT-SCOPED, ACTIVE] policy_applies_to 某群体, document=DOC-123, in force 2023-01-01..2024-06-01
  [HISTORICAL, SUPERSEDED] ... (only when requested)
  [UNKNOWN TIME] ... (policy)
Document Validity:
  [IN FORCE at asOf] 《XX 办法》(文号, 发布机关), effective 2023-01-01.., source=DOC-123
  [IN FORCE in 2024] 《ZZ 办法》, effective 2024-01-01..2025-03-31; overlap 2024-01-01..2025-01-01
  [LATEST IN FORCE] 《AA 办法》, effective 2026-01-01.., issuer=..., jurisdiction=...
  [ALSO IN FORCE / CONFLICT] 《AB 办法》, effective 2026-01-01.., issuer=..., jurisdiction=...; not superseded
  [NO IN-FORCE DOCUMENT] 该组未查到现行有效文件；最后版本《AC 办法》废止于 2025-12-31
  [REPEALED 2024-06-01] 《YY 规定》, basis=DOC-456; only for historical/audit answers
Chunks:
...
References:
...
```

指令：

- 只能把 `valid at asOf` 的事实作为当前事实；
- 明确标注 `asOf`/`unknown`/`conflict`；
- 不得把 superseded 事实表述为当前；
- 不得把已废止/被替代文档当作现行依据；历史回答必须给出废止日期与依据；
- 文档时效只决定“文件/政策是否现行”，不替代事实是否成立的判断；
- 年度查询必须说明查询区间与每份文档的重叠窗口；区间外文档不得作为依据；
- “最新”回答必须说明按组内生效时间排序、分组范围（jurisdiction/issuer/documentType）、并列/冲突；不得把发布时间当生效时间；不得把“最新”表述为法律效力最高；
- 没有现行文档时明确说“未查到现行有效文件”，可附最后版本及其废止日期，但不得标为现行；
- 跨年比较由宿主逐年查询后生成：回答必须给出每个年度的查询区间、文档生效/废止日期与证据；不得把 2025 年发布、2026 年生效写成“2025 年有效”，也不得在年度查询不完整时声称“未发现变化”；
- 引用文档时带文档 ID/文号、条款、生效/废止日期；文档有效期未知时明确说明；
- 引用必须带 chunk/断言 ID；
- 证据不足时说明不确定性，不补全时间。

### 8.9 查询示例

**as-of 查询**

```json
{
  "query": "2022 年张三在哪家公司任职？",
  "mode": "LOCAL",
  "temporal": {
    "asOf": "2022-06-01T00:00:00Z",
    "timeUnknownPolicy": "EXCLUDE",
    "includeSuperseded": false,
    "factTopK": 10
  }
}
```

**事务时间查询**

```json
{
  "query": "我们在 2024 年 2 月时认为张三的任职情况是什么？",
  "temporal": {
    "asOf": "2022-06-01T00:00:00Z",
    "knownAsOf": "2024-02-01T00:00:00Z",
    "timeAxis": "BOTH"
  }
}
```

**区间 + 未知策略**

```json
{
  "query": "2020 到 2023 年间的任职关系",
  "temporal": {
    "from": "2020-01-01T00:00:00Z",
    "to": "2024-01-01T00:00:00Z",
    "timeUnknownPolicy": "INCLUDE",
    "includePlans": false
  }
}
```

**政策/法规时效查询（含已废止）**

```json
{
  "query": "2022 年这项公积金提取政策适用吗？现在还有效吗？",
  "mode": "LOCAL",
  "temporal": {
    "asOf": "2022-06-01T00:00:00Z",
    "documentStatusFilter": "ANY",
    "includeDocumentLifecycle": true,
    "timeUnknownPolicy": "EXCLUDE"
  }
}
```

**只看现行文件（时间点）**

```json
{
  "query": "现行有效的缴存比例规定有哪些？",
  "temporal": {
    "asOf": "2026-10-22T00:00:00Z",
    "documentStatusFilter": "IN_FORCE",
    "documentSort": "EFFECTIVE_FROM_DESC"
  }
}
```

**年度政策查询（2024 年内有效）**

```json
{
  "query": "2024 年的公积金提取政策有哪些？",
  "mode": "MIX",
  "temporal": {
    "from": "2024-01-01T00:00:00Z",
    "to": "2025-01-01T00:00:00Z",
    "timeAxis": "VALID",
    "documentStatusFilter": "IN_FORCE",
    "documentSort": "EFFECTIVE_FROM_DESC",
    "documentScope": {"topicKey": "公积金提取", "documentFamilyId": null},
    "documentTypes": ["LAW", "REGULATION", "POLICY"],
    "includeDocumentLifecycle": true
  }
}
```

**最新现行政策**

```json
{
  "query": "公积金最新政策",
  "mode": "MIX",
  "temporal": {
    "asOf": "2026-10-22T00:00:00Z",
    "documentStatusFilter": "IN_FORCE",
    "documentSelection": "LATEST_IN_FORCE",
    "documentSort": "EFFECTIVE_FROM_DESC",
    "documentScope": {"topicKey": "公积金提取", "documentFamilyId": null},
    "documentTypes": ["LAW", "REGULATION", "POLICY"],
    "documentTopK": 5,
    "includeDocumentLifecycle": true
  }
}
```

**跨年比较（宿主逐年查询，非单次请求）**

```text
第 1 次: from=2023-01-01, to=2024-01-01, documentScope={topicKey:公积金提取}, documentStatusFilter=IN_FORCE, includeDocumentLifecycle=true
第 2 次: from=2024-01-01, to=2025-01-01, documentScope={topicKey:公积金提取}, ...
第 3 次: from=2025-01-01, to=2026-01-01, documentScope={topicKey:公积金提取}, ...
智能体比较三次返回的文档清单、生效/废止日期与事实，自行生成变化说明
```

- **as-of**：按 2022-06-01 返回事实；`ASSERTION_ONLY` 事实不因文档废止而消失；
- **事务时间**：`knownAsOf` 过滤记录时间，迟到更正不影响当时认知；
- **区间 + 未知策略**：未知时间按策略处理，不猜测；
- **政策/法规时效（含已废止）**：用 `lifecycleEvents` 说明“现在是否仍有效”，文档废止不等于历史事实从未成立；
- **只看现行文件（时间点）**：返回 `inForceAt(asOf)` 为真的文档；有已知命中窗口的 `validityUnknown` 文档同样返回并标注未知范围；完全无已知窗口或未知范围可能改变结论时返回 `validityUnknown`，不猜测为现行；
- **年度政策查询**：文档窗口与 `[2024-01-01, 2025-01-01)` 相交即命中；2024 年后被废止的文档仍以 2024 历史依据返回，并标注废止日期；
- **最新现行政策**：按组内生效时间取最新，不按发布时间/向量相似度；并列或冲突全部保留；无现行文档时 `noInForceDocument=true`，可附最后版本但不得标为现行；
- **跨年比较**：宿主拆成三次年度查询；每份文档只在“年度窗口与有效期相交”的年份出现；2025 年发布、2026 年生效只会在 2026 年查询中作为有效文档出现；比较由智能体完成，服务端不返回净差异或变更视图。

### 8.10 查询非目标

- 不做 SQL 式任意时间连接；
- 不做完整 Allen 代数 API（内部可用区间比较，公开先提供 as-of/range/transaction）；
- 不为 NAIVE 新增新模式；
- 不在过滤失败时回退到无时间结果；
- 不做“最新”跨辖区/跨效力等级的自动裁决；先在 `documentScope` 内限定事项，再按生效时间排序并按 `(jurisdiction, issuer, documentType)` 分组；
- 不把 `publishedAt` 当 `effectiveFrom`；不把“最新发布”自动当成“最新生效”；
- 不做“2024 年”这类表达的法律解释；只做区间相交、生命周期展示与解析回显；
- 不做跨期变化分析/净差异/变更归因 API；跨年比较由宿主智能体逐年查询后自行完成；
- 不做全文/条款 diff，不做基于文本相似度或 LLM 自由生成的“变化”；不做定时变化推送/订阅；
- 不自动推断法律因果、替代/废止关系或效力等级；无显式依据的时序关系不写成“替代”；
- 不做法律效力裁决、法规库联网检索；只返回文档时效事实、时间事实与审核提示。

---

## 9. 存储、迁移与快照

### 9.1 SPI

**每个方法都以 `workspaceId` 为第一业务参数**；不存在“实例绑定 workspace 后省略”的隐式契约。所有 ID（`assertionId`、`edgeId`、`documentId`、`provisionId`）只在 workspace 内唯一。

```java
interface TemporalWriteTransaction extends AutoCloseable {
    RelationAssertionStore assertions();
    DocumentValidityStore documents();
    RelationProjectionOutbox outbox();
    void commit();
    void rollback();
    @Override void close();
}

// 由 StorageCoordinator 提供，复用现有关系库事务视图
interface TemporalStoreFactory {
    TemporalWriteTransaction begin(String workspaceId);
    TemporalReadView read(String workspaceId);
}

interface RelationAssertionStore {
    RelationAssertion append(RelationAssertion assertion);
    Optional<RelationAssertion> find(String workspaceId, String assertionId);
    // 分页：keyset(cursor) + limit；不返回无界列表
    AssertionPage findByEdge(String workspaceId, String edgeId, AssertionQuery query, AssertionCursor cursor, int limit);
    AssertionPage findByFact(String workspaceId, String factId, AssertionQuery query, AssertionCursor cursor, int limit);
    // 基数检查：keyRoles 是基数作用域（CardinalityRule.keyRoles），不是 factId 的身份角色；
    // 调用方在持有 alias_version 共享锁与守卫行锁后，用锁内当前视图把 keyRoles 值解析为规范 ID 后传入；
    // knownAsOf=null 表示当前准入，实现必须做锁定当前读（不得沿用加锁前的快照）；
    // 按 factGroupId 分组，返回 distinct fact 的规范键值与活跃窗口
    List<FactBinding> findActiveFacts(String workspaceId, String relationType, Map<String,String> keyRoles, TimeInterval overlap, Instant knownAsOf);
    // 历史邻接重建（TemporalGraphView 用）
    AssertionPage findAdjacent(String workspaceId, String entityId, Directionality direction, String relationType, TemporalQuerySpec spec, AssertionCursor cursor, int limit);
    void linkSupersede(String workspaceId, String supersedeOpId, String previousAssertionId, String nextAssertionId, Instant at, String reason);
    void markRetracted(String workspaceId, String assertionId, Instant at, String reason);
    // 只追加/状态转换；不提供硬删除
}

record AssertionPage(List<RelationAssertion> items, String nextCursor, boolean hasMore, int totalIfKnown) {}

record FactBinding(String factGroupId, Map<String,String> keyRoleValues, List<TimeInterval> activeWindows) {}

record ProjectionEvent(
    String workspaceId, String eventId, String edgeId, String assertionId, String factId,
    String eventType, String eventKey, long payloadVersion, long sourceWatermark,
    int attempts, String leaseOwner, long leaseGeneration, long projectionVersion
) {}
// leaseGeneration：按事件行的本地认领凭证，只用于下方条件更新，不参与边级比较
// projectionVersion：边级版本；远端条件写统一比较 (sourceWatermark, projectionVersion)
// 删除写墓碑并保留该键

interface RelationProjectionOutbox {
    void enqueue(ProjectionEvent event);
    // claim 原子递增 lease_generation 并随返回事件带回
    List<ProjectionEvent> claim(String workspaceId, int batchSize, String leaseOwner, Instant leaseUntil);
    // 以下三个方法均条件匹配 (eventId, leaseOwner, leaseGeneration)；
    // 影响 0 行返回 LEASE_LOST，调用方必须停止写图/向量
    boolean markProcessed(String workspaceId, String eventId, String leaseOwner, long leaseGeneration, Instant at);
    boolean markFailed(String workspaceId, String eventId, String leaseOwner, long leaseGeneration, String error, Instant nextAttemptAt);
    boolean releaseLease(String workspaceId, String eventId, String leaseOwner, long leaseGeneration);
    long lag(String workspaceId);
}

interface DocumentValidityStore {
    DocumentValidity upsert(DocumentValidity validity);
    Optional<DocumentValidity> find(String workspaceId, String documentId);
    DocumentPage findByWorkspace(String workspaceId, DocumentStatusFilter filter, Instant knownAsOf, DocumentCursor cursor, int limit);
    DocumentPage findInForceAt(String workspaceId, Set<DocumentType> types, Instant asOf, Instant knownAsOf, DocumentScope scope, DocumentCursor cursor, int limit);
    DocumentPage findOverlapping(String workspaceId, Set<DocumentType> types, TimeInterval overlap, Instant knownAsOf, DocumentScope scope, DocumentCursor cursor, int limit);
    DocumentPage findLatestInForce(String workspaceId, Set<DocumentType> types, Instant asOf, Instant knownAsOf, DocumentScope scope, int limit);
    List<DocumentProvisionValidity> provisions(String workspaceId, String documentId);
    DocumentLifecycleEvent appendEvent(DocumentLifecycleEvent event);
    // knownAsOf 按 recorded_at_ms 过滤事件，再重放到该时点
    List<DocumentLifecycleEvent> events(String workspaceId, String documentId, Instant knownAsOf, long cursorSequence, int limit);
    // append-only；不提供删除事件；窗口派生列与事件同事务重算
}

record DocumentPage(List<DocumentValidity> items, String nextCursor, boolean hasMore, int totalIfKnown, boolean complete) {}

// 向量投影的条件写能力；未实现的存储必须显式报告不支持，不得用普通 saveAll 冒充
interface VersionedVectorStore {
    // 仅当库中键严格更旧或不存在时写入，返回被接受的记录数（0 = 全部过期）
    // 墓碑记录同样携带版本键并参与比较
    int saveIfNewer(String workspaceId, List<VectorProjectionRecord> records, VectorVersionKey key);
    Optional<VectorVersionKey> storedVersion(String workspaceId, String recordId);
}

record VectorVersionKey(long sourceWatermark, long projectionVersion) {}

record VectorProjectionRecord(
    String recordId, String edgeId, String assertionId,
    Map<String, Object> metadata, float[] embedding, boolean tombstone
) {}

interface TemporalGraphView {
    NeighborPage neighbors(String workspaceId, String nodeId, Direction direction, String relationType, TemporalQuerySpec spec, int limit, String cursor);
    long degree(String workspaceId, String nodeId, Direction direction, TemporalQuerySpec spec);
    PathPage expand(String workspaceId, List<String> startNodes, int hops, TemporalQuerySpec spec, int limit);
    Optional<EdgeTemporalView> edgeView(String workspaceId, String edgeId, TemporalQuerySpec spec);
    boolean supportsHistoricalTopology();
}
```

- **事务作用域**：`TemporalWriteTransaction` 让三个 store 共享同一 JDBC `Connection`/事务；现有 `RelationalStorageAdapter` 的事务视图扩展出它（`RelationalStorageAdapter.java:79`），`StorageCoordinator` 的写入流程改为通过它执行；不引入 XA/分布式事务。
- `findInForceAt` 返回 `asOf` 时点在任一有效窗口内的文档；**事务可见性**按 `knownAsOf` 选择文档事件版本，再判窗口；
- `findOverlapping` 供年度区间查询使用：窗口与 `[from,to)` 相交即命中，不按文档当前状态预筛；**实现内部**在 `knownAsOf != null` 时不得用 `first_in_force_ms/last_in_force_ms/current_window_*` 预筛，必须按事务可见事件重放；
- `findLatestInForce` **必须带 `DocumentScope`**；为空抛 `SCOPE_REQUIRED`；分组与并列规则见 §8.5.1；
- 所有分页接口返回 `hasMore/nextCursor/totalIfKnown`；`totalIfKnown=-1` 表示不保证完整；年度查询的完整性标记来源于此；
- `TemporalGraphView` 是唯一带时间的图视图（§8.2.1）；**历史拓扑**仅在后端支持时可用：当前边已不存在但断言仍存在时，由 `RelationAssertionStore.findAdjacent` 重建邻接，`supportsHistoricalTopology=false` 时返回 `HISTORICAL_TOPOLOGY_UNSUPPORTED`；
- 默认实现：关系型元数据库（MySQL/PostgreSQL）。
- 文档时效与断言优先同库；图-only 部署需同时提供两者，或明确禁用 temporal/document 能力；不静默降级。
- 断言存储与图存储可以不同库；outbox 解耦。
- `claim` 必须在同一 SQL 语句内原子地设置 `lease_owner/lease_until`；不提供“先查后改”的默认实现。
- 向量写入只经 `VersionedVectorStore.saveIfNewer`；后端不支持条件写时标记 `VECTOR_FENCING_UNSUPPORTED`，按 §7.4/§9.4 降级为绕过或 C 级重建，不得回落到普通 `VectorStore.saveAll`。
- `findActiveFacts` 在 `knownAsOf=null`（当前准入）时必须做锁定当前读，不得沿用它建立于加锁前的一致性快照；`knownAsOf!=null`（历史查询）才允许按该时点事务可见性读取。

### 9.2 关系型 schema（草案）

> 方言策略：MySQL 与 PostgreSQL 各自维护版本化 migration（沿用 `MySqlSchemaManager.java:117`、`PostgresSchemaManager.java:134` 的现有做法），不假设存在统一通用 DDL 生成器。下表用逻辑类型；`JSONB`、`TIMESTAMPTZ`、`DOUBLE PRECISION`、`CHECK` 等按方言落地。时间统一存 `BIGINT` epoch millis（与现有一致，不无目的改 `TIMESTAMPTZ`）。

```sql
-- 断言主表（workspace 内唯一）
CREATE TABLE relation_assertion (
  workspace_id              VARCHAR(128) NOT NULL,
  assertion_id              VARCHAR(64)  NOT NULL,
  fact_id                   VARCHAR(64)  NOT NULL,   -- 逻辑事实 ID，同事实多版本共享
  version_no                INT          NOT NULL,
  idempotency_key           VARCHAR(128) NOT NULL,
  ontology_version          VARCHAR(128) NOT NULL,
  contract_hash             VARCHAR(128) NOT NULL,
  relation_type             VARCHAR(256) NOT NULL,
  directionality            VARCHAR(32)  NOT NULL,
  subject_entity_id         VARCHAR(128),
  object_entity_id          VARCHAR(128),
  valid_from_ms             BIGINT,
  valid_to_ms               BIGINT,
  text_valid_from_ms        BIGINT,                  -- 文本原意，投影裁剪不覆盖
  text_valid_to_ms          BIGINT,
  valid_from_text           VARCHAR(256),
  valid_to_text             VARCHAR(256),
  time_kind                 VARCHAR(32)  NOT NULL,
  time_precision            VARCHAR(32)  NOT NULL,
  time_zone                 VARCHAR(64),
  time_unknown              BOOLEAN      NOT NULL DEFAULT FALSE,
  validity_source           VARCHAR(32)  NOT NULL DEFAULT 'ASSERTION_ONLY',
  source_document_validity_snapshot_json TEXT,
  document_lifecycle_event_id VARCHAR(64),
  source_provision_id       VARCHAR(128),
  provision_unresolved      BOOLEAN      NOT NULL DEFAULT FALSE,
  recorded_at_ms            BIGINT       NOT NULL,    -- 事务时间起点
  superseded_at_ms          BIGINT,
  retracted_at_ms           BIGINT,
  status                    VARCHAR(32)  NOT NULL,
  end_reason                VARCHAR(32),            -- NATURAL / CORRECTION / RETRACTION / LEGACY_SOURCE_MISSING
  confidence                DOUBLE,
  description               TEXT,
  keywords                  TEXT,
  attributes_json           TEXT,
  source_document_id        VARCHAR(128),
  source_revision_id        VARCHAR(128),
  source_chunk_id           VARCHAR(128),
  projection_state          VARCHAR(32)  NOT NULL,
  projected_edge_id         VARCHAR(64),
  projected_at_ms           BIGINT,
  PRIMARY KEY (workspace_id, assertion_id),
  CONSTRAINT uq_assertion_fact_version UNIQUE (workspace_id, fact_id, version_no),
  CONSTRAINT uq_assertion_idem UNIQUE (workspace_id, idempotency_key),
  CONSTRAINT ck_assertion_interval CHECK (valid_from_ms IS NULL OR valid_to_ms IS NULL OR valid_from_ms < valid_to_ms),
  CONSTRAINT ck_assertion_end_reason CHECK (
    end_reason IS NULL
    OR end_reason IN ('NATURAL', 'CORRECTION', 'RETRACTION', 'LEGACY_SOURCE_MISSING')
  ),
  CONSTRAINT ck_assertion_timeless CHECK (
    time_kind <> 'TIMELESS'
    OR (valid_from_ms IS NULL AND valid_to_ms IS NULL AND time_unknown = FALSE
        AND validity_source = 'ASSERTION_ONLY')
  )
);

CREATE INDEX idx_assertion_subject ON relation_assertion
  (workspace_id, relation_type, subject_entity_id, valid_from_ms);
CREATE INDEX idx_assertion_object ON relation_assertion
  (workspace_id, relation_type, object_entity_id, valid_from_ms);
CREATE INDEX idx_assertion_time ON relation_assertion
  (workspace_id, status, valid_from_ms, valid_to_ms);
CREATE INDEX idx_assertion_version ON relation_assertion (workspace_id, ontology_version);
CREATE INDEX idx_assertion_document ON relation_assertion
  (workspace_id, source_document_id, validity_source);
CREATE INDEX idx_assertion_fact ON relation_assertion (workspace_id, fact_id, recorded_at_ms);
CREATE INDEX idx_assertion_txn ON relation_assertion (workspace_id, recorded_at_ms, superseded_at_ms, retracted_at_ms);
CREATE INDEX idx_assertion_provision ON relation_assertion (workspace_id, source_provision_id);

-- 更正/替代链（多对多：一次更正可替代多个旧版本，一个旧版本也可拆成多个后继窗口版本）
-- 不限制“一个旧版本只有一个后继”；同一旧版本的所有后继在同一替代事务内原子写入，
-- 由 supersede_op_id 标识同一次替代操作；不限制后继数量。
CREATE TABLE assertion_supersede_link (
  workspace_id          VARCHAR(128) NOT NULL,
  previous_assertion_id VARCHAR(64)  NOT NULL,
  next_assertion_id     VARCHAR(64)  NOT NULL,
  linked_at_ms          BIGINT       NOT NULL,
  link_reason           VARCHAR(32)  NOT NULL,  -- CORRECTION / AMENDMENT / DOCUMENT_EVENT
  supersede_op_id       VARCHAR(64)  NOT NULL,  -- 同一次替代操作的全部 link 共享
  PRIMARY KEY (workspace_id, previous_assertion_id, next_assertion_id)
);
CREATE INDEX idx_supersede_op ON assertion_supersede_link (workspace_id, supersede_op_id);

-- 基数准入守卫（并发串行化）
CREATE TABLE assertion_cardinality_guard (
  workspace_id   VARCHAR(128) NOT NULL,
  relation_type  VARCHAR(256) NOT NULL,
  key_hash       VARCHAR(128) NOT NULL,   -- sha256(sorted(cardinality.keyRoles:entityId))；只含规则 keyRoles
  updated_at_ms  BIGINT NOT NULL,
  PRIMARY KEY (workspace_id, relation_type, key_hash)
);
-- 守卫行：首次使用前先 upsert（INSERT ... ON DUPLICATE KEY UPDATE / ON CONFLICT DO NOTHING）再 FOR UPDATE，
-- 否则锁不到尚不存在的行，并发首次插入仍会同时通过；预建行不携带业务状态。
-- alias_version 行在 workspace 初始化时创建；正常准入只取共享锁，不在热路径 upsert
--（upsert 在 MySQL 会取排他锁，把同 workspace 的无关写入串行化）；缺失时按初始化路径补建后重试一次。

-- 参与者（n 元；一角色多参与者用 ordinal）
CREATE TABLE relation_assertion_participant (
  workspace_id  VARCHAR(128) NOT NULL,
  assertion_id  VARCHAR(64) NOT NULL,
  role          VARCHAR(64) NOT NULL,
  entity_id     VARCHAR(128) NOT NULL,
  ordinal       INT NOT NULL,
  entity_type   VARCHAR(128),
  PRIMARY KEY (workspace_id, assertion_id, role, ordinal)
);
CREATE INDEX idx_participant_entity ON relation_assertion_participant (workspace_id, entity_id, role);

-- 证据
CREATE TABLE relation_assertion_evidence (
  workspace_id  VARCHAR(128) NOT NULL,
  assertion_id  VARCHAR(64) NOT NULL,
  chunk_id      VARCHAR(128) NOT NULL,
  document_id   VARCHAR(128),
  quote         TEXT,
  start_offset  INT,
  end_offset    INT,
  confidence    DOUBLE,
  source_file   VARCHAR(512),
  PRIMARY KEY (workspace_id, assertion_id, chunk_id, start_offset)
);

-- 实体别名/合并映射（不可变；不原地改历史断言；撤销写 revoked_at）
CREATE TABLE entity_alias_map (
  workspace_id      VARCHAR(128) NOT NULL,
  from_entity_id    VARCHAR(128) NOT NULL,
  to_entity_id      VARCHAR(128) NOT NULL,
  effective_from_ms BIGINT NOT NULL,
  recorded_at_ms    BIGINT NOT NULL,
  revoked_at_ms     BIGINT,                 -- 终止该条映射适用性的时间；NULL = 仍适用
  revoke_audit_id   VARCHAR(64),
  audit_id          VARCHAR(64),
  PRIMARY KEY (workspace_id, from_entity_id, effective_from_ms)
);
CREATE INDEX idx_alias_resolve ON entity_alias_map (workspace_id, recorded_at_ms, revoked_at_ms);
CREATE INDEX idx_alias_target ON entity_alias_map (workspace_id, to_entity_id);
-- 同一 from 的映射区间不得重叠；由写入路径在 workspace 级守卫行/事务内校验（DB 不擅长表达时间不重叠）

-- alias 版本守卫：合并/撤销与基数准入共用；准入持共享锁，变更持排他锁并递增
CREATE TABLE alias_version (
  workspace_id  VARCHAR(128) NOT NULL,
  version       BIGINT       NOT NULL,
  updated_at_ms BIGINT       NOT NULL,
  PRIMARY KEY (workspace_id)
);
-- factGroupId 不持久化：查询/基数按 alias 快照（entity_alias_map）确定性计算；见 §7.6

-- 文档时效（法规/政策/合同）；主键必须含 workspace
CREATE TABLE document_validity (
  workspace_id              VARCHAR(128) NOT NULL,
  document_id               VARCHAR(128) NOT NULL,
  document_family_id        VARCHAR(128),
  topic_key                 VARCHAR(256),
  document_type             VARCHAR(32)  NOT NULL,
  title                     VARCHAR(512),
  issuer                    VARCHAR(256),
  jurisdiction              VARCHAR(256),
  document_number           VARCHAR(128),
  version_label             VARCHAR(64),
  published_at_ms           BIGINT,
  in_force_windows_json     TEXT NOT NULL,
  first_in_force_ms         BIGINT,
  last_in_force_ms          BIGINT,
  current_window_from_ms    BIGINT,
  current_window_to_ms      BIGINT,
  time_precision            VARCHAR(32),
  time_zone                 VARCHAR(64),
  validity_unknown          BOOLEAN NOT NULL DEFAULT FALSE,
  status                    VARCHAR(32) NOT NULL,
  event_high_watermark      BIGINT NOT NULL DEFAULT 0,
  supersedes_document_id    VARCHAR(128),
  superseded_by_document_id VARCHAR(128),
  amends_document_ids_json  TEXT,
  source_chunk_id           VARCHAR(128),
  updated_at_ms             BIGINT NOT NULL,
  PRIMARY KEY (workspace_id, document_id)
);
CREATE INDEX idx_document_validity_type ON document_validity
  (workspace_id, document_type, status);
CREATE INDEX idx_document_validity_number ON document_validity
  (workspace_id, document_number);
CREATE INDEX idx_document_validity_scope ON document_validity
  (workspace_id, document_family_id, topic_key, document_type);
CREATE INDEX idx_document_validity_range ON document_validity
  (workspace_id, document_type, first_in_force_ms, last_in_force_ms);
CREATE INDEX idx_document_validity_latest ON document_validity
  (workspace_id, topic_key, document_type, current_window_from_ms);

-- 生命周期事件（append-only，可独立重建窗口）
CREATE TABLE document_lifecycle_event (
  workspace_id        VARCHAR(128) NOT NULL,
  event_id            VARCHAR(64)  NOT NULL,
  document_id         VARCHAR(128) NOT NULL,
  sequence            BIGINT       NOT NULL,
  event_key           VARCHAR(128) NOT NULL,   -- 稳定幂等键（内容派生或调用方提供；不含 sequence）
  event_type          VARCHAR(32)  NOT NULL,
  effective_at_ms     BIGINT,                  -- validityUnknown 时为空
  effective_to_ms     BIGINT,                  -- “有效期 5 年”等自然结束
  recorded_at_ms      BIGINT       NOT NULL,
  time_precision      VARCHAR(32),
  source_document_id  VARCHAR(128),
  target_provision_id VARCHAR(128),
  override_document_window BOOLEAN NOT NULL DEFAULT FALSE,  -- 仅条款事件可 true；窗口重建依据
  corrects_event_id   VARCHAR(64),
  corrections_json    TEXT,                    -- [{field,oldValueJson,newValueJson}]
  reason              TEXT,
  operator            VARCHAR(128),
  validity_unknown    BOOLEAN      NOT NULL DEFAULT FALSE,
  PRIMARY KEY (workspace_id, event_id),
  CONSTRAINT uq_document_event_sequence UNIQUE (workspace_id, document_id, sequence),
  CONSTRAINT uq_document_event_key UNIQUE (workspace_id, document_id, event_key),
  CONSTRAINT ck_document_event_dates CHECK (
    (validity_unknown = 1 AND effective_at_ms IS NULL AND event_type = 'PUBLISH')
    OR (validity_unknown = 0 AND effective_at_ms IS NOT NULL)
  ),
  CONSTRAINT ck_document_event_range CHECK (
    effective_to_ms IS NULL OR effective_at_ms IS NULL OR effective_to_ms > effective_at_ms
  ),
  CONSTRAINT ck_document_event_override CHECK (
    override_document_window = 0 OR (target_provision_id IS NOT NULL AND event_type <> 'PUBLISH')
  )
);
CREATE INDEX idx_document_event_time ON document_lifecycle_event
  (workspace_id, document_id, effective_at_ms, sequence);
CREATE INDEX idx_document_event_recorded ON document_lifecycle_event
  (workspace_id, document_id, recorded_at_ms);

-- 条款级时效（覆盖文档级）
CREATE TABLE document_provision_validity (
  workspace_id          VARCHAR(128) NOT NULL,
  document_id           VARCHAR(128) NOT NULL,
  provision_id          VARCHAR(128) NOT NULL,
  provision_label       VARCHAR(512),
  chunk_id              VARCHAR(128),
  in_force_windows_json TEXT NOT NULL,
  first_in_force_ms     BIGINT,
  last_in_force_ms      BIGINT,
  time_precision        VARCHAR(32),
  time_zone             VARCHAR(64),
  validity_unknown      BOOLEAN NOT NULL DEFAULT FALSE,
  override_document_window BOOLEAN NOT NULL DEFAULT FALSE,
  source_event_id       VARCHAR(64),
  PRIMARY KEY (workspace_id, document_id, provision_id)
);
CREATE INDEX idx_document_provision_range ON document_provision_validity
  (workspace_id, document_id, first_in_force_ms, last_in_force_ms);

-- 投影 outbox（workspace 隔离；edge 必填；assertion 可空；租约）
CREATE TABLE relation_projection_outbox (
  workspace_id    VARCHAR(128) NOT NULL,
  event_id        VARCHAR(64)  NOT NULL,
  edge_id         VARCHAR(64)  NOT NULL,
  assertion_id    VARCHAR(64),
  fact_id         VARCHAR(64),
  event_type      VARCHAR(32)  NOT NULL,
  event_key       VARCHAR(128) NOT NULL,
  payload_version BIGINT NOT NULL,
  source_watermark BIGINT NOT NULL,             -- 该 edge 被处理事件的序号上界；版本比较先比它
  projection_version BIGINT,
  attempts        INT NOT NULL DEFAULT 0,
  next_attempt_at BIGINT,
  last_error      TEXT,
  lease_owner     VARCHAR(128),
  lease_until     BIGINT,
  lease_generation BIGINT NOT NULL DEFAULT 0,   -- 事件行级认领凭证：每次认领 +1
  dead_letter     BOOLEAN NOT NULL DEFAULT FALSE,
  processed_at    BIGINT,
  created_at      BIGINT NOT NULL,
  PRIMARY KEY (workspace_id, event_id),
  CONSTRAINT uq_outbox_event_key UNIQUE (workspace_id, event_key)
);
CREATE INDEX idx_outbox_pending ON relation_projection_outbox
  (workspace_id, processed_at, lease_until, next_attempt_at);
CREATE INDEX idx_outbox_edge ON relation_projection_outbox (workspace_id, edge_id);

-- 边投影元数据（表后端/修复用；图后端也写一份元数据）
CREATE TABLE relation_edge_projection (
  workspace_id       VARCHAR(128) NOT NULL,
  edge_id            VARCHAR(64)  NOT NULL,
  relation_type      VARCHAR(256) NOT NULL,
  directionality     VARCHAR(32) NOT NULL,
  src_id             VARCHAR(128) NOT NULL,
  tgt_id             VARCHAR(128) NOT NULL,
  validity_windows_json TEXT,                  -- 完整窗口，供剪枝/展示
  valid_from_ms      BIGINT,
  valid_to_ms        BIGINT,
  time_kinds_json    TEXT,
  time_precision     VARCHAR(32),
  time_unknown       BOOLEAN NOT NULL DEFAULT FALSE,
  status             VARCHAR(32) NOT NULL,
  assertion_ids_json TEXT,
  fact_ids_json      TEXT,
  document_scoped    BOOLEAN NOT NULL DEFAULT FALSE,
  document_ids_json  TEXT,
  ontology_version   VARCHAR(128),
  contract_hash      VARCHAR(128),
  projection_version BIGINT NOT NULL,
  source_watermark   BIGINT NOT NULL DEFAULT 0,
  tombstone          BOOLEAN NOT NULL DEFAULT FALSE, -- 删除保留版本键，防止旧 upsert 复活
  projection_dirty   BOOLEAN NOT NULL DEFAULT FALSE, -- C 级后端失锁后置位；静默重建完成前禁止读该投影
  updated_at_ms      BIGINT NOT NULL,
  PRIMARY KEY (workspace_id, edge_id)
);
```

> `subject_entity_id/object_entity_id` 是二元快捷列；n 元关系以 `relation_assertion_participant` 为准，两者在同一事务维护。**身份角色（`SUBJECT`/`OBJECT`）必须单值**；辅助角色可多值（`ordinal` 区分）。

> `idempotency_key`、`event_key`、`fact_id + version_no` 都有数据库唯一约束兜底；应用层幂等只是快速路径，不作为唯一保证。

> `in_force_windows_json` 是物化缓存，`document_lifecycle_event` 是真相；重建/修复按事件重放重算窗口，`knownAsOf` 按 `recorded_at_ms` 过滤事件。`event_high_watermark` 记录已应用的最大 `sequence`。

> `first_in_force_ms/last_in_force_ms/current_window_*` 是从**当前**窗口派生的查询列，随窗口同一事务重算；不是真相，不参与快照/导出。**仅当 `knownAsOf == null`** 时，区间查询可先用 `first_in_force_ms < to AND (last_in_force_ms IS NULL OR last_in_force_ms > from)` 预筛，再解析完整窗口做精确相交。`knownAsOf != null` 时禁止使用这些列（后到的 `CORRECT` 会改写历史窗口），必须按事务可见事件重放筛选；如需预筛只能使用覆盖全部事件值的包络列，且未知时效文档放行。`LATEST_IN_FORCE` 的排序**不得**直接使用 `current_window_from_ms`（无写入时它会随笔查时钟失真）：候选先由 `documentScope + inForceAt(asOf)` 取交集，再按事件重放求出的、包含 `asOf` 的窗口起点倒序；派生列只允许做保守预筛（如 `last_in_force_ms < asOf` 时排除），不得决定最终结果。
>
> `status` 与 `validity_unknown` 也是**派生缓存**：随事件重放同一事务写回；是否现行一律由 `inForceAt(t)` 计算，不得用 `status` 过滤或替代窗口；两者不一致 → 审核项 `DOCUMENT_VALIDITY_INCONSISTENT`，不猜。

> 方言差异必须分别落 migration：MySQL 用 `BOOLEAN`/`JSON`/`BIGINT` + InnoDB，索引前缀长度按 `utf8mb4` 计算；PostgreSQL 用 `BOOLEAN`/`JSONB`/`BIGINT`/`DOUBLE PRECISION`，并沿用 workspace schema 迁移限制（`PostgresSchemaManager.java:53`）。每个 migration 需提供失败回滚/重入说明。

- 不在主表放 `VECTOR`；向量索引独立；
- 唯一约束/索引必须与六后端能力矩阵对齐；不支持唯一约束的后端用应用层 + 锁/幂等键。

### 9.3 图后端边字段

所有图后端统一边属性：

| 属性 | 类型 | 说明 |
|---|---|---|
| `relationType` | string | 谓词 identity |
| `directionality` | string | DIRECTED/UNDIRECTED/SYMMETRIC |
| `validityWindows` | list<map> 或 JSON string | 区间集合 |
| `validFromMs/validToMs` | long | 主窗口缓存（非权威，仅展示/粗筛） |
| `timeKinds` | list<string> | STATE/EVENT/PLAN/TIMELESS |
| `timePrecision` | string | 精度 |
| `timeUnknown` | boolean | 未知时间 |
| `status` | string | ACTIVE/CONFLICT/INACTIVE |
| `assertionIds` | list<string> | 活跃断言 |
| `documentScoped` | boolean | 是否继承文档时效（`DOCUMENT_*`） |
| `documentIds` | list<string> | 来源文档（可多份） |
| `ontologyVersion` | string | 版本 |
| `contractHash` | string | 契约 |
| `confidence` | double | 最近投影缓存（非权威，查询时按命中断言重算） |
| `attributes` | map/JSON | 最近投影缓存（非权威） |
| `attributeConflicts` | list<string> | 冲突键 |
| `description` | string | 最近投影摘要缓存（非权威；查询按命中断言重算） |
| `keywords` | string | 兼容 |
| `weight` | double | 兼容 |
| `sourceChunkIds` | list<string> | 证据 |
| `filePaths` | list<string> | 来源 |
| `projectionVersion` | long | 幂等 |
| `sourceWatermark` | long | 与 `projectionVersion` 组成远端条件写比较键 |
| `projectionDirty` | boolean | C 级失锁/静默重建期间置位；读取方必须绕过该投影 |
| `tombstone` | boolean | 删除墓碑，保留 `(sourceWatermark, projectionVersion)` 防止旧 upsert 复活 |
| `updatedAtMs` | long | 更新时间 |

**远端写入能力矩阵（首发）**：

| 级别 | 条件写 | 墓碑 | 读取可用性 | 保证 |
|---|---|---|---|---|
| A | 是 | 是 | 可用 | 旧版本永不覆盖新版本；失锁写者可能在新写落库前短暂可见，之后被覆盖 |
| B | 是 | 否 | 仅无删除谓词可用 | upsert 单调；一旦删除按 C 处理，不宣称删除可靠 |
| C | 否 | 否 | 失锁后永久绕过，除非完成进程级隔离**并取得远端请求排空证据**后重建 | 仅单写者；不承诺拒绝在途旧写 |

任何后端不得宣称“接管后所有旧写被拒绝”；时序查询一律以断言层重算，边只作展示缓存。

- **保持图原生边标签稳定**（如统一 `RELATION`），谓词放属性；避免动态边标签造成 schema/索引爆炸。
- 边身份：`edgeId = rel-md5(workspaceId, src, relationType, tgt)`（方向语义见 §5.1）；同一对端点、不同谓词是**不同物理边**，必须能独立 upsert/查找/删除。仅加 `relationType` 属性不自动保证这一点。
- 索引：`relationType`、`status`、`validFromMs/validToMs`、`ontologyVersion`；组合索引按后端能力。
- 六后端能力矩阵（**均为待验证**，以实施期集成测试为准，不通过能力检测不启用对应时间路径）：

| 后端 | 同端点多谓词物理边 | 方向 | 条件更新 | 删除定位 | 历史拓扑重建 | 备注 |
|---|---|---|---|---|---|---|
| Neo4j | 关系可重复，按 `edgeId` 属性区分 | 原生有向 | 支持（读改写/乐观锁属性） | 按 `edgeId` 精确删除 | 可（按端点扫描） | 参考实现；版本/索引能力未验证 |
| AGE | 关系可重复 | 原生有向 | 部分（Cypher 兼容性待测） | 按属性匹配删除 | 可（图查询） | PostgreSQL 扩展；JSON 属性与列表表达未验证 |
| Table | 关系表行，`(workspace_id, edge_id)` 唯一 | 列存储 | SQL 条件更新 | 主键删除 | 可（SQL） | 与断言表同库最简单 |
| Memgraph | 关系可重复 | 原生有向 | 支持（待测） | 按属性删除 | 可 | 内存型；持久化/重启未验证 |
| FalkorDB | 关系可重复 | 原生有向 | 部分（待测） | 按属性删除 | 部分 | 属性/索引限制未验证 |
| Nebula | 边类型 + rank；同端点多谓词需把 `edgeId` 放 rank 或属性并建索引 | 原生有向 | 不支持原子条件更新 → 单写者 + 版本表 | 按 rank/属性删 | 部分（需反向索引） | 现有写入固定边类型（`NebulaGraphStore.java:306`）；能力未验证 |
| ArcadeDB | 存在实现（`ArcadeGraphStore.java:11`） | 待验证 | 待验证 | 待验证 | 待验证 | **首发不在六后端范围**：temporal 请求返回 `TEMPORAL_UNSUPPORTED` |
| InMemory | 支持（内存 map） | 支持 | 单写者天然串行 | 直接删 | 支持 | 仅测试/演示；不作为生产能力声明 |

> 矩阵中的“支持”仅表示设计上需要的能力，不代表当前代码已具备；任何原子条件更新/唯一约束不成立的后端，必须降级为单写者 + 本地版本表，并显式返回能力标记。

### 9.4 向量元数据

边/断言向量 metadata：

```text
workspaceId, edgeId, assertionId, relationType, status, timeKind,
validFromMs, validToMs, timeUnknown, ontologyVersion, contractHash,
documentScoped, documentIds,
sourceChunkIds, embeddingModelVersion,
sourceWatermark, projectionVersion, tombstone
```

- 时间范围用 epoch millis；
- **条件写版本键**：`(sourceWatermark, projectionVersion)` 必须随向量记录持久化（`tombstone=true` 的记录同样保留该键）；若后端无法原子承载这两个字段，标记 `VECTOR_FENCING_UNSUPPORTED`，向量通道按 C 级处理（绕过，或进程级隔离 + 远端排空证明后重建），不得只依赖普通 `saveAll`；
- `relationType`/`ontologyVersion`/`contractHash` 等**不可变**字段可用 EQ/IN 前置；
- **`status` 不参与前置过滤**：它是随 link 变化的事务状态，`knownAsOf` 早于更正的查询里，当前 `SUPERSEDED` 的断言仍可能是合法事实；向量召回只做语义 topK（可按 `timeKind` 等不可变字段收窄），`status`/事务可见性/有效时间统一在断言层后置判定。若为性能保留 `status` 元数据，只能作为“当前查询”的提示，`knownAsOf != null` 时必须跳过；
- 时间范围按 L2/L3/L4 策略；历史查询若向量层无法保证候选完整，必须标 `recallGuarantee=NONE` 并允许精确回退；
- **向量元数据不写 `documentStatus`**：文档状态是派生值，写入会迫使状态变化时重建向量；查询时从文档时效层过滤；
- 向量记录与断言/边同生命周期；重建命令幂等。

### 9.5 快照与内容导出

- `SnapshotManifest`：
  - 当前 v1 legacy、v2 current：`SnapshotManifest.java:20`、`:22`
  - 目标 v3：增加 `temporalSchemaVersion`、`assertionCount`、`edgeCount`、`documentValidityCount`、`documentEventHighWatermark`、`contractHashes`、`outboxHighWatermark`；
  - 读取接受 v1/v2/v3；写 v3。
- `ContentExport`：
  - 当前 v1：`ContentExport.java:24`
  - 目标 v2：包含文档时效/生命周期事件/条款级窗口、断言、参与者、证据、边投影、ontologyVersion/contractHash；
  - 读取接受 v1/v2；v1 导入补 `timeUnknown` 断言与 `validityUnknown` 文档，旧关系默认 `ASSERTION_ONLY`；
  - 文档窗口派生查询列（`first_in_force_ms/last_in_force_ms/current_window_*`）不导出，导入/重建时按窗口重算；
  - 导出不包含密钥；证据原文按权限/配置脱敏。
- 文档级图快照（`DocumentGraphSnapshotStore`）：
  - 增加边时间字段、文档作用域字段与断言引用；
  - 记录文档时效快照/生命周期事件水位；不复制完整文档历史，文档时效由元数据库/内容导出承载；
  - 不复制完整历史到每个文档快照（体积）；历史由断言库/内容导出承载；
  - 断点续跑 checkpoint 记录 outbox 水位。

### 9.6 迁移步骤（切换用，不是长期双管线）

**M0 基线与能力检测**

- 冻结旧查询金样、旧 hash、旧快照/导出；
- 六后端能力矩阵；
- `czgjj-domain` 只读校验脚本。

**M1 加表/加字段（向后兼容）**

- 新增 `document_validity`/`document_lifecycle_event`/`document_provision_validity` 表；事件表带 `workspace_id`；条款表带 `provision_label`；
- 文档时效表加窗口派生查询列（`first_in_force_ms/last_in_force_ms/current_window_*`）及区间/最新索引；
- 断言表加 `validity_source`（默认 `ASSERTION_ONLY`）/快照/事件 ID 列；
- 新增断言/参与者/证据/outbox/投影表；断言表按查询需要建索引；
- 图边加可选属性；旧代码不读不报错；
- 向量 metadata 加可选字段。

**M2 预回填旧关系与文档时效（不切读、不冻结）**

- 读旧 `RelationRecord`；
- 谓词推断：
  - keywords 恰好命中一个本体关系类型 → 用它；
  - 多命中 → 取排序第一并标记 `unmatched/ambiguous`；
  - 无命中 → 用主 keyword identity，标 `legacy=true`；
- 方向：旧数据默认 `UNDIRECTED`，保持双向行为；
- 时间：`timeUnknown=true`，`recordedAt=迁移时间`；
- 文档时效：
  - 从现有文档元数据（发布日期/生效日期/文号/文件名）回填 `DocumentValidity`；
  - 能解析生效/废止 → 建窗口/事件，并在同一事务计算派生查询列；不能确定 → `validityUnknown=true`，派生列为空；
  - 有废止说明才建 `REPEAL` 事件；无证据不推断；日期未知的文档标 `validityUnknown`，进入审核；
- 旧断言默认 `validitySource=ASSERTION_ONLY`，不改变历史事实语义；不按文档有效期重算旧事实；
- 证据：旧 `sourceId/filePath` 映射到文档/切片（能映射则映射，否则只保留 source file）；
- 状态 ACTIVE；`legacyRelationId` 映射；
- 不自动制造时间，不自动解决基数冲突；冲突进入审核；
- **预回填只作加速，不作为最终一致性依据**：旧模型没有可靠的 `recorded/updated` 变更游标（`RelationRecord` 无这两个字段），不得假设水位能捕获全部变更/删除；
- 记录旧表**全量身份 + 内容快照**（关系 ID、文档 ID、参与者和描述摘要）；若旧路径允许物理删除，从 M2 起改为软删除或冻结删除；否则 M3 以最终快照对账处理删除：把消失的旧关系对应断言置为 `RETRACTED`（`endReason=LEGACY_SOURCE_MISSING`）并进入审核，不物理删除；只打审核标记不足以阻止其进入查询/投影；
- **此阶段不开放新读取**。

**M3 冻结旧写入 + 最终完整对账**

- 按 workspace 冻结旧写入（维护窗口或 workspace 级写锁）；冻结后旧路径不再接受新增/修改/删除；
- 读取冻结后的**最终旧侧快照**，与 M2 结果按身份（旧关系 ID / 文档 ID）逐条对账：
  - 新增：插入断言/文档；
  - 内容变化：追加新断言版本**并写 `assertion_supersede_link` 显式关闭受影响的旧版本**（同一 `supersede_op_id`），不原地覆盖；不得只追加不链接，否则旧版本会按 §5.3 作为并发佐证继续进入结果；
  - 删除：把对应断言置为 `RETRACTED`（`endReason=LEGACY_SOURCE_MISSING`），保留历史与证据供审计；默认查询与投影排除已撤回断言，**不得只打审核标记而让 ACTIVE 断言继续参与投影/答案**；
- 不依赖增量游标、不引入 CDC；M2 预回填只用于缩短冻结窗口；
- 回填完成后跑一致性校验：**逐身份**核对数量与内容（总数相等不能替代逐条核对）、边 ID 映射、时间未知标记、文档事件重放结果；
- 不做双写、不做双读；零停机切换不在首发承诺内（如确有需求，另行设计并单独评审）；
- 此阶段仅迁移窗口存在，不作为长期产品形态。

**M4 重建投影/向量 + 校验 + 原子切换**

- 按 workspace 重建谓词级边；
- 对 `DOCUMENT_*` 断言按 `DOCUMENT_ONLY` 重算继承窗口：生成新断言版本，不原地改旧断言；`ASSERTION_ONLY` 保持原样；
- 文档时效窗口按事件重放重算，校验窗口/事件/条款覆盖一致；同步重算 `first_in_force_ms/last_in_force_ms/current_window_*` 派生列；
- 校验生命周期一致性：事件重放得到的窗口、条款覆盖与派生列一致；断链/缺少依据进入审核，不伪造替代关系；
- 旧边标记 deprecated（不立即删）；
- 重建边/断言向量，**追平 outbox 至 0 未处理任务**；
- 校验边数、断言数、证据数、查询金样；
- 以上全部通过后，才**原子切换读取**到新断言/新边（配置开关 + 一次部署）；切换期间旧写入保持冻结。

**M5 解冻写入与清理**

- 确认新读路径稳定后解冻写入，写入走新事务路径；
- 旧边/旧映射保留只读审计期；
- 旧文档元数据字段保留只读；文档时效/生命周期事件不随迁移清理；
- 监控 outbox lag、投影失败、查询差异；
- 更新文档/API 默认；查询 API 默认无时间过滤，不改变旧请求行为。

**M6 回滚预案**

- 保留旧表/旧边直到验收；
- **解冻前**：可回滚到旧读路径，并解冻旧写入；新表数据保留（可作为下次迁移基线），不删除；
- **解冻后（已有新写入）**：不允许直接切回旧路径（会丢失新写入）；只能前滚修复，或从备份恢复并显式声明数据丢失范围；该选择必须由运维/负责人确认并审计；
- 回滚开关只用于迁移窗口，不长期保留；
- 回滚不删除断言（避免数据丢失）；
- 任何硬删除需显式 admin + 审计。

### 9.7 多版本与保留

- 断言 append-only；状态转换不删除；
- 文档时效、生命周期事件、条款级窗口与文档/断言同寿命永久保留；废止/替代不等于删除；
- 本体版本永久保留；无 TTL/定时清理；
- 归档代替删除；归档版本仍可读/可导出；
- 备份/恢复包含断言、证据、版本、outbox 水位；
- 数据量增长通过分区/冷存储/归档解决，不用删除版本。

---

## 10. RDF / OWL / SHACL

### 10.1 导出映射

| 本体/数据 | RDF 表达 |
|---|---|
| 实体类型 | `owl:Class`；父类 `rdfs:subClassOf` |
| 抽象类型 | `owl:Class` + 注释/自定义 `lg:abstract true`（不依赖 OWL 推理） |
| 关系类型 | `owl:ObjectProperty`；方向用 domain/range；对称 `owl:SymmetricProperty`；逆 `owl:inverseOf` |
| 属性 | `owl:DatatypeProperty`；类型 XSD；约束用 SHACL |
| 关系角色/n 元 | 断言节点 + `lg:hasParticipant` / `lg:role`；标准 reification，不用 RDF-star，保证可移植 |
| 断言 | `lg:Assertion` 节点；`prov:wasGeneratedBy`、`prov:used`、`prov:atTime`；证据指向 chunk/document |
| 文档时效 | `lg:Document` + `lg:documentType/documentNumber/issuer`；有效期用 `time:hasTime` + `time:ProperInterval`；现行状态 `lg:documentStatus` |
| 生命周期事件 | `prov:Activity` + `prov:atTime`（事务时间）+ `lg:effectiveAt`（有效时间）+ `lg:eventType`；依据文档 `prov:used` |
| 条款级时效 | `lg:Document` → `lg:provision` → `time:hasTime`；条款 ID 与 `lg:chunkId` 关联 |
| 可选 ELI | `eli:LegalResource`/`eli:is_realized_by` 作为可选映射，不引入依赖、不联网抓取；不启用时只输出 `lg:` 词表 |
| 有效时间 | OWL-Time：`time:hasTime`、`time:ProperInterval`、`time:Instant`、`time:beginning`、`time:end` |
| 事务时间 | PROV-O + 自定义 `lg:recordedAt/supersededAt/retractedAt` |
| 版本 | ontology version IRI + `owl:versionIRI`；断言带 `lg:ontologyVersion` |
| 证据 | `prov:wasDerivedFrom` 指向 chunk/文档；敏感原文默认不导出 |

### 10.2 SHACL 真实约束

当前所有实体属性一律 `sh:maxCount 1`：
- `OntologyRdfExporter.java:605`

首发范围（对应 §1.5）：只导出**本体结构约束 + 基本时间字段**；OWL restriction、复杂角色 shapes、实例/事件全面往返推迟。

目标：

- `sh:minCount` ← required/minCount；
- `sh:maxCount` ← maxCount；
- `sh:datatype` ← 属性类型；
- `sh:pattern` ← regex；
- `sh:in` ← enum；
- `sh:minInclusive/maxInclusive` ← 数值/日期范围；
- `sh:nodeKind` / `sh:class` ← 角色/domain/range；
- `sh:qualifiedValueShape` / `sh:qualifiedMinCount` ← 角色基数（受支持子集，**首发可选**）；
- 文档时效 shape：
  - `documentType` 必填；
  - **生效文档**：`inForceWindow` 至少一个，或 `validityUnknown=true`；**DRAFT** 且窗口为空是合法状态，shape 必须放行；
  - 窗口 `from < to`；`AMEND`/`REPEAL`/`SUPERSEDE`/`SUSPEND`/`RESUME`/`CORRECT` 事件必须有 `effectiveAt`（仅 `PUBLISH` 允许未知）；
  - 条款窗口默认落在文档窗口内；显式 `overrideDocumentWindow=true` 时允许超出，并在报告中标注；
- `sh:uniqueLang` 等不适用；**唯一性**不是标准 SHACL 核心约束，使用自定义 SPARQL constraint 或应用层校验，并在导出中明确标注“应用层执行”。

### 10.3 导入

当前导入器忽略 subclass/cardinality/`owl:imports`/SHACL：
- `OntologyRdfImporter.java:82`、`:1457`

目标（首发）：

- 支持核心子集：
  - `rdfs:subClassOf`（无环、父类存在）；
  - `owl:ObjectProperty` + domain/range；
  - `owl:inverseOf` / `owl:SymmetricProperty`；
  - SHACL `NodeShape/PropertyShape` 的 min/max/datatype/pattern/in/range/class；
  - 自定义 `lg:role`/`lg:cardinality`（本系统导出格式）；
  - 自定义 `lg:Document`/`lg:inForceWindow`/`lg:eventType`/`lg:documentStatus`（本系统导出格式）。
- **推迟**（明确返回 `UNSUPPORTED_CONSTRUCT`，不静默丢弃）：OWL restriction（`minCardinality/maxCardinality`）、复杂角色 shapes、实例/生命周期事件的完整往返。
- 不支持：
  - `owl:imports` 永不自动跟随；
  - 外部法规库/ELI IRI 只作为标识保留，不联网解析；
  - 复杂 OWL 公理、等价类、联合类、否定、传递闭包推理；
  - 任意 SHACL-SPARQL、外部 shape 引用。
- 导入产物是**草稿**，不分配版本、不自动应用；
- 导入报告包含：已映射、忽略、不支持、冲突、需要人工决策的项；
- 安全：限制文件大小/图规模/命名空间；禁止外部 fetch；XML/JSON-LD 安全设置沿用 Phase 2 的 RDF4J 5.3.2 约束。

### 10.4 往返与兼容

- 支持子集做 export→import→canonical 等价比对；
- 不支持的构造在报告中列出，不承诺无损；
- 旧 v1 本体导出/导入保持原行为；
- 新 v2 约束导出后，旧导入器会忽略新增约束 → 报告/版本提示，避免“以为导入了约束”；
- 不做 OWL DL 一致性推理；SHACL 校验在应用层执行，RDF 只是交换格式。

---

## 11. aiplatform 集成

### 11.1 后端改造

| 模块 | 改造 |
|---|---|
| 本体 DTO/服务 | 实体 parents/abstract/altLabels；关系 roles/direction/domain-range/cardinality/temporalProfile；属性约束；结构校验；版本 diff/breaking change |
| 本体版本 | 保持永久保留；新增 v2 schema 读写；版本 diff 展示新增字段；不自动清理 |
| 抽取契约 | 生成/预览 contractHash、JSON Schema、Prompt 摘要、校验规则；绑定到 KB/版本 |
| 文档时效 | `DocumentValidity`/生命周期事件/条款级窗口 DTO 与服务；发布/修订/废止/替代/暂停/恢复/更正；文档详情与 as-of 现行状态；缺失时效清单 |
| 知识库绑定 | pinned version；STRICT/PREFER/OPEN；temporal 能力检测；空库自动应用保持现状 |
| 查询 API | 透传 `TemporalQuerySpec`（含 `documentStatusFilter/documentSelection/documentSort/documentTypes/documentTopK`）；返回 `temporalFacts/temporal echo/documents`；旧请求不变；跨年比较由宿主发多次请求 |
| 图谱 API | 边谓词/角色/时间窗口/状态/断言 IDs/文档作用域；`asOf` 参数；冲突标记；分页 |
| 断言/审核 API | 断言历史、证据、supersede/retract、基数/时间/合并/文档时效冲突审核 |
| RDF | 导出 OWL-Time/PROV-O/SHACL；导入草稿/不支持报告；版本保留 |
| 管理 | 迁移状态、outbox lag、重建命令、能力矩阵、审计 |

### 11.2 前端页面

复用宿主壳层/菜单/路由，不画独立应用；企业级中性表面 + 小面积语义色；列表分页且分页器在视口内；原始 JSON 只放抽屉。

首发只做**时间查询、证据/状态展示、最小治理入口**；Bootstrap 提案工作台、契约预览、RDF/迁移完整工作台推迟（§1.5），首发以结构化 API/命令承载。

| 页面/区域 | 首发 | 功能 |
|---|---|---|
| 本体工作台 · 实体 | 是 | 继承树/父类多选、抽象标记、别名、继承属性来源、约束编辑 |
| 本体工作台 · 关系 | 是 | 角色表（名称/必填/数量/允许类型）、方向、domain/range、基数规则、时间画像、时效来源（`validitySource`/允许文档类型）、属性约束 |
| 本体工作台 · 差异/版本 | 是 | 新增字段 diff、breaking 标记、版本永久保留提示、RDF 导出 |
| Bootstrap 提案 | 否（推迟） | 继承/约束/时间画像/基数提案卡片：证据、confidence、冲突、接受/拒绝；不自动应用 |
| 抽取契约预览 | 否（推迟） | Schema/Prompt/校验摘要 + contractHash + 文档时效策略；只读 |
| 文档详情 · 时效 | 是 | 文档类型、发布机关、文号、版本、发布/生效/失效/废止、现行状态、生命周期时间线、条款级覆盖、关联文档（替代/被替代/修订） |
| 文档时效编辑 | 是 | 追加发布/修订/废止/替代/暂停/恢复/更正事件；生效时间 + 记录时间；依据文档必填；不删除历史 |
| 知识库 · 图谱 | 是 | as-of 时间控件、当前/历史切换、边详情抽屉：谓词、角色、时间轴、断言历史、证据、文档作用域/来源文档/“已废止”徽标、冲突/未知徽标 |
| 知识库 · 查询 | 是 | 时间过滤（as-of/范围/事务时间/未知策略）、文档查询（年度有效/最新现行/已废止）、文档状态过滤（现行/含已废止/全部）、解析回显（如“2024 年按年内有效解释”）、结果时间事实区、文档时效说明与引用有效性提示、完整性/截断提示 |
| 冲突审核 | 是（最小） | 基数/时间/合并/文档时效冲突队列（同一事项多份现行文件、条款窗口不一致、溯及既往）：diff、证据、supersede/retract/接受并存、审计 |
| RDF | 是（最小） | 导出范围（本体/实例/两者）、导入报告、不支持构造列表；完整映射工作台推迟 |
| 迁移/运维 | 是（最小） | 回填进度、文档时效覆盖率、缺失有效期清单、outbox lag、投影失败、重建按钮、能力矩阵；完整工作台推迟 |

交互要求：

- 时间控件默认“当前”；历史查询必须显式选择 as-of；
- 年度查询必须显示解析回显（区间起点/终点、时区、是“有效”还是“发布”）；不确定时允许用户切换“按发布/按有效”；
- “最新”按 `(jurisdiction, issuer, documentType)` 分组展示，不跨辖区自动选一个；并列/冲突用文字说明，不只靠颜色；无现行文档显示空状态，不用已废止文档凑数；
- 跨年比较不新增页面：智能体分别调用年度查询，比较结果在对话中呈现；页面只负责单次查询的时间控件与解析回显；
- 文档状态默认“现行”；查看已废止/被替代必须显式选择，并用文字 + 日期标注，不只靠颜色；
- 文档时效未知必须显式徽标与说明；有已知命中窗口时可显示“现行（部分时段未知）”并给出范围，完全无已知窗口或未知覆盖 `asOf` 时不得显示为“现行”；
- 文档生命周期时间线、条款级覆盖表可折叠/分页，不把整页撑长；
- 未知时间/冲突/过期用徽标与说明，不只靠颜色；
- 边详情默认结构化摘要，断言历史表可分页；
- 不把整页 reload 作为时间切换手段（可用局部加载）；
- 大列表分页；首屏可见分页器；
- 不修改无关页面视觉/交互。

### 11.3 API 示例

```http
POST /api/knowledge-bases/{kbId}/query
{
  "query": "2022 年张三在哪家公司任职？",
  "mode": "LOCAL",
  "temporal": {
    "asOf": "2022-06-01T00:00:00Z",
    "timeUnknownPolicy": "EXCLUDE",
    "includeSuperseded": false
  }
}
```

```http
POST /api/knowledge-bases/{kbId}/query
{
  "query": "2024 年的公积金提取政策有哪些？",
  "mode": "MIX",
  "temporal": {
    "from": "2024-01-01T00:00:00Z",
    "to": "2025-01-01T00:00:00Z",
    "documentStatusFilter": "IN_FORCE",
    "documentSort": "EFFECTIVE_FROM_DESC",
    "documentScope": {"topicKey": "公积金提取"},
    "documentTypes": ["LAW", "REGULATION", "POLICY"],
    "includeDocumentLifecycle": true
  }
}
```

```http
POST /api/knowledge-bases/{kbId}/query
{
  "query": "公积金最新政策",
  "mode": "MIX",
  "temporal": {
    "asOf": "2026-10-22T00:00:00Z",
    "documentStatusFilter": "IN_FORCE",
    "documentSelection": "LATEST_IN_FORCE",
    "documentSort": "EFFECTIVE_FROM_DESC",
    "documentScope": {"topicKey": "公积金提取"},
    "documentTypes": ["LAW", "REGULATION", "POLICY"],
    "documentTopK": 5
  }
}
```

```http
POST /api/knowledge-bases/{kbId}/query
{
  "query": "2023 年公积金提取政策有哪些？",
  "mode": "MIX",
  "temporal": {
    "from": "2023-01-01T00:00:00Z",
    "to": "2024-01-01T00:00:00Z",
    "documentStatusFilter": "IN_FORCE",
    "documentSort": "EFFECTIVE_FROM_DESC",
    "documentScope": {"topicKey": "公积金提取"},
    "documentTypes": ["LAW", "REGULATION", "POLICY"],
    "includeDocumentLifecycle": true
  }
}
```

> 跨年问题由宿主对 2023/2024/2025 各发一次上述请求，自行比较；不存在跨年变更接口或 `change` 字段。

```http
GET /api/knowledge-bases/{kbId}/graph?asOf=2022-06-01T00:00:00Z&timeAxis=VALID&includeConflicts=false
```

```http
GET /api/knowledge-bases/{kbId}/relations/{edgeId}/assertions?includeSuperseded=true
```

```http
POST /api/knowledge-bases/{kbId}/assertions/{assertionId}/supersede
{ "replacementAssertionId": "...", "reason": "..." }
```

```http
POST /api/knowledge-bases/{kbId}/assertions/{assertionId}/retract
{ "reason": "..." }
```

```http
GET /api/knowledge-bases/{kbId}/documents/{documentId}/validity?asOf=2024-06-01T00:00:00Z
```

```http
POST /api/knowledge-bases/{kbId}/documents/{documentId}/lifecycle-events
{
  "eventType": "REPEAL",
  "effectiveAt": "2024-06-01",
  "sourceDocumentId": "DOC-456",
  "reason": "新办法施行，旧办法废止"
}
```

```http
GET /api/knowledge-bases/{kbId}/documents?status=REPEALED&page=1&size=20
```

- 生命周期事件只追加，不提供修改/删除接口；更正走新事件；
- 文档时效查询返回 as-of 现行状态、窗口、状态来源与生命周期摘要；
- 旧接口保持兼容；新增字段可选；
- 所有治理动作记录操作者/理由/时间；
- 断言/证据权限与 chunk 一致；导出受同样权限约束。

### 11.4 集成约束

- 先识别并保留 aiplatform 未提交改动，不 reset/checkout 覆盖；
- 新 E2E 使用新 KB/workspace；旧 E2E 证据 KB 保留；
- `czgjj-domain` 只读：ACTIVE v1、versions `[1]`、hash 不变；
- 真实抽取使用 devnew3 配置库中的 DeepSeek 官方 API；密钥不回显/不落日志；
- 浏览器验证：本体编辑器、文档时效时间线/已废止标注、图谱时间轴、查询 as-of/年度区间/最新现行/文档状态过滤、解析回显、冲突审核、RDF 页面；el-table 幽灵按钮排除；分页可见性实测；
- 提交/推送按用户指令，不自动。

---

## 12. 评测与验收

### 12.1 数据集

1. **合成时间语料**：覆盖 STATE/EVENT/PLAN、开放式、未知、精度、时区、相对时间、更正/自然结束/撤回、n 元角色、基数冲突。
2. **领域固定切片**：沿用公积金固定切片/旧证据库，新增独立 temporal KB；不覆盖 `czgjj-domain`。
3. **迁移样本**：旧 v1 快照/内容导出、旧端点对边、无谓词/无时间数据。
4. **RDF 样本**：subclass/domain-range/cardinality/SHACL/OWL-Time/PROV；不支持构造报告样本。
5. **法规/政策时效语料**：现行、修订、废止、替代、暂停/恢复、溯及既往、条款级覆盖、多份并行文件、缺有效期、发布日期≠生效日期；含“已废止政策被当作现行”的负例、“文档废止但历史事实仍成立”的正例，以及“2024 年内有效”“最新现行”“最新发布 vs 最新生效”“跨辖区并列最新”查询样本。
6. **逐年政策语料**：2023 年实施办法生效、2024 年修订、2025 年发布但 2026 年生效、旧规被废止、2025 年新文件重复旧规则；用于验证逐年查询各自返回正确文档与生命周期，跨年比较由宿主完成，不作为服务端评测项。

### 12.2 指标

首发只保留 12 个门禁指标（其余诊断指标可内部记录，不进入验收）：

| 指标 | 定义 | 目标 |
|---|---|---|
| TemporalAnswerAccuracy | as-of/区间 QA 正确率 | ≥ 基线 + 明确提升 |
| StaleCitationRate | 引用事实在该 asOf 不成立的比例；**按断言作用域/文档作用域分别报告** | 严格查询 0；默认查询 ≤ 阈值 |
| YearPolicyScopeAccuracy | 年度查询命中窗口与年度区间相交、生效/废止日期标注正确 | 结构测试 100% |
| LatestPolicyAccuracy | “最新政策”在 `documentScope` 内返回组内当前现行且生效时间最新 | 严格查询 100% |
| InForceCitationAccuracy | 引用文档在 asOf 确实现行；**只统计 `documentScoped=true`（`DOCUMENT_*`）的引用**，`ASSERTION_ONLY` 引用已废止来源不算错误 | 严格查询 100% |
| RetroactiveCorrectionAccuracy | 溯及既往后 `asOf` 与 `knownAsOf` 结果正确 | 结构测试 100% |
| VersionChainCorrectness | 更正/替代链完整、同一 `factId` 版本可复现、修订/废止传播正确 | 100%（结构测试） |
| CardinalityConflictPrecision/Recall | 基数冲突识别（按事实计，不按证据计） | 精确率优先，误报进审核 |
| TemporalAnnotationRate | 分两项报告：“有时间事实的标注率”与“文档有效期可判定率（unknown 单独计）”；unknown 不被算作已覆盖 | 标注率按 REQUIRED 统计；可判定率单独阈值 |
| TimeUnknownLeakRate | 严格 as-of 混入未知时间事实 | 0 |
| TemporalHallucinationRate | 模型编造时间/区间 | 严格门禁 |
| ProjectionRecoveryCorrectness | 崩溃/租约过期/重建后边、窗口、属性与断言一致 | 100%（故障注入测试） |

运维 SLO（不作为正确性指标，但不达标即阻塞发布）：`OutboxLag` p95 < 1 分钟、`QueryP95Overhead` ≤ 20–25%、`IngestP95Overhead` ≤ 15–20%、`OntologyHashStability` 100%。

### 12.3 验收门禁

1. **非时间回归**：`temporal=none` 时，确定性查询金样与改造前一致；延迟开销在阈值内。
2. **czgjj-domain 不变**：ACTIVE v1、versions `[1]`、hash 一致；测试结束复核。
3. **边身份**：
   - A→B 与 B→A（DIRECTED）不同；
   - 同端点两个谓词不同；
   - SYMMETRIC 归一化；
   - 旧 ID 可解析。
4. **时间语义**：as-of/knownAsOf/自然结束/更正/撤回/EVENT/未知/精度/时区全部单测 + 集成测试；必含反例：旧版本覆盖查询时间、新版本不覆盖时，`asOf=t` 且 `knownAsOf=now` **不得**返回已被更正的旧版本；`includeSuperseded=true` 只进审计区，不参与事实融合。
5. **基数**：按 `factGroupId`（alias 快照下确定性计算）计不同事实；同事实多来源不冲突；`perTimePoint` 两种语义均有测试；并发首次插入只有一个提交成功（锁键用规范 ID，合并前 `A`/`B` 并发也只有一个成功）；**准入必须在取得 `alias_version` 共享锁后做当前读**——请求早于 `A→B` 提交、加锁晚于合并提交时，两个事务必须看到同一规范视图且只有一个通过，冻结 `queryStartedAt` 快照的实现视为失败；锁后基数检查必须看到等待期间已提交的事实（或使用 `SERIALIZABLE` + 重试）；alias 变更与准入互斥；一个角色多参与者按 `ordinal` 保存。
6. **过滤**：任何结果不含 asOf 窗口外事实；严格查询 TimeUnknownLeak=0；结果不足不放宽；`TemporalGraphView` 覆盖邻接/度数/逐跳扩展，含“两端有效、中间过期”与“当前不存在、历史存在”两条路径。
7. **六后端**：同一契约测试集全部通过；能力不支持显式报错；ArcadeDB 明确返回 `TEMPORAL_UNSUPPORTED`；内存实现仅测试用途，不作为交付门禁。
8. **RDF**：首发子集往返；SHACL 约束真实导出；不支持报告完整。
9. **迁移**：旧快照/导出可导入；旧 ID 映射；冻结写入 → 最终快照**逐身份/内容对账（含删除）** → 变化写显式 supersede link、删除置 `RETRACTED`（不参与查询/投影）→ 重建投影/向量并追平 outbox → 校验 → 原子切换 → 解冻；不依赖增量游标/CDC；解冻前可回滚，解冻后只前滚；无迁移期双读/双写分支。
10. **UI**：本体编辑器、图谱时间轴、查询时间控件、冲突审核、RDF 页面浏览器实测；分页/首屏可见。
11. **性能/outbox**：达到阈值；租约过期可被重新认领；死信不被认领；`next_attempt_at` 退避生效；故障注入覆盖“校验后暂停再接管”“外部请求在途时失锁”“删除后旧 upsert 晚到”“C 级重建期间延迟落地”；A/B/C 级分别验证条件写单调、墓碑、**B 级遇删除即降级且不得自动恢复读取**、C 级仅在进程隔离且取得远端请求排空证据后静默重建（无排空证据则保持绕过）；不得断言“接管后所有旧写被拒绝”；rebuild 幂等。
12. **安全**：密钥不回显；断言/证据权限；RDF 导出范围；`owl:imports` 不抓取。
13. **文档时效**：发布/修订/废止/替代/暂停/恢复/更正全链路；连续 CORRECT 依次累计应用（C1 改起点、C2 改结束都生效）；条款基线/SUSPEND-only/override 事件可独立重建；override 从更正物化后的事件读取；自然结束上界不被 REPEAL 扩大；起点未知但 `effectiveTo` 已知时暂停/恢复得到 `[resume, effectiveTo)` 且 `validityUnknown=true`；重复 `PUBLISH` 基线按**物化前原始记录顺序**的最早一条归约并产生审核项（后到的未知基线不得覆盖 `pendingEnd` 或污染 `validityUnknown`；CORRECT 补齐起点不改变基线身份；混合有日期/未知基线按 §5.7.3 规范化）；事件可独立重建窗口（含“有效期 5 年”与无日期记录）；`DOCUMENT_*` 继承正确（首发仅 `DOCUMENT_ONLY`）；`ASSERTION_ONLY` 不受文档状态影响；已废止文档在默认查询中零泄漏；无定时任务/TTL；文档与断言永久保留；旧数据回填为 `validityUnknown`/`ASSERTION_ONLY`。
14. **政策查询语义**：年度区间按窗口相交；最新在 `documentScope` 内按组内**已知命中窗口起点**排序（`validityUnknown` 不降权、不改变淘汰；有已知命中窗口者不计入 `scopeUnknownValidityDocumentCount`）；无 `documentScope` 时 `SCOPE_REQUIRED`；`LATEST_IN_FORCE+from/to` 被拒绝；显式 temporal 参数按组优先、解析器不生成互斥组合、默认值在解析后填充；无现行文档明确空状态；并列/冲突保留；发布时间不冒充生效时间；`asOf` 与 `from/to` 互斥校验通过；历史 `knownAsOf` 查询不经当前派生列/当前 status 预筛。
15. **工作区隔离**：两个 workspace 使用相同 `documentId`/端点/谓词时，断言、文档、事件、outbox、投影互不干扰；所有 SPI 调用均带 workspace。
16. **完整性**：`documentCandidatesComplete/truncated/truncationReasons/unknownExcluded/scopeUnknownValidityDocumentCount/applicabilityUndetermined` 在 topK 截断、L3 召回、Prompt 预算截断、未知时效文档四种场景下如实返回；**区间/年度查询按 §8.7 统一条件 `计入 = validityUnknown && 无已知窗口命中本次查询 && (T0 为空 || from<T0)` 计数**（必含五例：①未知起点 + `SUSPEND 2024`/`RESUME 2025`，查 2023 年度必须计 1，不得因执行时刻落在当前窗口而计 0；②未知起点 + `SUSPEND 2022`/`RESUME 2025`，查 2023 年度必须计 0（确定的暂停期，不得因“仅最终结束之后可排除”而误计）；③同上但 `RESUME` 后窗口开放，仍计 0；④查 2021 年度（暂停之前、起点仍未知）必须计 1；⑤`T0` 之后、查询区间与恢复窗口相交时必须计 0，且不被随后出现的 `asOf<T0` 类条件重新计入）；年度查询不得把不完整候选或不可判定时效当“确实没有”。
17. **投影恢复**：outbox 租约过期/进程崩溃/旧事件晚到/版本冲突四类故障注入后，边与断言一致；自然到期不删边，当前视图按读取时间过滤。
18. **历史不可改写**：实体合并不 UPDATE 旧断言参与者；新写入保留原始实体 ID；`factGroupId` 按 alias 快照确定性计算（不持久化映射），连续合并 `A→B→C` 与部分撤销后仍正确；合并后 `A R X`/`B R X` 归组时每条 hit 保留源 `factId`/参与者/属性；撤销 alias 后分组自然回退、证据归属不丢；基数锁键使用规范 ID、与 alias 变更互斥且基于锁后当前读；`knownAsOf` 能复现合并前身份；同跨度数值更正生成新版本而非被幂等丢弃；迁移撤回使用 `endReason=LEGACY_SOURCE_MISSING` 且可由权威枚举解析。

### 12.4 测试分层

- 单元：时间区间、基数作用域、边 ID、schema 展开、hash/codec、诊断排序。
- 契约金样：Prompt/Schema/Validator/contractHash。
- 属性测试：随机区间/角色/精度，验证半开区间、精度桶与冲突。
- 文档时效：窗口计算、暂停/恢复、条款覆盖、溯及既往、缺元数据、多文档并行、`DOCUMENT_*` 继承与 `ASSERTION_ONLY` 隔离。
- 政策查询：年度区间、最新现行、发布 vs 生效、跨辖区分组、无现行文档、并列/冲突、解析回显。
- 存储契约：六后端同一套 CRUD/过滤/投影测试；年度/最新/文档状态过滤在元数据库契约测试中覆盖，不要求图后端实现。
- 迁移：v1 快照/导出 → v3/v2；文档时效回填；回滚。
- RDF：往返、SHACL、unsupported。
- E2E：真实 DeepSeek 抽取 + 新 KB；断言/边/查询/UI；年度区间与“最新现行”政策查询；逐年查询（2023/2024/2025）各自返回正确文档，供宿主比较。
- 回归：旧查询、旧本体、旧 KB；`czgjj-domain` 只读校验。

---

## 13. 实施顺序与工作量

> 以下是**依赖顺序**，不是阶段裁剪；所有工作共同构成目标态。工作量按 1 人周粗估，实际受六后端/UI 联调影响。

| # | 工作流 | 主要交付 | 依赖 | 估算 |
|---|---|---|---|---|
| 0 | 基线与兼容护栏 | 旧查询金样、旧 hash、旧快照/导出、六后端能力矩阵、czgjj-domain 只读校验、双 workspace 隔离样本 | — | 1–2 |
| 1 | 本体契约 v2 | 实体继承/抽象/别名；关系角色/方向/domain-range/基数/时间画像；属性约束；结构校验；schema 展开；codec v2 条件写入；治理 diff/hash/breaking change | 0 | 4–6 |
| 1b | 文档时效领域模型 | `DocumentValidity`/生命周期事件 reducer/条款级模型；事件重放与窗口重建；`validitySource` 语义（仅 `ASSERTION_ONLY`/`DOCUMENT_ONLY`）；单测 | 0,1 | 1–2 |
| 2 | 统一抽取契约与断言 DTO | `OntologyExtractionContract`；JSON Schema/Prompt/Validator 同源；`ExtractedAssertion`；时间归一化；证据；STRICT/PREFER/OPEN | 1 | 4–6 |
| 3 | 断言存储与投影 | 断言/参与者/证据/outbox/投影表（workspace 复合键）；事务作用域 SPI；谓词级边身份；幂等投影；租约/并发准入；表后端参考实现；快照/导出 v3/v2 | 1,2 | 6–8 |
| 4 | 六后端边改造 | 边字段/索引/CRUD/邻接/度数/路径；`TemporalGraphView` 与 OneShot/快捷路径接线；loadRelation 兼容；边/断言向量 metadata；能力检测 | 3 | 4–6 |
| 5 | 时间查询 | `TemporalQuerySpec` + 真值表；时间解析；四通道；文档状态/年度区间/最新现行/`documentScope`；过滤先于排序；L1–L4 ANN；完整性标记；结果/Prompt 渲染 | 3,4,1b | 5–7 |
| 6 | 融合/冲突/治理动作 | 实体合并 alias map/预览；基数冲突审核；supersede/retract API；删除语义 | 3,5 | 2–3 |
| 7 | RDF/SHACL（首发子集） | OWL-Time/PROV-O 基本映射；文档时效/事件映射；SHACL 真实约束；导入子集/不支持报告；往返测试 | 1,3,1b | 1–2 |
| 8 | aiplatform 后端/UI | 本体编辑器扩展；图谱时间轴；查询时间控件与完整性提示；最小冲突审核；E2E | 1–7 | 3–5 |
| 9 | 评测与加固 | 数据集/12 指标/门禁；工作区隔离；故障注入/投影恢复；性能/outbox；发布说明；迁移切换与回填验证 | 0–8 | 4–6 |

**合计粗估：** **35–53 人周**（按各流估算累加）。  
**单轨关键路径：** 0 → 1 → 2 → 3 → 4 → 5 → 6 → 8 → 9，按表中估算累计约 **33–49 周**（这是依赖顺序的保守值，不含并行）。  
**2–3 人并行：** 通过拆分各流的可交付子集（如六后端并行、1b 先交领域模型、7 与 4/5 并行、9 随流持续），可把日历时间压到约 **26–36 周**；这是乐观估计，**不构成承诺**，六后端 parity、UI 联调、迁移/故障恢复是长尾。若只做单后端参考实现可显著缩短，但目标态要求六后端一致。

**可并行：** 0 与 1 的探索；1b 在 1 之后与 2/3 并行；2 与 3 的存储 SPI 草案；7 在 1/3 稳定后并行；9 随各流持续。1b 的“迁移回填、查询/UI/RDF 接线”分别归入 3/5/7/8，**不重复计入**。

**每个流的完成定义：**

- 有单测/集成测试 + 金样 + 文档；
- 六后端或明确能力声明；
- 旧数据/旧 API 兼容测试；
- `czgjj-domain` 不变；
- 指标入评测报告；
- 无未处理 TODO/占位实现。

---

## 14. 风险、已定决策、待确认项

### 14.1 风险与缓解

| 风险 | 影响 | 缓解 |
|---|---|---|
| 边 ID 迁移破坏外部引用/书签/API | 高 | `legacyRelationId` 映射；旧 ID 可解析；冻结写入 + 原子切换；文档/版本说明 |
| 同端点多谓词导致边数/度数上升 | 中 | 度数按“不同邻居”口径校准；UI 按端点对分组谓词；评测排序 |
| 关系类型抽取歧义 | 高 | 契约强制 `relationType`；STRICT 拒绝；PREFER/OPEN 诊断+审核 |
| 时间抽取幻觉 | 高 | 表达+证据必填；Java 归一化；未知策略；评测门禁 |
| 文档时效与事实时效混淆 | 高 | 默认 `ASSERTION_ONLY`；仅显式 `DOCUMENT_*` 继承；结果分开展示文档状态与事实状态 |
| “最新”被理解为发布时间最新 | 中 | 显式 `LATEST_IN_FORCE` 规则；按 `effectiveFrom` 排序；`timeInterpretation` 回显；`publishedAt` 只作元数据 |
| “最新”跨事项淘汰现行文件 | 高 | 先 `documentScope` 限定事项/政策族，再组内取最新；缺范围返回 `SCOPE_REQUIRED`；较早仍现行文件放入 `relatedInForceDocumentIds` |
| 年度查询把“发布”当“有效” | 中 | 默认按年内有效；原文含“发布/印发/出台”才用 `publishedAt`；回显 `timeInterpretation` |
| 跨年比较依赖宿主多次查询，可能漏年/口径不一致 | 中 | 逐年查询模板 + `timeInterpretation` + 完整性标记；候选不完整时禁止断言“未变化”；服务端不合成变化 |
| 跨辖区/多份现行文件被强行选一个“最新” | 中 | 按 `(jurisdiction, issuer, documentType)` 分组；并列/冲突保留并审核；不做法律层级裁决 |
| 废止/修订未传播到断言 | 高 | 生命周期事件 + 新断言版本 + outbox；修订/废止传播测试 100% |
| 多份现行文件冲突 | 中 | 保留双方断言 + CONFLICT + 人工审核；不做自动法律裁决 |
| 文档缺生效/废止日期 | 中 | `validityUnknown` + 审核清单；不猜测、不用发布日期代替 |
| 溯及既往改写历史 | 高 | 双时间；新版本 + `CORRECT` 事件；旧版本保留；`knownAsOf` 可复现 |
| 条款级时效复杂 | 中 | 文档级为默认，条款级显式覆盖；UI 先文档级 + 覆盖表 |
| 外部法规库不可用/变更 | 中 | 不依赖外部抓取；宿主导入为准；记录来源与导入时间 |
| 基数误判 | 中 | 显式 keyRoles；按 `factGroupId` 计；`perTimePoint` 两态；数据库守卫行/可重试序列化；默认审核 |
| 跨库一致性 | 高 | outbox + 租约 + 幂等投影 + 条件更新/版本表 + 重试/重建；能力门禁 |
| 六后端行为漂移 | 高 | 共享契约测试；表后端参考实现；逐后端能力矩阵（全部待验证） |
| 向量时间过滤能力不足 | 中 | L1–L4 策略；断言通道精确回退；不放宽过滤；完整性标记 |
| 快照/导出兼容 | 中 | v3/v2 读旧；迁移金样；回滚预案 |
| 本体 hash 漂移 | 高 | 条件 v2；v1 canonical 字节不变；冻结测试 |
| 历史版本存储增长 | 中 | 归档/冷存储/分区；不删除；宿主容量规划 |
| n 元角色复杂 | 中 | 模型支持参与者 + 单值身份角色；辅助角色可多值；UI 分期展示但不裁剪模型 |
| 实体合并重写边 | 高 | alias map 解析 + 新投影边 + 审计；禁止 UPDATE 历史参与者；不自动处理冲突 |
| 敏感证据泄露 | 高 | 权限继承 chunk；RDF 默认不导出原文；导出范围控制 |
| 性能下降 | 中 | 索引/分页/异步投影；p95 门禁；可回退查询路径 |
| DeepSeek 不可用/限流 | 中 | 重试/超时/缓存；确定性测试不依赖在线模型 |

### 14.2 已定决策

1. 边身份采用谓词级（方案 B），拒绝断言级（C）；`edgeId=rel-md5(workspaceId, src, relationType, tgt)`。
2. 三层模型：本体契约 → 断言 → 边投影。
3. 边只存稳定引用与完整窗口；当前摘要（属性/描述/主窗口）**不作为权威**，最多保留非权威投影缓存，读取时由命中断言现算；历史由断言重建。
4. 双时间；先按 `knownAsOf ?? queryStartedAt` 选事务可见版本，再判有效时间；自然结束与更正分离；关闭也追加新版本。
5. 逻辑事实 `factId` + `versionNo`；多窗口是同一事实的多个版本；基数按 `factGroupId` 计（未合并时等于 `factId`；合并后按 alias 快照确定性计算，不物化映射），不按证据/来源计。
6. 查询不新增 `QueryMode`；`TemporalQuerySpec` 正交。
7. 过滤先于排序；绝不放宽时间过滤凑 topK。
8. 统一抽取契约；Prompt/Schema/Validator 同源。
9. 本体 schemaVersion 条件升级，旧 hash 不变。
10. 本体版本永久保留，无 TTL/prune；archive 代替硬删除。
11. Bootstrap/RDF 导入只产草稿，不自动应用/不分配版本。
12. 不做完整 OWL DL/通用规则引擎；只做受支持子集；OWL restriction/复杂角色 shapes/实例事件全面往返推迟。
13. RDF 采用标准 reification（非 RDF-star）保证可移植。
14. 图边标签稳定，谓词作为属性，避免动态标签爆炸。
15. 时间能力按后端能力门禁；不支持显式报错，不静默降级；ArcadeDB 首发返回 `TEMPORAL_UNSUPPORTED`；InMemory 仅测试/演示可用，不作为生产能力。
16. 文档时效独立于事实时效；默认 `ASSERTION_ONLY`，只有显式 `DOCUMENT_*` 谓词继承；首发仅实现 `ASSERTION_ONLY` + `DOCUMENT_ONLY`。
17. 文档生命周期事件 append-only；废止/修订/替代不删除文档/断言，生成新断言版本；事件必须能独立重建窗口（含 `effectiveTo/correctsEventId/corrections`）。
18. 文档时效不是定时任务：`inForceAt(t)` 纯函数派生；无 TTL/删除；文档与断言永久保留。
19. 不做法律效力裁决/外部法规库同步；多份现行文件冲突默认人工审核。
20. 文档时效范围查询按窗口与 `[from,to)` 相交；`asOf` 与 `from/to` 互斥。
21. “最新政策” = 先在 `documentScope` 内限定事项/政策族，再取当前现行 + 组内生效窗口起点最新；不按发布时间/向量相似度/法律层级。
22. 文档/政策查询意图显式解析并回显；普通事实问题中的“最新”不自动变成时间过滤。
23. 跨年“变化”不做服务端变更分析：宿主按年各查一次（年度有效区间），自行比较；服务端不新增 `change` 参数/变更视图/净差异/归因，也不设变更真相表。
24. **工作区隔离是硬契约**：所有业务键、复合主键、SPI 参数、outbox 分区都含 `workspaceId`；不假设文档 ID 跨工作区唯一。
25. **时间图视图统一入口**：邻接/度数/逐跳扩展/OneShot 全部走 `TemporalGraphView`；历史拓扑由断言重建，不支持时显式报错。
26. **查询完整性是一等输出**：候选总数/返回数/是否完整/截断原因/未知排除数/时效未知文档数必须返回；不完整或 `applicabilityUndetermined=true` 时禁止断言“未发现变化/不存在适用政策”。
27. 写路径并发准入使用数据库守卫行或可重试序列化；幂等键/event key/版本号有数据库唯一约束兜底。
28. 实体合并通过 alias map 快照解析，不原地改写历史断言参与者；撤销写 `revoked_at` 终止映射，不用反向映射；禁止环；查询先反查原始 ID 再做历史邻接；`factGroupId` 与基数锁键都在同一快照下计算，与 alias 变更互斥；`knownAsOf` 可复现合并前身份。
29. 首发收缩项（Bootstrap/契约预览工作台、FALLBACK/CLIPPED、开放式冲突发现、完整 RDF 互操作、完整 UI 工作台、全量指标）见 §1.5，均有触发条件与简化风险。

### 14.3 待宿主/产品确认（有推荐默认，不阻塞技术设计）

| 项 | 推荐默认 | 影响 |
|---|---|---|
| UI 默认时间视角 | 当前有效；历史需显式 as-of | 交互与 Prompt |
| 撤回断言保留期 | 永久保留；隐私硬删除走 admin+审计 | 存储/合规 |
| STRICT 必填属性缺失 | 拒绝记录 | 抽取质量/召回 |
| 默认时区 | KB 时区；存储 UTC | 日期边界 |
| 当前查询是否显示未来 PLAN | 默认不显示；as-of 未来时显示 | 查询语义 |
| n 元关系 UI 展示深度 | 模型/存储全支持；UI 先时间轴+参与者表 | 工作量 |
| 图-only 部署断言库 | 要求元数据库，或提供图实现；不支持则禁时间能力 | 部署 |
| 文档时效缺失时的默认 | 标 `validityUnknown` + 审核；不阻断入库 | 数据质量 |
| 新 `DOCUMENT_*` 谓词的默认 `validitySource` | `DOCUMENT_ONLY`；`FALLBACK`/`CLIPPED` 首发返回不支持，出现真实样本后再启用 | 语义 |
| 条款级 UI 深度 | 文档级 + 条款覆盖表；不做全文/条款 diff | 工作量 |
| “最新”分组键 | 先 `documentScope`（`documentFamilyId`/`topicKey`），再组内按 `(jurisdiction, issuer, documentType)`；宿主可覆盖 | 结果分组/排序 |
| `documentScope` 缺失 | 返回 `SCOPE_REQUIRED`，不猜测事项，不降级为全库最新 | 查询语义 |
| 年度结果完整性 | 默认 `APPROXIMATE` + 完整性标记；需要“确实没有”结论时请求 `EXACT_CANDIDATES` | 查询语义/延迟 |
| “2024 年”歧义 | 默认年内有效；明确“发布/印发”时按 `publishedAt` | 解析/评测 |
| 自然到期 vs 废止 | 无 REPEAL/SUPERSEDE 事件的窗口结束标 `ENDED(derived)`，不写废止 | 标签/合规 |
| 跨年比较归属 | 宿主智能体逐年查询后自行比较；服务端不合成变化、不存变更视图 | 产品交互 |
| 可选 ELI 映射 | 不默认启用；按宿主需要 | 互操作 |
| 已废止文档保留期 | 永久保留；不删除 | 合规/存储 |
| 实体自身时间有效性 | 本计划不做，预留扩展点 | 范围 |

---

## 15. 附录

### 15.1 关键类型草案

> 本节是**权威类型定义**；正文 §5/§8/§9 中的 record 片段仅为说明，字段以本节为准。

```java
enum Directionality { DIRECTED, UNDIRECTED, SYMMETRIC }
enum TimeKind { STATE, EVENT, PLAN, TIMELESS, UNKNOWN }
enum TimePrecision { YEAR, MONTH, DAY, HOUR, MINUTE, SECOND, UNKNOWN }
enum AssertionStatus { ACTIVE, SUPERSEDED, RETRACTED }
enum EndReason { NATURAL, CORRECTION, RETRACTION, LEGACY_SOURCE_MISSING }
// LEGACY_SOURCE_MISSING：迁移对账发现源关系已消失时用于撤回（§9.6）；与 RETRACTION 同样排除出默认查询
enum EdgeStatus { ACTIVE, CONFLICT, INACTIVE }
enum ProjectionState { PENDING, PROJECTED, FAILED }
enum TimeUnknownPolicy { INCLUDE, EXCLUDE, REQUIRE }
enum TimeAxis { VALID, TRANSACTION, BOTH }
enum TemporalFallback { NONE, EXPAND_HOPS, CHUNK_ONLY }
enum TemporalProfileKind { STATE_WINDOW, EVENT_BUCKET, PLAN_WINDOW, TIMELESS }
enum DocumentType { LAW, REGULATION, POLICY, CONTRACT, STANDARD, REPORT, OTHER }
enum DocumentStatus { DRAFT, EFFECTIVE, SUSPENDED, REPEALED, SUPERSEDED, UNKNOWN }
enum DocumentEventType { PUBLISH, AMEND, REPEAL, SUPERSEDE, SUSPEND, RESUME, CORRECT }
enum ValiditySource { ASSERTION_ONLY, DOCUMENT_ONLY, DOCUMENT_FALLBACK, DOCUMENT_CLIPPED }
// 首发仅 ASSERTION_ONLY / DOCUMENT_ONLY 可用；其余写入返回 UNSUPPORTED_VALIDITY_SOURCE
enum DocumentStatusFilter { IN_FORCE, REPEALED, ANY }
enum DocumentSelection { ALL, LATEST_IN_FORCE }
enum DocumentSort { RELEVANCE, EFFECTIVE_FROM_DESC, EFFECTIVE_FROM_ASC }
enum MissingValidityBehavior { UNKNOWN, REVIEW, REJECT }
enum CompletenessPolicy { EXACT_CANDIDATES, APPROXIMATE }
enum RecallGuarantee { NONE, CANDIDATES_COMPLETE }
```

```java
record TimeInterval(Instant from, Instant to, TimePrecision precision) {}  // 恒为半开；EVENT 用精度桶表达

record AssertionParticipant(String role, String entityId, int ordinal, String entityType) {}

record AssertionEvidence(
    String chunkId, String documentId, String quote,
    int startOffset, int endOffset, double confidence, String sourceFile
) {}

record EventCorrection(String field, String oldValueJson, String newValueJson) {}

record DocumentLifecycleEvent(
    String eventId, String workspaceId, String documentId,
    long sequence, String eventKey, DocumentEventType eventType,
    Instant effectiveAt, Instant effectiveTo, Instant recordedAt,
    TimePrecision precision, String sourceDocumentId,
    String targetProvisionId, boolean overrideDocumentWindow, String correctsEventId,
    List<EventCorrection> corrections, boolean validityUnknown,
    String reason, String operator
) {}

record DocumentProvisionValidity(
    String workspaceId, String documentId, String provisionId, String provisionLabel, String chunkId,
    List<TimeInterval> inForceWindows, TimePrecision precision,
    String timeZone, boolean validityUnknown, boolean overrideDocumentWindow,
    String sourceEventId
) {}

record DocumentValidity(
    String workspaceId, String documentId, String documentFamilyId, String topicKey,
    DocumentType documentType,
    String title, String issuer, String jurisdiction, String documentNumber,
    String versionLabel, Instant publishedAt,
    List<TimeInterval> inForceWindows, TimePrecision precision, String timeZone,
    boolean validityUnknown, DocumentStatus status, long eventHighWatermark,
    String supersedesDocumentId, String supersededByDocumentId,
    List<String> amendsDocumentIds, String sourceChunkId
    // 注意：不再内嵌 lifecycleEvents；事件由 store.events(...) 读取
) {}

record DocumentValiditySnapshot(
    String documentId, List<TimeInterval> inForceWindows,
    TimePrecision precision, String timeZone, boolean validityUnknown,
    String documentLifecycleEventId, Instant capturedAt
) {}

record TemporalProfile(
    TemporalProfileKind kind,          // 唯一决定 allowedKinds/defaultKind/validToSemantics/futurePlanAllowed
    ValidityRequirement validity,
    TimePrecision defaultPrecision,
    boolean openEndedAllowed, boolean unknownAllowed,
    ValiditySource validitySource, Set<DocumentType> documentTypes
) {
    // 派生访问值：不参与序列化，不允许调用方覆盖
    Set<TimeKind> allowedKinds() {
        return switch (kind) {
            case STATE_WINDOW -> Set.of(TimeKind.STATE);
            case EVENT_BUCKET -> Set.of(TimeKind.EVENT);
            case PLAN_WINDOW  -> Set.of(TimeKind.PLAN, TimeKind.STATE);
            case TIMELESS     -> Set.of(TimeKind.TIMELESS);
        };
    }
    TimeKind defaultKind() { return kind == TemporalProfileKind.PLAN_WINDOW ? TimeKind.PLAN : allowedKinds().iterator().next(); }
    boolean futurePlanAllowed() { return kind == TemporalProfileKind.PLAN_WINDOW; }
}

record DocumentValidityPolicy(
    boolean requireDocumentMetadata, ValiditySource defaultValiditySource,
    Set<DocumentType> allowedDocumentTypes, MissingValidityBehavior missingBehavior
) {}

record DocumentScope(
    String documentFamilyId, String topicKey, Set<String> provisionKeys
) {}

record RelationAssertion(
    String assertionId, String factId, int versionNo,
    String idempotencyKey, String workspaceId,
    String ontologyVersion, String contractHash,
    String relationType, Directionality directionality,
    List<AssertionParticipant> participants,
    Instant validFrom, Instant validTo,
    Instant textValidFrom, Instant textValidTo,
    TimeKind timeKind, TimePrecision timePrecision, String timeZone,
    boolean timeUnknown,
    ValiditySource validitySource, DocumentValiditySnapshot documentValiditySnapshot,
    String documentLifecycleEventId, String sourceProvisionId, boolean provisionUnresolved,
    Instant recordedAt, Instant supersededAt, Instant retractedAt,
    AssertionStatus status, EndReason endReason,
    List<String> supersedesAssertionIds,
    double confidence, String description,
    Map<String, Object> attributes,
    List<AssertionEvidence> evidence,
    String sourceDocumentId, String sourceRevisionId, String sourceChunkId,
    ProjectionState projectionState, String projectedEdgeId, Instant projectedAt
) {}
```

```java
record TemporalQuerySpec(
    Instant asOf, Instant knownAsOf, Instant from, Instant to, Instant anchorTime, String timeZone,
    TimeAxis timeAxis, TimeUnknownPolicy timeUnknownPolicy,
    boolean includeSuperseded, boolean includeConflicts, boolean includePlans,
    Set<TimeKind> timeKinds,
    DocumentStatusFilter documentStatusFilter,
    DocumentSelection documentSelection, DocumentSort documentSort,
    DocumentScope documentScope,
    Set<DocumentType> documentTypes, int documentTopK,
    boolean includeDocumentLifecycle,
    int factTopK, int minResultsAfterFilter,
    TemporalFallback fallback,
    CompletenessPolicy completeness
) {
    /** 关闭全部时间/文档过滤，等价旧查询。 */
    public static TemporalQuerySpec none() {
        return new TemporalQuerySpec(
            null, null, null, null, null, null,
            TimeAxis.BOTH, TimeUnknownPolicy.INCLUDE,
            false, false, false, Set.of(),
            DocumentStatusFilter.ANY,
            DocumentSelection.ALL, DocumentSort.RELEVANCE,
            null,
            Set.of(), 0,
            false, 0, 0,
            TemporalFallback.NONE,
            CompletenessPolicy.APPROXIMATE
        );
    }
}
```

> `QueryRequest.temporal` 允许为 `null` 或 `none()`，两者都表示无时间过滤。**默认构造 ≠ `none()`**：默认构造 `documentStatusFilter=IN_FORCE`、`timeAxis=BOTH`。`factTopK=0`/`minResultsAfterFilter=0` 表示沿用请求 `topK`/不设额外下限；`documentTopK=0` 同理。`documentSelection=LATEST_IN_FORCE` 必须搭配 `IN_FORCE` + 非空 `documentScope`，且首发拒绝与 `from/to` 同时出现；`asOf` 与 `from/to` 互斥；`queryStartedAt` 请求入口只取一次；跨年比较由宿主多次请求完成，服务端不合并。显式 temporal 字段优先；解析器按组补全（点查/区间/选择/范围），组内任一字段显式则整组忽略解析结果；默认值在解析后填充。构造器重载保证旧调用兼容。

### 15.2 诊断/审核对象

```java
record TemporalConflict(
    String conflictId,
    String type,                 // CARDINALITY / TIME / MERGE / ATTRIBUTE / DOCUMENT_VALIDITY / DOCUMENT_CONFLICT
    String edgeId,
    List<String> assertionIds,
    String scopeKey,
    TimeInterval overlap,
    String detail,
    ConflictStatus status       // OPEN / RESOLVED / DISMISSED
) {}
```

审核动作：

- `SUPERSEDE`：选一条保留，其余 supersede；
- `RETRACT`：撤回错误断言；
- `ADJUST_TIME`：更正有效时间（新断言）；
- `ACCEPT_COEXIST`：仅业务确认后；需同步评估本体基数版本；
- `REJECT_MERGE`：实体合并冲突；
- `SET_DOCUMENT_VALIDITY`：补录/更正文档有效期（追加事件，不原地改）；
- `CONFIRM_DOCUMENT_SCOPE`：确认谓词是否继承文档时效（需本体版本变更）；
- `RESOLVE_DOCUMENT_CONFLICT`：为多份现行文件选定审核结论，保留双方证据。

### 15.3 证据索引（当前代码锚点）

| 主题 | 锚点 |
|---|---|
| 关系端点对身份 | `lightrag-core/src/main/java/io/github/lightrag/indexing/RelationCanonicalizer.java:23`、`:35` |
| 关系按端点合并 | `lightrag-core/src/main/java/io/github/lightrag/indexing/GraphAssembler.java:148`、`:149`、`:223`、`:465`、`:502` |
| 图关系记录无谓词/时间 | `lightrag-core/src/main/java/io/github/lightrag/storage/GraphStore.java:297` |
| 端点读取/度数/图视图 | `GraphStore.java:42`、`:95`、`:119`、`:213` |
| 快捷检索路径（OneShot/MIX 直召） | `LocalQueryStrategy.java:142`、`:147`；`MixQueryStrategy.java:58`、`:65`、`:112`、`:142`；`OneShotRetrievalStore.java:27`、`:29`、`:31` |
| 多跳扩展无时间 | `DefaultPathRetriever.java:37`、`:60` |
| 本地检索无时间过滤 | `lightrag-core/src/main/java/io/github/lightrag/query/LocalQueryStrategy.java:137`、`:147`、`:161`、`:174` |
| 关系 Context 只渲染端点+描述 | `lightrag-core/src/main/java/io/github/lightrag/query/QueryBudgeting.java:46` |
| QueryRequest 无时间 | `lightrag-core/src/main/java/io/github/lightrag/api/QueryRequest.java:20` |
| QueryResult.Context | `lightrag-core/src/main/java/io/github/lightrag/api/QueryResult.java:88` |
| QueryMode | `lightrag-core/src/main/java/io/github/lightrag/api/QueryMode.java:3` |
| expandChunkRequest 手工复制 | `lightrag-core/src/main/java/io/github/lightrag/query/QueryEngine.java:508` |
| 向量过滤仅 EQ/IN 前置 | `lightrag-core/src/main/java/io/github/lightrag/storage/FilteredVectorStore.java:55` |
| MetadataOperator | `lightrag-core/src/main/java/io/github/lightrag/api/MetadataOperator.java:3` |
| MySQL 复合主键 `(workspace_id, id)` | `lightrag-core/src/main/java/io/github/lightrag/storage/mysql/MySqlSchemaManager.java:117`、`:127` |
| PostgreSQL 复合主键/JSONB/DOUBLE | `lightrag-core/src/main/java/io/github/lightrag/storage/postgres/PostgresSchemaManager.java:53`、`:134`、`:138`、`:190` |
| 事务视图（复用为时间写入事务） | `lightrag-core/src/main/java/io/github/lightrag/storage/RelationalStorageAdapter.java:79` |
| 协调写入入口 | `lightrag-core/src/main/java/io/github/lightrag/storage/StorageCoordinator.java:96` |
| ArcadeDB 图实现（首发不在六后端） | `lightrag-core/src/main/java/io/github/lightrag/storage/arcadedb/ArcadeGraphStore.java:11` |
| Nebula 固定边类型写入 | `lightrag-core/src/main/java/io/github/lightrag/storage/nebula/NebulaGraphStore.java:306` |
| 实体类型扁平 | `lightrag-core/src/main/java/io/github/lightrag/ontology/OntologyEntityType.java:9` |
| 关系类型扁平 | `lightrag-core/src/main/java/io/github/lightrag/ontology/OntologyRelationType.java:9` |
| 属性无约束 | `lightrag-core/src/main/java/io/github/lightrag/ontology/OntologyProperty.java:9` |
| pattern 双向容忍 | `lightrag-core/src/main/java/io/github/lightrag/ontology/OntologyPattern.java:12` |
| 结构校验 | `lightrag-core/src/main/java/io/github/lightrag/ontology/OntologyStructureValidator.java:33` |
| 关系校验 | `lightrag-core/src/main/java/io/github/lightrag/ontology/OntologyConformanceValidator.java:173`、`:242` |
| 治理模式匹配 | `lightrag-core/src/main/java/io/github/lightrag/ontology/OntologyGovernance.java:372` |
| JSON schema v1 | `lightrag-core/src/main/java/io/github/lightrag/ontology/OntologyJsonCodec.java:64` |
| 软 overlay | `lightrag-core/src/main/java/io/github/lightrag/ontology/OntologyExtractionOverlay.java:23` |
| 属性 binder | `lightrag-core/src/main/java/io/github/lightrag/ontology/OntologyAttributeBinder.java:42`、`:87`、`:135` |
| 属性合并覆盖 | `lightrag-core/src/main/java/io/github/lightrag/ontology/AttributeValues.java:203` |
| bootstrap | `lightrag-core/src/main/java/io/github/lightrag/ontology/bootstrap/OntologyBootstrap.java:57`、`:113` |
| 描述摘要调和历史 | `lightrag-core/src/main/java/io/github/lightrag/indexing/DescriptionSummarizer.java:55` |
| 快照 v2 | `lightrag-core/src/main/java/io/github/lightrag/persistence/SnapshotManifest.java:20`、`:22` |
| 内容导出 v1 | `lightrag-core/src/main/java/io/github/lightrag/persistence/ContentExport.java:24` |
| SHACL maxCount 1 | `lightrag-core/src/main/java/io/github/lightrag/ontology/rdf/OntologyRdfExporter.java:605` |
| RDF 导入忽略约束/imports | `lightrag-rdf/src/main/java/io/github/lightrag/rdf/OntologyRdfImporter.java:82`、`:1457` |
| 手工关系/合并/删除/查询 API | `lightrag-core/src/main/java/io/github/lightrag/api/LightRag.java:473`、`:503`、`:556`、`:640` |
| 文档级有效期/生命周期 | 当前零命中：`inForce`/`effectiveDate`/`publishedAt`/`repeal`/`documentValid`/`referenceTime` 在 core 与 rdf 主源码均无匹配 |

### 15.4 交付检查清单

- [ ] 本体契约 v2 与旧 hash 冻结通过
- [ ] 统一抽取契约金样通过
- [ ] 文档有效期/生命周期事件/条款级覆盖测试通过
- [ ] 生命周期事件可独立重建窗口（含“有效期 5 年”、无日期记录、同日事件排序、更正载荷）
- [ ] `DOCUMENT_*` 继承正确（首发 `ASSERTION_ONLY` + `DOCUMENT_ONLY`）；`ASSERTION_ONLY` 不受文档状态影响
- [ ] 已废止/被替代文档默认查询零泄漏；溯及既往 `asOf`/`knownAsOf` 正确
- [ ] 文档时效无定时任务/TTL；文档/事件/断言永久保留
- [ ] 旧数据文档时效回填为 `validityUnknown`/`ASSERTION_ONLY`
- [ ] 断言/证据/outbox 同事务写入通过；租约/认领/版本分配可恢复
- [ ] 谓词级边身份/方向/对称/旧 ID 映射通过；workspace 参与 edgeId
- [ ] 双时间版本选择（先 knownAsOf 后有效时间）通过；历史查询不返回已被更正的旧版本
- [ ] 基数按 `factGroupId` 计；`perTimePoint` 两态；并发首次插入只有一个成功；多值角色按 `ordinal`
- [ ] 四通道过滤先于排序；严格查询无未知泄漏；`TemporalGraphView` 覆盖邻接/度数/逐跳/OneShot
- [ ] 年度政策查询按窗口相交；`asOf`/`from-to` 互斥校验通过
- [ ] “最新政策”在 `documentScope` 内取最新；缺范围 `SCOPE_REQUIRED`；无现行/并列/冲突状态正确；发布时间不冒充生效时间
- [ ] 文档/政策查询意图解析与回显通过（年度、最新、发布 vs 生效）
- [ ] 年度/最新结果返回完整性标记（候选数、是否完整、截断原因、unknown 排除数）
- [ ] 跨年问题按“逐年查询”处理：宿主可拆分 2023/2024/2025 各查一次，服务端无 `change` 字段/变更 API
- [ ] 六后端 parity 通过；ArcadeDB 显式 `TEMPORAL_UNSUPPORTED`；内存实现仅测试用途
- [ ] 快照 v3/内容导出 v2 迁移通过；冻结写入 + 回填校验 + 原子切换
- [ ] RDF/SHACL 首发子集往返与不支持报告通过（含文档时效/生命周期映射）
- [ ] aiplatform 页面与 API E2E 通过（含文档时效编辑/时间线/已废止标注）
- [ ] 两个 workspace 同 ID 隔离测试通过
- [ ] 故障注入（租约过期/崩溃/旧事件晚到/版本冲突/消费者过校验后暂停再接管）后边与断言一致；C 级延迟写被持久事件记录阻断，直到隔离+排空+校验重建
- [ ] 实体合并后旧断言历史不变，`knownAsOf` 可复现合并前身份
- [ ] `czgjj-domain` ACTIVE v1 / versions `[1]` / hash 不变
- [ ] 旧 E2E KB、旧查询金样无回归
- [ ] 性能/outbox 指标达标
- [ ] 文档/发布说明/回滚预案完成

---

**结束语：** 这份规划的核心不是“加一个时间字段”，而是把关系从“端点对的描述字符串”升级为“有谓词、有角色、有契约、有断言版本、有证据、边自身时间有效”的知识表示；把法规/政策/合同从“普通文档”升级为“有时效、有生命周期、可追溯现行性、可由宿主按年查询比较”的证据来源；同时把本体从“扁平标签表”升级为“可继承、可约束、可审核、可互操作”的契约。三者必须一起交付，否则时间边会缺少语义约束，本体约束也无法解释时间与文档效力。
