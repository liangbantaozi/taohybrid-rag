# 003 证据评测进度

本地基线为 002 验收提交 `34ea071`。002 已同步到公开 GitHub main，并核对远端提交。

| 任务 | 状态 |
| --- | --- |
| [001 数据及计算口径](tasks/001.md) | 六个固定合成样例已复核 |
| [002 指标复算](tasks/002.md) | 离线复算及边界断言通过 |

已确认现有 `RetrievalEvaluationService` 主要以文件为相关性单位。现有文件级结果继续保留。本阶段新增段落级合成验证和作答决策统计，私有题目、原始文档、真实模型和付费资源留待授权。真实评测指标待测。

## 合成复算

运行 `python -B scripts/evaluate-evidence.py specs/003-evidence-evaluation/synthetic.json`。输入记录六题，其中五道可答、一题不可答，topK 为 3。重复命中占据原排名，每个必需段落最多贡献一次命中。多跳部分命中计入召回，全部必需段落命中才计作完整证据。

| 固定策略 | 必需段落命中 | 完整证据 | 宏平均 Recall@3 |
| --- | --- | --- | --- |
| BM25 | 4/8 | 2/5 | 17/30 |
| 纯向量 | 4/8 | 3/5 | 3/5 |
| 混合 | 6/8 | 4/5 | 13/15 |

| 固定决策 | 不可答错误作答 | 可答误拒 |
| --- | --- | --- |
| 直接作答 | 1/1 | 1/5 |
| 改写作答 | 1/1 | 0/5 |
| 改写后拒答 | 0/1 | 1/5 |

CLI 输出与独立手算一致。零分母输出 null，重复题号拒绝。上述结果是对固定输出的计算验证。真实检索策略性能、改写收益和真实模型作答仍待评测。本阶段合成交付包括离线脚本、固定样例与复算汇总。

## 主对话续接

001 检索权限、002 文档新鲜度、003 合成证据评测均已发布。已回读公开 GitHub main，当前为 `09fefcd22ff96884e057d617ff5398f17c474ff9`。本次 003 的七个文件包含标准库离线脚本、六道固定合成题、规格、任务和复算汇总。三种检索及三种作答模式与手算一致，零分母与重复题号检查通过，暂存区格式检查通过。

主工作区为 `D:\codextest\TaoHybridRAG` 的 main。发布后仅有未跟踪的本地 .codex 文件。本节为本地续接记录。后续规划与执行由新主对话接手。

002 尚待验证完整浏览器登录、重开会话和打开引用；无头浏览器组件的三个用例及后端定向回归已通过。全量前端类型检查在 768 与 1280 MiB Node 堆均耗尽。003 的真实语料、真实模型和付费评测暂缓。私有评测材料 D 盘备份范围和位置待确认。备案旧自动化已删除。现有发布授权限于已完成的阶段。

### 2026-12-01 定时续接核对

本地 main 为 `09fefcd`。原主对话已完成 002 全量前端类型检查（退出码 0、12 秒、峰值 942 MiB）和真实 Edge 登录、重开会话、引用权限验收。本轮回读历史结论，未重跑联调。003 真实语料、付费模型和私有材料备份仍暂缓。

分块一期已有两处未提交的测试修订，位于 `ParseServiceUnitTest.java`。已核对 `.tmp/chunking-phase1/maven-h2-after-fix.log`，两组共 19 项通过，失败、错误、跳过均为 0；本轮 `git diff --check` 通过。另有既存本交接文件改动与未跟踪 `.codex/`。

下一步按 `docs/chunking-optimization-plan.md` 审定二期模块拆分范围。抽取 DocumentChunker 和配置绑定属于架构调整，待用户确认具体文件与影响后实施；验收需覆盖独立分块测试及原有解析、入库行为。

### 2026-12-01 验证回写

002 使用 D 盘 Node 直接执行 `vue-tsc --noEmit --skipLibCheck`，全量前端类型检查通过。真实 Edge 验证了登录、重开已持久化的合成会话及按当前权限查看引用。实际组织撤权由 002 后端应用回归验证。详见 [002 补充验证](../002-document-freshness/STATUS.md#2026-12-01-补充验证)。003 真实评测与私有材料备份仍按原安排暂缓。

分块一期离线 H2 定向测试 19 项全部通过，无失败、错误或跳过。该记录覆盖两个现有解析测试类，完整文档入库和真实检索效果未在这组测试中验证。详见 [分块优化计划](../../docs/chunking-optimization-plan.md)。

### 2026-12-01 分块二期完成后交接

原工作区 D:\codextest\TaoHybridRAG，本地 main，HEAD 为 09fefcd22ff96884e057d617ff5398f17c474ff9。二期按用户确认的五个文件实施，未提交。ParseService 委派给新增的 service/chunk/DocumentChunker 和 ChunkingProperties，两份解析测试已更新。工作区还包含 docs/chunking-optimization-plan.md、002 和 003 的 STATUS.md 以及既有未跟踪 .codex/，均须保留。

实际离线 H2 定向回归 25/25，通过 git diff --check。日志 .tmp/chunking-phase2/maven-h2-verified.log。跨缓冲和多页保存/预估已测，多页测试使用合成页，未运行真实 LiteParse 或完整入库。缺失 chunk-size 时现默认 512。当前无运行中联调服务。真实语料/模型、付费评测暂缓，私有材料备份范围与目标待确认。

下一步先读分块计划并回读 Git 状态，按既有文档授权同步二期进度，只读盘点三期 Parent-Child 的存储、索引、历史数据兼容和授权过滤，提交具体方案、文件清单、影响和验收方法。三期架构及写入范围尚待确认。无新增提交或发布授权。

### 2026-12-02 分块三期收尾复核

本地工作区已完成分块三期 Parent-Child 数据模型、入库、向量化、ES `parentChunkId` 映射及多租户清理改动（均未提交，保留 `.codex/` 及既往未提交文档）。使用 D 盘 JDK 17 + Maven 3.9.6 离线 H2 重跑 7 个定向测试类（`.tmp/chunking-phase3/maven-h2-closeout.log`），共 50 项运行、45 通过、0 失败、0 错误、5 项依赖真实 ES 默认跳过。真实 MySQL/ES 联调未运行。已回写 `docs/chunking-optimization-plan.md`，下一步按用户批准的三阶段离线工作流推进四期「检索侧上下文扩展」。

### 2026-12-02 分块四期离线交付

按三阶段串行工作流完成分块四期「检索侧上下文扩展」（未启用可选 MMR，均未提交，保留 `.codex/` 及 1~3 期改动）：新增 `RetrievalContextExpander` 与 `RetrievalContextExpanderTest`，更新 `SearchResult`、`DocumentVectorRepository`、`ChunkingProperties`、`HybridSearchService`、`AgentToolRegistry`、`ChatHandler`、`DeepSeekClient`、`application.yml` 及 3 个回归测试类。D 盘离线 H2 最终定向回归（`.tmp/chunking-phase4/stage3-maven-final.log`）8 个测试类共运行 67 项、62 通过、0 失败、0 错误、5 项依赖真实 ES 默认跳过，`git diff --check` 通过。真实 MySQL/ES/浏览器联调暂未运行；下一步可选先做真实栈抽测或按同一三阶段工作流进入五期「结构化文档专项优化」。

### 2026-12-02 五期续接交接

- 当前目标：按三阶段离线工作流完成 `docs/chunking-optimization-plan.md` 五期「结构化文档专项优化」，完成后停止等待用户统一执行 1~5 期真实联调。
- 工作区与基线：主工作区 `D:\codextest\TaoHybridRAG`，分支 `main`（`HEAD` 为 `09fefcd`），保留全部 1~4 期未提交改动与未跟踪 `.codex/`，严禁覆盖、回滚或删除任何文件。
- 已批准的五期范围与文件边界：
  - 阶段 1（模型 `inherit`）：修改 `DocumentVector.java`、`docs/databases/ddl.sql`（新增可空字段 `section_title VARCHAR(255)`、`section_path VARCHAR(512)`，不改 ES mapping）、`DocumentChunker.java`（强化 OCR/无标点兜底）；新增 `service/chunk/StructuredDocumentChunker.java` 与 `service/chunk/StructuredDocumentChunkerTest.java`（覆盖 Markdown 标题绑定/`sectionPath`/代码块保留、表格表头重复切块、PDF 短页跨页合并 parent 且 child 保留原始 `pageNumber`、Word 结构块聚合、OCR 无标点兜底）。
  - 阶段 2（模型 `inherit`）：修改 `ParseService.java`（兼容重载 `fileName`、PDF 跨页聚合、基于现有 Tika XHTML 的 Word 结构提取、Markdown 路由、`sectionTitle`/`sectionPath` 落库与预估同口径），并在 `DocumentService.java`、`UploadController.java`、`BootstrapKnowledgeInitializer.java` 透传既有 `fileName`。
  - 阶段 3（模型 `flash`）：修改 `ParseServiceUnitTest.java`、`ParseServiceTest.java` 补齐合成 `.docx`（用既有 POI `XWPFDocument`）/ Markdown / 多短页 PDF / OCR 端到端离线 H2 测试并运行全套 1~5 期定向回归；全部独立复核通过后回写 `docs/chunking-optimization-plan.md` 与本文件。
- 严格禁止边界：不新增外部 Maven 运行时依赖、不写入 C 盘临时文件/缓存/日志（工具链与日志统一用 D 盘 `.local-tools/`、`.m2/repository`、`.tmp/chunking-phase5/`）、不启动外部容器、不重启后端、不调用真实模型/付费接口、不执行 `git commit`/`push`；若超出既定文件清单或需改 ES mapping，先暂停征询用户。

### 2026-12-02 分块五期离线交付与 1~5 期总交接

- 当前状态：分块优化计划一至五期全部在本地工作区 `D:\codextest\TaoHybridRAG`（分支 `main`、`HEAD` `09fefcd`，保留 `.codex/` 与全部未提交改动，未执行提交/推送）离线实现并通过 H2 定向回归。
- 五期改动清单：
  - 新增：`src/main/java/com/yizhaoqi/smartpai/service/chunk/StructuredDocumentChunker.java`、`src/test/java/com/yizhaoqi/smartpai/service/chunk/StructuredDocumentChunkerTest.java`。
  - 修改：`DocumentVector.java`、`docs/databases/ddl.sql`（可空 `section_title VARCHAR(255)` / `section_path VARCHAR(512)`，未改 ES mapping、未改 `pom.xml`）、`DocumentChunker.java`、`ParseService.java`、`DocumentService.java`、`UploadController.java`、`BootstrapKnowledgeInitializer.java`、`BootstrapKnowledgeInitializerTest.java`（经确认最小同步 6 参 mock 校验）、`DocumentFreshnessIndexTest.java`（经确认最小同步 6 参 mock stub）、`ParseServiceUnitTest.java`、`ParseServiceTest.java`，以及进度文档 `docs/chunking-optimization-plan.md` 与本文件。
- 实际验证（D 盘离线 JDK 17 + Maven 3.9.6 + 内存 H2，临时目录与日志均在 `.tmp/chunking-phase5/`）：
  - 阶段 1（`.tmp/chunking-phase5/stage1-maven.log`）：41/41 通过。
  - 阶段 2（`.tmp/chunking-phase5/stage2-maven.log`）：48/48 通过（含 `UploadControllerTest` 4/4、`BootstrapKnowledgeInitializerTest` 3/3）。
  - 阶段 3 最终定向回归（`.tmp/chunking-phase5/stage3-maven-final.log`）：9 个核心测试类共运行 87 项、82 通过、0 失败、0 错误、5 项依赖真实 ES 的 `@EnabledIfSystemProperty` 用例默认跳过（`DocumentFreshnessIndexTest` 3 项、`HybridSearchAccessControlTest` 2 项）；`git diff --check` 通过。
- 未运行项与后续动作：真实 MySQL/Redis/Elasticsearch/Kafka/MinIO/前端浏览器端到端联调待用户按 1~5 期联调清单统一执行；`specs/003` 真实语料/模型与付费评测、私有评测材料 D 盘备份继续暂缓；无自动提交或发布授权。

### 2026-12-02 真实环境联调（合成 PDF 首轮）

- 联调样本：`.tmp/live-chunk-smoke/synthetic-project-cedar.pdf`（MD5：`efa82564c1a964ea73ccb5588226ec6f`），相关执行记录已核对 `logs/smartpai.2026-12-02.log` 与 `logs/business.2026-12-02.log`。
- 已通过项：
  - 入库：真实分片合并 -> MinIO -> LiteParse 预估 -> Kafka -> `ParseService` 落库（MySQL 保存 1 个父块、2 个子块）-> 现有 Embedding 真实向量化并收录 2 个子块至 ES 索引 `tao_hybrid_rag_knowledge_base`。
  - 检索：`/api/v1/search/hybrid`（`topK=1`）命中 `synthetic-project-cedar.pdf`（`chunkId=1`），返回跨两页的父块扩展上下文，后端日志确认仅返回 1 条结果。
  - 预览：`/api/v1/documents/preview` 与 `/api/v1/documents/page-preview`（`pageNumber=2`）均返回 200，成功渲染并缓存 PDF 第 2 页。
- 本轮未验证项（待后续步骤补测）：外部 LLM（DeepSeek）聊天问答、从聊天回答点击引用跳转及历史会话引用回看、重建索引与删除清理、以及 `.md`/`.docx`/`.txt` 其余文档格式与多租户隔离抽测。

### 2026-12-02 真实环境联调（阶段 2 & 阶段 3 完整结果）

- 阶段 2（真实浏览器 DeepSeek 问答、引用跳转与历史回看，已通过）：
  - 在 `http://localhost:9528/#/chat` 与 `http://localhost:9528/#/chat-history`（`admin` 登录，会话 `d0ecd267-c20e-4c57-915c-356ade3f6650`）实测 DeepSeek 实时回答，完整覆盖 `synthetic-project-cedar.pdf` 第 1 页（`fictional inventory exercise`、`recovery register`）与第 2 页（`CEDAR-RL-7264`、合成测试数据/不代表真实凭据），验证四期父块扩展与同父块去重在真实 LLM 链路生效。
  - 点击实时回答及刷新后 `#/chat-history` 持久化记录中的引用，均触发 `/api/v1/documents/preview` 与 `/api/v1/documents/page-preview`（全部 HTTP `200`）并渲染 PDF `<canvas>`，全流程 HTTP >=400 错误 `0` 条、控制台错误 `0` 条。
  - 预期内 UX 细节：第 1、2 页合并进同一父块且同父块去重保留 `来源#1` 锚定子块 `chunkId=1/pageNumber=1` 时，LLM 在正文可能写出 `(第2页)`，点击 `来源#1` 按四期口径跳转至子块 `pageNumber=1`。
- 阶段 3A（合成 PDF 重建索引与删除清理，已通过）：
  - `POST /api/v1/documents/efa82564c1a964ea73ccb5588226ec6f/reindex` -> HTTP `200`（`actualChunkCount=2`、`actualEmbeddingTokens=79`）：MySQL `document_vectors` 旧 `vector_id`（`1090/1091/1092`）完全替换为新 `1 PARENT (1093) + 2 CHILD (1094/1095)`（`page_number=1/2`），ES `tao_hybrid_rag_knowledge_base` 保持精确 2 条 `CHILD`（`parentChunkId=1093`，无旧残留），混合检索仍命中并扩展跨两页上下文（`179 -> 397` 字符）。
  - `DELETE /api/v1/documents/efa82564c1a964ea73ccb5588226ec6f` -> HTTP `200`：MySQL `file_upload`/`document_vectors` 归零、ES 归零、MinIO `HEAD` 返回 `404`、预览返回 `404`、混合检索不再命中。
- 阶段 3B（五期多格式 `.md` / `.docx` / `.txt` 真实栈入库、检索与清理，已通过；证据：`.tmp/live-chunk-smoke/task3b_results.json`）：
  - `synthetic-phase5-guide.md`：预估/实际/MySQL CHILD/ES 均为 `8`（`3 PARENT + 8 CHILD`），`section_title`/`section_path` 非空且层级完整，无孤立标题子块，围栏代码块完整保留，20 行管道表拆分为 4 个子块且全部重复表头；混合检索父块扩展生效（`242 -> 312`、`452 -> 1372`）。
  - `synthetic-phase5-spec.docx`：预估/实际/MySQL CHILD/ES 均为 `6`（`3 PARENT + 6 CHILD`），Tika Word 结构解析生效、`section_title`/`section_path` 非空、列表与 18 行表格（拆分为 3 个子块且全部重复表头）正确落库；混合检索父块扩展生效（`471 -> 1322`）。
  - `synthetic-phase5-ocr.txt`（1537 字纯无标点中文）：预估/实际/MySQL CHILD/ES 均为 `3`（`1 PARENT + 3 CHILD`，子块长度 `511/614/617`，相邻重叠 `100/99` 字），无超长块；混合检索父块扩展生效（`614 -> 1537`）。
  - 上述 3 份合成文档均已通过 `DELETE /api/v1/documents/{fileMd5}` 彻底清理（MySQL/ES 归零、MinIO `404`），存量基线未受影响（剩余 `file_upload=19` 行、ES=`279` 条），阶段 3 期间 `logs/smartpai.2026-12-02.log` 零 `ERROR`、零 `WARN`、零异常堆栈。
- 未运行项与继续暂缓项：
  - 跨用户在线登录检索隔离：配置中无普通用户明文密码，本轮未伪造令牌或改动用户表；已核实合成文档权限字段严格落标 `userId=1, orgTag=admin, isPublic=false`（离线 `HybridSearchAccessControlTest` 7/7 已通过），如需在线跨用户复测待用户提供普通账号登录或授权新建临时测试账号。
  - 5 项 `@EnabledIfSystemProperty` 门控真实 ES 用例（`DocumentFreshnessIndexTest` 3 项、`HybridSearchAccessControlTest` 2 项）：硬编码依赖无认证独立集群 `taohybrid-sdd001-local`（及 `19002` 隔离 MinIO），不适用于当前带认证的开发 ES（`localhost:9201`），本轮未运行（`001`/`002` 历史验收已跑过）。
  - `specs/003` 真实语料/模型与付费评测、私有评测材料 D 盘备份、四期可选 MMR、以及 1~5 期 `git commit`/`push` 继续待用户确认。

### 2026-12-02 方案 A+B 真实 A/B 评测完成与主对话续接交接

- **分支与提交**：主工作区 `D:\codextest\TaoHybridRAG`，分支 `main`，最新本地提交 `aa3352c`（`feat: complete chunking optimization phases 1-5 with parent-child retrieval and structured chunking`，35 个文件已提交，**尚未 `git push`**）。
- **未提交 / 本地工作区文件**：
  - 新增正式评测报告：`docs/chunking-ab-evaluation.md`（待用户确认提交）。
  - 本文件更新：`specs/003-evidence-evaluation/STATUS.md`。
  - 本地被 `.gitignore` 忽略：`docs/resume.md`（已有一版初稿，待用 A+B 真实数据扩充为 6 条终版）。
  - 既有未跟踪目录：`.codex/`（保留，不提交）。
- **前置数据清理（经用户审批执行方案 1，可逆）**：
  - 将历史测试账号 `user_id=2` 重复上传的 9 份评测文档记录（MySQL `file_upload` 9 行、`document_vectors` 133 行、ES `02` 号文档 9 条）备份至 `.tmp/eval-ab/backup-user2-9docs.json` 后清理，保留 `user_id=1` 全部 10 份评测文档与 MinIO 原文件，解除三期单归属冲突拦截。
- **方案 A+B 四阶段实测结果（详情见 `docs/chunking-ab-evaluation.md`，原始产物在 `.tmp/eval-ab/`，后端全程 0 `ERROR`/0 `WARN`）**：
  - **分块与索引**：10 份语料由 `137` 旧块（ES 含 2 倍历史重复共 `270` 条）重索引升级为 `31 PARENT`（均值 `1,699` 字）+ `139 CHILD`（均值 `418` 字），ES 精确收敛为 `139` 条（`ES == CHILD` 10/10 对齐，`parentChunkId` 命中率 `0% -> 100%`），重索引耗时 `27.6s`、消耗 `27,568` Embedding Tokens。
  - **检索 A/B（`userId=1`, `topK=5`）**：`HYBRID_RRF` 跃升双数据集最优（新分块 + 消除历史 ES 2 倍重复联合贡献）——`hard-v2`（45 题）`Hit@1` `75.56% -> 86.67%`（+11.11 pp）、`Recall@5` `97.78% -> 100.00%`、`StrictHit@5` `100%`（45/45）、`MRR@5` `0.8452 -> 0.9230`、`nDCG@5` `0.8674 -> 0.9352`；`v2`（35 题）`Hit@1` `77.14% -> 91.43%`、`MRR@5` `0.8400 -> 0.9571`、`nDCG@5` `0.8613 -> 0.9573`（耗时 `-35.8%`）。`VECTOR`（`hard-v2`）`Hit@1` +4.44 pp、`MRR@5` +0.0259、耗时 `-57.0%`。`BM25`/`HYBRID` 在同构 HTML（`06`/`07`）间有 `-2.22 ~ -4.44 pp` Top-1 互换，`Hit@3/Hit@5/Recall@5` 零退化。
  - **父块扩展与延迟（`hard-v2` 45 题 `/api/v1/search/hybrid`）**：延迟 `P50` `368.1 -> 334.0ms`（-9.26%）、`P95` `735.9 -> 549.2ms`（-25.38%）；单条上下文 `+34.43%`（`1,156 -> 1,554` 字）、Top-5 总上下文 `+61.82%`（`2,774 -> 4,490` 字）。
  - **端到端 DeepSeek 20 题冻结集（`.tmp/eval-ab/e2e-20-frozen.jsonl`，SHA-256 `4433084822fd1ae63c3d3604c0db1a0447f9b7fe1ba433663c55551e89fba85a`，15 难答 + 5 域内不可答）**：
    - 质量零退化：15 可答题证据覆盖 `15/15`、MySQL 引用持久化一致 `15/15`、正文引用文件准确 `15/15`、事实 `PASS 15/15`、误拒 `0/15`；5 不可答题正确拒答 `5/5`、幻觉 `0/5`。
    - 效率与长尾收敛：全部 20 题 `TTFT P95` `3,428 -> 2,790ms`（-18.6%）、`Total P95` `8,104 -> 7,359ms`（-9.2%）；15 可答题 `TTFT P50/P95` `-4.9%/-15.9%`、`Total P95` `-10.2%`；`search_knowledge` 单次耗时 `P50/P95` `-33.9%/-45.6%`，调用总次数 `34 -> 31`（3 轮补检清零，`X06` 3→1 轮）；纯 20 题 `LLM` 消耗 `140,903 -> 154,704`（+9.8%），`EMBEDDING` `661 -> 645`（-2.4%）。
    - 暴露的边界改进点：`H21` 第 5 条触发 6,000 字硬上限截断为 1 字符；跨页父块 `referenceMappings` 仅存单页 `pageNumber` 缺 `pageStart~pageEnd` 区间；10 份评测语料均为 PDF/HTML 故 `section_title/section_path` 为 0。
- **授权边界**：
  - 用户已授权读取 `D:\codextest\模拟面试\简历信息\` 作为简历风格对齐参考（严禁将个人隐私写入仓库，未经确认不修改该目录文件）；
  - 尚未授权 `git push` 或改动业务源码；执行多步骤变更前沿用「子 Agent 分阶段执行 + 主对话逐阶段审查」模式，严禁写入 C 盘。
- **下一步明确动作**：
  1. 用本次真实 A+B 数据回填并扩充本地 `docs/resume.md`（对标 6 条高密度 Agent 应用开发写法，脱敏），同时提供可直接用于校招简历的终版文案（彻底替换旧简历中查无出处的 `0.69->0.86` 和 `0.65`）；
  2. 征询用户确认后提交 `docs/chunking-ab-evaluation.md` 与 `specs/003-evidence-evaluation/STATUS.md`（并确认是否 `git push`）；
  3. 按用户意愿决定是否排期修复报告第 6 节暴露的两个小工程边界（6,000 字尾部最小保留阈值、跨页父块 `pageStart~pageEnd` 区间）或继续推进 GraphRAG 路由优化。

### 2026-12-02 选项 A 两处工程边界离线交付

- **基线与提交状态**：`bfeb331`（含 `aa3352c` 分块 1~5 期及 `docs/chunking-ab-evaluation.md`、`STATUS.md`）已推送至 `origin/main`；本地 `docs/resume.md` 已更新为 6 条高密度脱敏版（仍在 `.gitignore` 忽略）。本轮选项 A 全部改动共 17 个源码/测试文件 + 本文件，均留在本地工作区未提交/未推送，继续保留 `.codex/`。
- **改动清单（三阶段子 Agent 实施 + 主对话逐阶段审查通过）**：
  - **阶段 1（检索扩展与模型层）**：`ChunkingProperties.java`、`application.yml`（新增 `file.parsing.retrieval-context-min-retain-length: 120`）、`SearchResult.java`（新增可空 `pageStart`/`pageEnd`，兼容全部旧构造器）、`DocumentVectorRepository.java`（新增按 `parentChunkId IN` 聚合子块最小/最大页码只读查询）、`RetrievalContextExpander.java`（尾部剩余预算 `< 120` 丢弃截断碎片，天然短块与首条保留；父块批量聚合/邻近窗口按覆盖块聚合 `pageStart~pageEnd`，查询异常静默降级单页）、`RetrievalContextExpanderTest.java`。
  - **阶段 2（问答、引用映射与接口层）**：`AgentToolRegistry.java`、`ChatHandler.java`、`DeepSeekClient.java`（三处上下文格式化器对齐 120 字符最小保留阈值，并输出跨页 `pages=Y-Z` / `上下文覆盖第Y-Z页`；`ReferenceInfo` 增量透传 `pageStart`/`pageEnd` 且兼容 12 参构造器与旧快照反序列化）、`DocumentController.java`（`/api/v1/documents/reference-detail` 增量返回 `pageStart`/`pageEnd`）、`LlmProviderRouter.java`（补充 1 句跨页引用口径提示）、`ChatHandlerReferenceMappingTest.java`、`AgentToolRegistryGraphRoutingTest.java`。
  - **阶段 3（前端适配）**：`frontend/src/typings/api.d.ts`、`frontend/src/views/chat/modules/chat-message.vue`、`frontend/src/views/chat/modules/reference-preview-page.vue`、`frontend/src/components/custom/file-preview.vue`（增量透传 `pageStart`/`pageEnd`；单页预览跳转仍锚定 `pageNumber`，仅跨页时在元信息栏补充展示「上下文覆盖第 Y-Z 页」，历史会话无回归）。
- **实际验证结果（日志均在 D 盘 `.tmp/option-a-fix/`）**：
  - **通过**：
    - 阶段 1 离线 Maven：`RetrievalContextExpanderTest` 14/14、`HybridSearchAccessControlTest` 7/9（2 真实 ES 跳过），另补充 `RagGraphRepositoryTest` 3/3 验证 Hibernate JPQL 解析通过（`stage1-maven.log`）。
    - 阶段 2 离线 H2 定向回归（8 个测试类）：共运行 94 项、89 通过、0 失败、0 错误、5 项依赖真实 ES 默认跳过（`stage2-maven.log`）。
    - 阶段 3 后端离线编译：`mvn -o -q -DskipTests compile` 退出码 `0`。
    - 阶段 3 前端全量类型检查：`pnpm exec vue-tsc --noEmit --skipLibCheck` 退出码 `0`（`stage3-typecheck.log`）。
    - 阶段 3 前端 ESLint（关闭既有环境缺失的 `prettier/prettier`）：`api.d.ts` 与 `reference-preview-page.vue` 0 error/0 warning；`file-preview.vue` 与 `chat-message.vue` 新增行 0 新增告警。
    - `git diff --check`：退出码 `0`。
  - **失败（既有环境配置问题）**：默认 `pnpm exec eslint ...` 因 `@soybeanjs/eslint-config` 无法解析 `prettier-plugin-jsdoc`（pnpm 未提升依赖）返回 `exit=2`，属既有环境问题（见 002 历史验收记录）。
  - **未运行**：实时栈 `H21`/`H01`/`X01` 接口与浏览器预览抽测未运行（核查本机 `localhost:8082` 与 `localhost:9528` 当前均未监听，按规范未自行启动服务）。待本地前后端启动后可直接抽测复验，或由用户确认是否提交/推送本次改动。


### 2026-12-03 选项 A 在线验收（部分通过）

- H21：原账号和题面、topK=5，混合检索 HTTP/业务码均为 200。4 条长度为 1682、1603、1537、1177，合计 5999 字；修复前第五条 1 字碎片消失。
- H01 / X01：在开发栈通过真实浏览器各新建一轮问答。两题首条奖学金 PDF 引用详情均为 HTTP 200，接口与 MySQL 持久化的页码一致。H01 锚定第 3 页，X01 锚定第 1 页，同一父块的四个子块覆盖第 1–4 页。旧回答的历史接口均为 200，旧映射保留原锚点、无范围；旧生成 ID 的引用详情均返回 404。
- 刷新历史页面后，H01 可点击的单页标记打开第 3 页，显示覆盖第 1–4 页；X01 另一份 PDF 的可点击引用打开第 2 页，显示覆盖第 1–3 页。两次 preview、page-preview 均为 200，均出现 PDF 画布。
- 验收未通过项：新 H01 的五处来源标记中，四处范围标记（第2-3页、第1-2页）显示为普通文本，仅单页标记可点。新 X01 首条来源的“第1-4页”也未生成链接，无法从该标记打开预览。现有 chat-message.vue 的 pagePattern 仅匹配单个页码。两题实时回答的点击闭环未验证通过。
- 下一步：补齐正文页码范围识别，点击后继续使用引用映射中的 pageNumber 锚点。优先用已持久化的两条新回答验证，再补实时点击回归。当前改动未提交、未推送。

### 2026-12-03 选项 A 跨页引用修复与在线验收完成

- `chat-message.vue` 已将同一来源标记中的跨页页码渲染为链接。预览使用引用映射中的 `pageNumber` 定位，覆盖区间仍由 `pageStart`、`pageEnd` 提供。
- 刷新历史页面后，原 H01 的 4 处、原 X01 的 3 处跨页标记均可识别为链接。抽点两题的奖学金 PDF，分别锚定第 3 页、第 1 页，均显示覆盖第 1–4 页。
- 等待会话创建完成后，在真实浏览器各发送一次 H01、X01。两题实时跨页链接均可打开，锚点与 WebSocket 完成帧的引用映射一致（第 3 页、第 1 页），均显示覆盖第 1–4 页。实时和历史抽点的 `preview`、`page-preview` 均返回 200，成功渲染 PDF 画布，无浏览器页面脚本异常。此前 H21 在线验收结果见上节。
- 前端类型检查和 5 项引用解析回归通过。默认 ESLint 仍因本地缺少 `prettier-plugin-jsdoc` 无法完成。当前改动待提交、推送。
