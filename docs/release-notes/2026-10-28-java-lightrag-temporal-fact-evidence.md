# 时态事实日期与边来源交付（T03 / T04）

日期：2026-10-28。状态：**CODE_DONE；`lightrag-core` 全量 2450 例通过（0 失败 / 32 环境跳过）；已安装本机 Maven，未发布远端。**

对应 aiplatform 的知识检索时态任务 T03 / T04。源码基线为 main / `25a149a335fb39894c992ea9d3d63c30774cd540`，交付位于当前未提交工作区。

## 写入变化

- `ExtractedRelation` 增加 validFromText、validToText、validFromQuote、validToQuote、evidenceQuote、sourceSpan；保留 5 / 6 参构造器。模型仅提供显式绝对日期及逐字证据，不能从发布日期、附近事实或相对时间推断日期。
- `Span` 使用原始 chunk 上的 UTF-16 半开坐标。有效 span 可包含 evidenceQuote；无效 span 回退为唯一 quote 定位。重复 quote 和无法区分的重叠片段均不能提供事实日期。
- `TemporalAssertionValidator` 在同 chunk 批量定位、消歧，然后用统一 TimeNormalizer 比对日期表达与日期 quote。接受后的 NormalizedTime 直接交给 AssertionExtractionValidator，不重新解析未通过校验的日期。
- 默认 ASSERTION_ONLY / OPTIONAL 的无日期与不可信日期保留 UNKNOWN；前者不计 unsupported。ASSERTION_ONLY / REQUIRED 拒绝无法确定日期的断言；TIMELESS 仅由允许该 kind 的本体契约声明。现有 DOCUMENT_ONLY 契约及其 PREFER 模式语义保留，不把已有本体全局改写成 ASSERTION_ONLY。
- 原文由 ChunkExtraction.sourceText 传递；在线索引、图物化、恢复路径均复用已加载的 chunk，不为日期校验新增存储读取。
- 快照行和 PostgreSQL / MySQL / ArcadeDB JSON 编解码、文件快照及 payload 复制同步保留证据。旧快照缺少这些字段仍可读取，不新增表或索引。
- 合并中保留唯一一侧或相同的时间证据；两侧时间证据冲突时清除日期，不能拼成一个未经证明的窗口。
- 原文证明：`ExtractedRelation.sourceTextSha256` 由抽取时实际使用的 chunk 原文按 UTF-8 逐字计算，逐 chunk refinement 用目标 chunk 重新计算并重定位；`AssertionIngestWriter` 将其写入断言保留属性 `__lightrag_source_text_sha256`（保留属性和业务属性分离，不进入幂等键）。append 后按实际存储行比对：一致即幂等成功；旧行缺 hash 记 `source_proof_repair_required` 且不覆盖；新旧 hash 不一致抛 `TEMPORAL_SOURCE_TEXT_INCONSISTENT`，不写半状态。

`temporal_assertion_event=ingested` 事件新增 `fact_date_unsupported`，同时携带 workspaceId / documentId。按抽取关系对象去重，避免多个 keyword 重复计数；无日期、TIMELESS、REQUIRED 拒绝不计入。当前 SDK 的既有出口是 SLF4J 事件，没有引入 Micrometer 或全局静态计数表；平台 T12 负责指标聚合及展示。

纯日期继续使用 SDK 原有时区与日期桶语义（默认 UTC，存在 document snapshot 时可采用其时区）；结束日期继续覆盖该日期桶。ISO 带偏移日期时间保留精确 Instant，不再被截成日期。平台查询参数的 Asia/Shanghai 规则由平台自己的入口解析承担。

## 查询变化

- `QueryRequest.Builder.from(request)` 复制当前全部 27 个字段。
- `TemporalGraphView.EdgeTemporalView` 新增 sources、timeless、unverifiedValidity；保留 11 / 12 参构造器。sources 仅来自被接受的断言；projection-only 不伪造来源。状态调整时保留全部新字段。`EdgeSourceRef` 扩展 `sourceRevisionId` / `sourceTextSha256` / `evidence`（4 参构造保留），`ScoredChunk` / `QueryResult.Context` 新增 `originChunkIds`。
- 新增 `edgesBetween(...)` 与 `PairEdgePage(edges, nextCursor, hasMore, complete, scannedEdges)`：GLOBAL 用端点对解析普通关系命中，不再把实体对关系 ID 当时态 edgeId。解析器每请求共享 `TemporalResolutionBudget`，每对只扫描一次；陈旧种子记 `relation_seed_stale`，游标循环、预算/deadline 耗尽或 `complete=false` 抛 `TEMPORAL_SCAN_INCOMPLETE` 并记 `relation_pair_scan_incomplete`，不返回部分结果。
- 新增 `types.EdgeTemporalEvidence`，`ScoredRelation.evidence` 与 `QueryResult.Context.edges` 保留原构造器。内部 `ScoredChunk.edges`、`ReasoningPath.edges` 同步携带证据并保留旧构造器，防止父块展开、共享 chunk、多跳和重排丢失来源。
- LOCAL / GLOBAL 的关系标识、端点、类型和来源取时态边；普通 GraphStore 关系仅补充描述。配额选择前先过滤文档，再依据断言来源选片；父块展开后再次过滤。
- 仅声明 supportsTemporalRetrieval 的旧 one-shot 结果不足以保证新来源契约；活动时间查询经过 SDK 时态图路径，普通查询保持原优化入口。
- `ResolvedDocumentSelection` 区分 ALLOW / DENY / UNKNOWN。分页 complete=false、游标不推进或循环、扫描超过上限、latest 截断均不把集合外文档误认作完整排除；UNKNOWN 仅在 INCLUDE 下保留。缺失文档有效期按 knownAsOf 判断。
- MIX 根据过滤后的直接召回数量判断是否足够；原始匹配数量仅用于窗口耗尽与无增长判断。活动时间查询不会因 metadata plan 为空而提前停止扩窗。
- MULTI_HOP 使用时态边来源，不读取聚合关系的来源；路径区分同端点不同谓词的边，并在成功与回退出口过滤文档。LightRag 已注入出口所需的存储与 workspace；旧四参自定义构造仍支持普通查询，活动时间查询缺少出口依赖时明确报 TEMPORAL_UNSUPPORTED。

新来源字段、未知时间与返回窗口均不构成“全库事实穷尽”证明；projection-only 和空来源不能伪装成有事实证据。

## 验证与接入

详见 [编译和候选产物记录](../verification/2026-10-28-temporal-sdk-t03-t04.md)。`:lightrag-core:test` 最终全量 2450 例、0 失败、32 环境跳过；测试覆盖日期归属、重复和重叠、无日期、REQUIRED/TIMELESS、快照往返、原文证明固定向量与 H1→H2 不一致、全字段复制、来源反置、多边共享 chunk、配额前过滤、父块后过滤、端点对解析/预算/完整性反例与 projection-only。

平台 T05 已接入：本机安装 2666698 B / SHA-256 `8c4b4594…7036ab`，旧产物备份于 `E:/Maven/.m2/backup/lightrag-core-0.33.0-SNAPSHOT-20261028-1533/`；平台离线下解析到该 JAR 并完成 `test-compile`。TD-03 的平台来源核验与资格消费属 T10–T12，尚未实现。
