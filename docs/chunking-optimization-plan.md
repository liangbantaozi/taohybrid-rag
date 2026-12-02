# TaoHybridRAG 分块策略优化计划

## 背景

当前 TaoHybridRAG 的知识库入库链路是：

```text
上传完成
-> Kafka 消费
-> ParseService 解析文档
-> 规则分块并写入 document_vectors
-> VectorizationService 调用 Embedding
-> Elasticsearch knowledge_base 索引
-> HybridSearchService 做 KNN + BM25 检索
```

现有文本分块策略主要集中在 `ParseService`：

- 普通文档：Apache Tika 流式解析，先按父缓冲块处理，再切成子块。
- PDF：LiteParse 按页解析文本，支持可选 OCR，并清洗空白和常见页脚噪声后按页分块。
- 子块默认大小：`file.parsing.chunk-size=512`。
- 切分顺序：段落 -> 句子 -> HanLP 分词 -> 字符兜底。
- 当前已支持 `overlap-size=100` 和短块合并；父缓冲块用于流式处理，但尚未作为可检索 parent chunk 保存。

这套方案已经可用，但仍有几个明显优化空间：

- chunk 边界可能切断关键上下文。
- 过短 chunk 可能造成无意义召回。
- 只按字符数控制，不感知 token、章节、标题、表格等结构。
- 检索命中的是孤立 child chunk，给 LLM 的上下文可能不完整。
- 向量化读取 `document_vectors` 时缺少显式 `chunkId` 顺序约束。

## 最终目标

最终形态是结构化 Parent-Child RAG：

```text
文档解析
-> 结构识别：标题 / 段落 / 列表 / 表格 / 页码
-> Parent Chunk：保留完整上下文
-> Child Chunk：负责精准召回
-> Embedding child
-> Elasticsearch 混合检索
-> 命中 child 后扩展 parent / 邻近 chunk
-> rerank / 去重 / 控长
-> 给 LLM 生成回答
```

核心原则：

- 检索用小块，回答用大上下文。
- 结构优先，句子其次，HanLP 兜底。
- 引用定位使用 child，回答上下文使用 parent 或邻近窗口。

## 一期：增强现有分块策略

目标：不改数据库大结构，先把当前 `ParseService` 做稳。

### 改动范围

- `src/main/java/com/yizhaoqi/smartpai/service/ParseService.java`
- `src/main/java/com/yizhaoqi/smartpai/repository/DocumentVectorRepository.java`
- `src/main/java/com/yizhaoqi/smartpai/service/VectorizationService.java`
- `src/main/resources/application*.yml`
- `src/test/java/com/yizhaoqi/smartpai/service/ParseServiceTest.java`
- `src/test/java/com/yizhaoqi/smartpai/service/ParseServiceUnitTest.java`

### 任务

1. 新增配置项：

```yaml
file:
  parsing:
    chunk-size: 512
    overlap-size: 100
    min-chunk-size: 100
```

2. 增加 overlap。

- 优先按句子边界取 overlap。
- 句子过长时再按 HanLP 词边界取 overlap。
- 最后才按字符兜底。

3. 增加短块合并。

- 小于 `min-chunk-size` 的 chunk 尽量并入前一个或后一个 chunk。
- 避免标题、孤立短句、页尾残片单独入库。

4. 固定向量化读取顺序。

- 将 `findByFileMd5(...)` 调整为 `findByFileMd5OrderByChunkIdAsc(...)`。
- `VectorizationService` 使用显式顺序查询，避免依赖数据库默认返回顺序。

5. 保留 HanLP 但收窄定位。

- HanLP 只处理超长中文句子和 overlap 边界。
- 不把 HanLP 升级成主切分器。

6. 补充分块单测。

- 段落切分。
- 句子切分。
- 短块合并。
- overlap。
- 中文超长句 HanLP 兜底。
- 空文本和无标点文本。

### 验收标准

- `mvn -q -Dtest=ParseServiceUnitTest,ParseServiceTest test` 通过。
- 同一段长文本多次分块结果顺序稳定。
- chunk 不明显过短。
- 边界处能保留必要 overlap。
- 向量化读取顺序固定为 `chunkId ASC`。

### 2026-12-01 定向验证

现有实现已提供分块大小、overlap 和最小块配置，包含短块合并、句子与 HanLP 边界处理，以及向量化按 `chunkId ASC` 读取。`ParseServiceUnitTest` 的 LiteParse 路径断言改用平台原生路径，OCR 空白断言使用合成文本并保留页脚检查。

离线 Maven 使用测试配置与内存 H2 运行 `-Dtest=ParseServiceUnitTest,ParseServiceTest`。`ParseServiceUnitTest` 13 项和 `ParseServiceTest` 6 项全部通过，失败、错误、跳过均为 0。本轮验证覆盖现有解析测试。完整文档入库和真实检索效果未在本轮运行。

## 二期：抽象 Chunker 模块

目标：把分块逻辑从 `ParseService` 中拆出来，降低后续演进成本。

### 建议结构

```text
src/main/java/com/yizhaoqi/smartpai/service/chunk/
  ChunkingProperties.java
  DocumentChunker.java
  ChunkCandidate.java
  ChunkResult.java
  ParagraphSplitter.java
  SentenceSplitter.java
  HanlpLongSentenceSplitter.java
  OverlapBuilder.java
```

### 任务

1. `ParseService` 只负责：

- 文档流解析。
- PDF 页文本提取和清洗。
- 调用 `DocumentChunker`。
- 保存 chunk。

2. `DocumentChunker` 负责：

- 段落切分。
- 句子切分。
- 超长句兜底。
- overlap。
- 短块合并。

3. 用 `@ConfigurationProperties` 绑定配置：

- `chunk-size`
- `overlap-size`
- `min-chunk-size`
- 后续可扩展 `parent-chunk-size`、`child-chunk-size`。

### 验收标准

- 分块逻辑可以脱离 Tika/LiteParse 独立单测。
- `ParseService` 复杂度下降。
- 当前入库、向量化、检索行为不被破坏。
- 一期所有测试继续通过。

### 2026-12-01 实施与定向验证

二期代码已在本地完成，待提交。新增 `DocumentChunker` 和 `ChunkingProperties`，将段落、句子、超长句、overlap 和短块合并从 `ParseService` 移出。当前由 `DocumentChunker` 集中实现这些规则。`ParseService` 继续负责文档解析、PDF 页文本清洗和分块保存，预估与保存复用同一分块逻辑。未配置 `chunk-size` 时默认 512。

离线 Maven 使用内存 H2 运行 `-Dtest=ParseServiceUnitTest,ParseServiceTest`。两类测试分别通过 19 项和 6 项，共 25 项，失败、错误、跳过均为 0。覆盖独立分块规则、跨缓冲以及合成多页的预估和保存。真实 LiteParse、完整入库、线上检索和真实语料评测本轮未运行。

## 三期：引入 Parent-Child 数据模型

目标：让“检索小块、回答大上下文”成为真实能力。

### 数据模型方案

短期可以兼容扩展 `document_vectors`：

```text
parent_chunk_id
chunk_type       -- PARENT / CHILD
chunk_index
section_title
section_path
start_offset
end_offset
token_count
```

长期可以迁移为独立表：

```text
document_chunks
  id
  file_md5
  parent_chunk_id
  chunk_type
  chunk_index
  text_content
  page_number
  anchor_text
  section_title
  section_path
  start_offset
  end_offset
  token_count
  user_id
  org_tag
  is_public
```

### 分块策略

- Parent chunk：1500-2500 字符，按章节、页、连续段落聚合。
- Child chunk：350-700 字符，带 overlap，用于 Embedding 和 ES 检索。
- 只对 child 做 Embedding。
- parent 存 MySQL，用于命中后的上下文扩展。

### 任务

1. 生成 parent chunk。
2. 在 parent 内生成 child chunk。
3. child 保存 `parentChunkId` 和 `chunkIndex`。
4. 删除、重建索引时同时清理 parent 和 child。
5. 向量化只读取 child。
6. ES 文档携带 parent 关联字段。

### 验收标准

- 一个文档能生成 parent + child。
- child 能稳定关联 parent。
- 原有文档列表、删除、重建索引不坏。
- 重建索引会清理旧 chunk 并重新生成 parent/child。
- ES 只索引 child，检索结果仍能返回准确引用。

### 2026-12-02 实施与收尾验证

三期 Parent-Child 数据模型与入库链路已在本地完成，待提交：

- 数据模型与 DDL：`DocumentVector` 与 `docs/databases/ddl.sql` 兼容扩展 `chunk_type`（`PARENT`/`CHILD`，历史数据保持 `NULL`）、`parent_chunk_id` 及 `(file_md5, user_id)` 索引。
- 分块与入库：`DocumentChunker` 新增 `ParentGrouping`（默认 `parentTargetSize=2000`），`ParseService` 生成父块并在父块内切分子块，持久化 `parentChunkId` 关联。
- 查询、向量化与 ES 映射：`DocumentVectorRepository` 仅将 `CHILD` 与历史 `NULL` 块纳入可检索集合并按 owner 边界过滤；`VectorizationService` 只对 child 做向量化并透传 `parentChunkId`；`EsDocument`、`knowledge_base.json` 和 `EsIndexInitializer` 补齐 `parentChunkId` 字段及存量索引自动 `putMapping`。
- 删除与多租户清理：`DocumentService`、`ElasticsearchService`、`FileProcessingConsumer`、`BootstrapKnowledgeInitializer` 已同步补齐父子块清理与跨用户指纹冲突防护。

使用 D 盘自带 JDK 17 + Maven 3.9.6 离线模式与内存 H2 复跑 7 个测试类（日志：`.tmp/chunking-phase3/maven-h2-closeout.log`）：`BootstrapKnowledgeInitializerTest` 3/3、`ChatHandlerReferenceMappingTest` 4/4、`GraphExtractionServiceTest` 1/1、`ParseServiceTest` 7/7、`ParseServiceUnitTest` 22/22、`DocumentFreshnessIndexTest` 4 通过 / 3 跳过、`HybridSearchAccessControlTest` 4 通过 / 2 跳过；总计 50 项运行、45 通过、0 失败、0 错误、5 项依赖真实 ES 默认跳过。真实 MySQL/ES/Kafka 联调与完整线上入库本轮未运行。

## 四期：检索侧上下文扩展

目标：命中 child 后，不再只把孤立 child 交给 LLM。

### 改动范围

- `HybridSearchService`
- `ChatHandler`
- 引用映射逻辑
- ES 文档结构
- chunk 查询 repository

### 任务

1. ES 仍主要检索 child。
2. 命中 child 后按 `parentChunkId` 查询 parent。
3. 如果 parent 太大，按邻近窗口扩展：

```text
chunkIndex - 1
chunkIndex
chunkIndex + 1
```

4. 多个命中来自同一 parent 时做去重。
5. 对扩展上下文做长度控制。
6. 引用预览仍使用 child 的：

- `fileMd5`
- `chunkId`
- `pageNumber`
- `anchorText`

7. 可选加入 MMR，减少重复上下文。

### 验收标准

- 搜索结果引用定位仍准确。
- 回答上下文比单 chunk 更完整。
- prompt 不超长。
- 多个命中来自同一 parent 时不会重复塞入大段内容。
- 权限过滤仍按 `userId`、`orgTag`、`isPublic` 生效。

### 2026-12-02 实施与离线验收

四期检索侧上下文扩展已按三阶段离线工作流在本地完成（本轮未启用可选 MMR，待提交）：

- 数据与查询层：`SearchResult` 透传 `parentChunkId` 并明确区分 `textContent`（扩展后上下文）与 `matchedChunkText`（命中 child 原文）；`DocumentVectorRepository` 新增按 `vectorId` 批量查父块与按 `fileMd5` + `chunkId` 区间查邻近可检索块的只读查询；`ChunkingProperties` 与 `application.yml` 增加四期默认参数（`retrieval-context-max-parent-length=2400`、`retrieval-context-max-snippet-length=1800`、`retrieval-context-max-total-length=6000`、`retrieval-neighbor-window=1`）。
- 扩展核心：新增 `RetrievalContextExpander`，实现命中 child 后优先查 parent、parent 超长或历史无 parent 时回退邻近窗口并合并重叠、同 parent / 窗口覆盖去重、围绕命中核心句的单条与总长预算控长、严格权限复核（`fileMd5` + owner + `userId`/`orgTag`/`isPublic`）及数据库异常降级。
- 检索与对话消费：`HybridSearchService` 在 `searchWithPermission`（含纯文本回退）接入扩展并保持评测基线方法口径不变；`AgentToolRegistry`、`DeepSeekClient` 与 `ChatHandler.buildContext` 优先输出扩展上下文并执行长度预算控长，同时 `ChatHandler.buildReferenceInfo` 继续严格使用 child 的 `fileMd5`/`chunkId`/`pageNumber`/`anchorText`/`matchedChunkText`。

使用 D 盘自带 JDK 17 + Maven 3.9.6 离线模式与内存 H2 执行最终定向回归（日志：`.tmp/chunking-phase4/stage3-maven-final.log`），8 个测试类共运行 67 项、62 通过、0 失败、0 错误、5 项默认跳过（均为 `@EnabledIfSystemProperty` 门控的真实 ES 用例：`DocumentFreshnessIndexTest` 3 项、`HybridSearchAccessControlTest` 2 项）：`RetrievalContextExpanderTest` 9/9、`HybridSearchAccessControlTest` 7 通过 / 2 跳过、`ChatHandlerReferenceMappingTest` 5/5、`AgentToolRegistryGraphRoutingTest` 5/5、`ParseServiceUnitTest` 22/22、`ParseServiceTest` 7/7、`BootstrapKnowledgeInitializerTest` 3/3、`DocumentFreshnessIndexTest` 4 通过 / 3 跳过；`git diff --check` 通过。真实 MySQL/ES/浏览器端到端联调本轮未运行。

## 五期：结构化文档专项优化

目标：不同文档类型采用差异化切分策略。

### PDF

- 保留当前页眉页脚清洗。
- 继续保存 `pageNumber`。
- 短页可以跨页合并成 parent，但 child 引用仍指向原始页码。

### Markdown

- 按标题层级生成 `sectionPath`。
- 标题和正文绑定，不让标题单独成为孤立 chunk。
- 代码块可以作为独立结构保留。

### Word

- 尽量识别标题、段落、列表。
- 标题层级写入 `sectionTitle` / `sectionPath`。

### 表格

- 按“表头 + 若干行”切块。
- 表头在每个表格 child 中重复保留。
- 不按普通句子逻辑拆表格。

### OCR / 无标点文本

- HanLP 作为中文词边界兜底。
- 必要时按固定长度加 overlap。

### 验收标准

- Markdown 标题不会单独成为孤立 chunk。
- 表格不被拆成无意义短句。
- PDF 引用能定位到页。
- OCR 或无标点文本不会生成超长 chunk。

### 2026-12-02 实施与离线验收

五期结构化文档专项优化已按三阶段串行离线工作流（每阶段配独立只读门禁核对）在本地完成，未新增外部运行时依赖、未改动 ES mapping，留在工作区待提交：

- 结构元数据与兜底：`DocumentVector` 与 `docs/databases/ddl.sql` 兼容扩展可空字段 `section_title VARCHAR(255)`、`section_path VARCHAR(512)`；`DocumentChunker` 保持 `splitLongSentence` 签名与拼接不变式，修复单超长分词超限并加强 surrogate pair 与 OCR/无标点文本的 HanLP + 固定长度 + overlap 兜底。
- 专项结构分块核心：新增 `StructuredDocumentChunker` 与 `StructuredDocumentChunkerTest`（12 项全过），支持 Markdown（ATX 标题栈生成 `sectionTitle`/`sectionPath`、标题与正文绑定防孤立、围栏代码块独立保留、管道表格识别）、通用表格“表头 + 若干数据行”且每块重复表头切分、PDF 短页跨页合并 parent 且 child 精确保留各自原始 `pageNumber`、以及 Word 结构块聚合。
- 多格式路由与持久化接入：`ParseService` 保留全部历史构造器与 2 参/5 参 `parseAndSave`、1 参 `estimateEmbeddingUsage` 兼容签名，新增带 `fileName` 的重载并统一经 `readStructuredParents` 路由 PDF / Markdown（直读 UTF-8）/ Word（复用已有 `tika-parsers-standard-package` 的 `AutoDetectParser` + `WordStructureContentHandler` 提取标题、段落、列表、表格，支持无 `<th>` 时首行 `<td>` 作表头）/ 普通文档（HTML/TXT 保持原流式行为）；`ChunkWriter` 长度安全写入 `sectionTitle`/`sectionPath` 与 child 原始 `pageNumber`，预估与落库完全同口径。`DocumentService`、`UploadController`、`BootstrapKnowledgeInitializer` 仅透传既有 `fileName`，`BootstrapKnowledgeInitializerTest` 与 `DocumentFreshnessIndexTest` 最小同步 6 参 mock 校验/stub。
- 离线端到端补测与回归：`ParseServiceUnitTest` 与 `ParseServiceTest` 保留全部既有测试并各自新增 4 个端到端离线用例（使用 classpath 已有 POI `XWPFDocument` 合成含标题/列表/表格的 `.docx`、Markdown、多短页 PDF、OCR 无标点与超长连续字母数字串及预估一致性校验）。

使用 D 盘自带 JDK 17 + Maven 3.9.6 离线模式与内存 H2 执行验证：
- 阶段 1（`.tmp/chunking-phase5/stage1-maven.log`）：3 类 41/41 通过（0 失败/错误/跳过）。
- 阶段 2（`.tmp/chunking-phase5/stage2-maven.log`）：5 类 48/48 通过（含 `UploadControllerTest` 4/4、`BootstrapKnowledgeInitializerTest` 3/3，0 失败/错误/跳过）。
- 阶段 3 最终定向回归（`.tmp/chunking-phase5/stage3-maven-final.log`）：9 个核心测试类共运行 87 项、82 通过、0 失败、0 错误、5 项默认跳过（均为 `@EnabledIfSystemProperty` 门控的真实 ES 用例：`DocumentFreshnessIndexTest` 3 项、`HybridSearchAccessControlTest` 2 项）：`StructuredDocumentChunkerTest` 12/12、`RetrievalContextExpanderTest` 9/9、`HybridSearchAccessControlTest` 7 通过 / 2 跳过、`ChatHandlerReferenceMappingTest` 5/5、`AgentToolRegistryGraphRoutingTest` 5/5、`ParseServiceUnitTest` 26/26、`ParseServiceTest` 11/11、`DocumentFreshnessIndexTest` 4 通过 / 3 跳过、`BootstrapKnowledgeInitializerTest` 3/3；`git diff --check` 通过。真实 MySQL/ES/Kafka/MinIO/浏览器端到端联调待后续统一执行。

## HanLP 定位

HanLP 保留，但定位不是主分块策略。

推荐定位：

- 超长中文句子分词兜底。
- overlap 边界保护。
- 可选提取关键词，写入 ES 的 `keywords` 字段，增强 BM25。

不推荐：

- 不要一开始就对整篇文档 HanLP 分词。
- 不要用 HanLP 替代文档结构识别。
- 不要把标题、表格、列表关系打散后再分词。

## 推荐推进顺序

1. 一期：增强现有分块策略，低风险高收益。
2. 二期：抽象 Chunker，为 Parent-Child 铺路。
3. 三期：引入 Parent-Child 数据模型。
4. 四期：检索侧上下文扩展。
5. 五期：结构化文档专项优化。

一期、二期、三期、四期、五期均已在本地实现并通过离线 H2 定向回归测试，留在工作区待后续统一执行真实联调与确认提交。

## 2026-12-02 真实环境联调（合成 PDF 首轮）

基于本地运行栈（MySQL / Redis / Elasticsearch / Kafka / MinIO / 后端 `8082`），使用合成两页 PDF 样本 `.tmp/live-chunk-smoke/synthetic-project-cedar.pdf`（MD5：`efa82564c1a964ea73ccb5588226ec6f`）完成首轮真实链路抽测，相关请求与落库日志已核对 `logs/smartpai.2026-12-02.log` 与 `logs/business.2026-12-02.log`：

- 已通过项：
  - 入库：真实分片合并 -> MinIO（`merged/efa82564c1a964ea73ccb5588226ec6f`）-> LiteParse 预估（预估 2 块 / 153 tokens）-> Kafka -> `ParseService` 落库（MySQL `document_vectors` 保存 1 个 `PARENT` 父块 `vector_id=1090` 与 2 个 `CHILD` 子块 `vector_id=1091/1092`，分别保留 `page_number=1/2` 且关联 `parent_chunk_id=1090`）-> 现有 Embedding 真实向量化（实际 2 块 / 79 tokens）并收录 2 个子块至 ES 索引 `tao_hybrid_rag_knowledge_base`。
  - 检索：`/api/v1/search/hybrid`（`topK=1`）命中 `synthetic-project-cedar.pdf`（`chunkId=1`），返回跨两页的父块扩展上下文，后端日志确认仅返回 1 条结果。
  - 预览：`/api/v1/documents/preview` 与 `/api/v1/documents/page-preview`（`pageNumber=2`）均返回 200，成功渲染并缓存 PDF 第 2 页。
- 本轮未验证项（待后续步骤补测）：外部 LLM（DeepSeek）聊天问答、从聊天回答点击引用跳转及历史会话引用回看、重建索引与删除清理、以及 `.md`/`.docx`/`.txt` 其余文档格式与多租户隔离抽测。

## 2026-12-02 真实环境联调（阶段 2 & 阶段 3 完整结果）

基于首轮合成 PDF 与本地完整运行栈，补充完成浏览器端到端 DeepSeek 问答、引用跳转、历史持久化回看、重建索引/删除清理以及五期多格式文档真实入库与检索验证，所有新增合成测试文档均已清理完毕，存量基线未受影响：

- 阶段 2（真实浏览器 DeepSeek 问答、引用跳转与历史回看，已通过）：
  - 页面与会话：`http://localhost:9528/#/chat` 与 `http://localhost:9528/#/chat-history`（`admin` 登录，会话 `d0ecd267-c20e-4c57-915c-356ade3f6650`）。
  - 实时问答：DeepSeek 实时回答完整覆盖 `synthetic-project-cedar.pdf` 第 1 页（虚构库存演练 `fictional inventory exercise`、登记在 `recovery register`）和第 2 页（`CEDAR-RL-7264`、合成测试数据/不代表真实凭据），证明四期父块扩展与同父块去重在真实 LLM 链路生效。
  - 引用预览与持久化：点击实时回答及刷新后 `#/chat-history` 持久化记录中的引用，均成功触发 `/api/v1/documents/preview` 与 `/api/v1/documents/page-preview`（全部 HTTP `200`）并渲染 PDF `<canvas>`，全流程 HTTP >=400 错误 `0` 条、控制台错误 `0` 条。
  - 预期内 UX 细节：当第 1、2 页合并进同一父块且同父块去重保留 `来源#1` 锚定子块 `chunkId=1/pageNumber=1` 时，LLM 在正文中可能写出 `(第2页)`，点击 `来源#1` 按四期口径跳转至子块 `pageNumber=1`。
- 阶段 3A（合成 PDF 重建索引与删除全链路清理，已通过）：
  - 重建索引：`POST /api/v1/documents/efa82564c1a964ea73ccb5588226ec6f/reindex` 返回 HTTP `200`（`actualChunkCount=2`、`actualEmbeddingTokens=79`）；MySQL `document_vectors` 旧 `vector_id`（`1090/1091/1092`）完全替换为新 `1 PARENT (1093) + 2 CHILD (1094/1095)`（`page_number=1/2`），ES `tao_hybrid_rag_knowledge_base` 保持精确 2 条 `CHILD`（`parentChunkId=1093`，无旧残留），混合检索仍命中并扩展跨两页上下文（`179 -> 397` 字符）。
  - 删除清理：`DELETE /api/v1/documents/efa82564c1a964ea73ccb5588226ec6f` 返回 HTTP `200`；MySQL `file_upload`/`document_vectors` 归零、ES 归零、MinIO `HEAD` 返回 `404`、预览返回 `404`、混合检索不再命中。
- 阶段 3B（五期多格式文档 `.md` / `.docx` / `.txt` 真实栈入库、检索与清理，已通过；证据：`.tmp/live-chunk-smoke/task3b_results.json`）：
  - `synthetic-phase5-guide.md`：预估/实际/MySQL CHILD/ES 均为 `8`（`3 PARENT + 8 CHILD`），`section_title`/`section_path` 非空且层级完整，无孤立标题子块，围栏代码块完整保留，20 行管道表拆分为 4 个子块且全部重复表头；混合检索父块扩展生效（`242 -> 312`、`452 -> 1372`）。
  - `synthetic-phase5-spec.docx`：预估/实际/MySQL CHILD/ES 均为 `6`（`3 PARENT + 6 CHILD`），Tika Word 结构解析生效、`section_title`/`section_path` 非空、列表与 18 行表格（拆分为 3 个子块且全部重复表头）正确落库；混合检索父块扩展生效（`471 -> 1322`）。
  - `synthetic-phase5-ocr.txt`（1537 字纯无标点中文）：预估/实际/MySQL CHILD/ES 均为 `3`（`1 PARENT + 3 CHILD`，子块长度 `511/614/617`，相邻重叠 `100/99` 字），无超长块；混合检索父块扩展生效（`614 -> 1537`）。
  - 清理与日志核验：上述 3 份合成文档均已通过 `DELETE /api/v1/documents/{fileMd5}` 彻底清理（MySQL/ES 归零、MinIO `404`），存量基线未受影响（剩余 `file_upload=19` 行、ES=`279` 条）；阶段 3 期间 `logs/smartpai.2026-12-02.log` 零 `ERROR`、零 `WARN`、零异常堆栈。
- 未运行项与继续暂缓项：
  - 跨用户在线登录检索隔离：配置中无普通用户明文密码，本轮未伪造令牌或改动用户表；已核实合成文档权限字段严格落标 `userId=1, orgTag=admin, isPublic=false`（离线 `HybridSearchAccessControlTest` 7/7 已通过），如需在线跨用户复测待用户提供普通账号登录或授权新建临时测试账号。
  - 5 项 `@EnabledIfSystemProperty` 门控真实 ES 用例（`DocumentFreshnessIndexTest` 3 项、`HybridSearchAccessControlTest` 2 项）：硬编码依赖无认证独立集群 `taohybrid-sdd001-local`（及 `19002` 隔离 MinIO），不适用于当前带认证的开发 ES（`localhost:9201`），本轮未运行（`001`/`002` 历史验收已跑过）。
  - `specs/003` 真实语料/模型与付费评测、私有评测材料 D 盘备份、四期可选 MMR、以及 1~5 期 `git commit`/`push` 继续待用户确认。
