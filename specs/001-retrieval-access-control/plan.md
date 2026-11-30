# 001 检索访问控制实施计划

验收依据为已通过审核的 [spec.md](spec.md)。对照基线为 `513bc012b917e2a272afee8925ee96051513ee16`。执行状态见 [STATUS.md](STATUS.md)。

## 接口与权限

| 路径 | 验证入口 |
| --- | --- |
| 混合检索 | `HybridSearchService.searchWithPermission(query, userId, topK)` |
| 纯向量 | `HybridSearchService.searchVectorWithPermission(query, userId, topK)` |
| BM25 | `HybridSearchService.searchBm25WithPermission(query, userId, topK)` |
| 文本降级 | `searchWithPermission` 进入带权限的文本检索，并核对实际执行路径 |

以 `SearchResult` 的 `fileMd5` 和 `chunkId` 组合作为段落身份。使用已登录普通用户的身份和有效组织标签验证已批准的授权矩阵。生产修订保持现有公开签名和返回结构，主控审查混合结果及其后备路径是否均满足矩阵。登录态混合入口由 `SearchController` 调用，Agent 也复用同一服务方法。

## 依赖与验证

- 从现有 Compose 配置的 Elasticsearch 8.10.4 起步，在执行时核实实际版本。使用隔离实例、合成索引和固定向量，复用现有 Java ES 客户端和测试依赖。身份、标签、文件元数据及向量生成使用确定性的测试替身。
- 确认隔离 ES 可用后运行测试。容器或镜像缺失时记录状态，由主控确认资源恢复方案。所有 worktree、测试输出及缓存放在 D 盘。执行前确认 Docker 数据位置和 Maven 写入范围。
- 用同一测试版本分别验证基线与候选修订，保留路径证据及原始断言结果。基线若全部通过，记录本轮未复现，由主控决定是否需要生产改动。候选修订的四条路径均须通过规格断言。
- 若修订影响登录态 API 的实际返回，集成时再沿现有调用入口复核。运行态验证与服务集成测试分别记录。

## 文件边界与分组

以下路径为待批准范围。各任务执行前需由主控明确下发，超出范围的文件另行申请。

| 任务 | 拟允许写入的文件 | 分工 |
| --- | --- | --- |
| [001](tasks/001.md) | 自己的任务文件 | 轻量模型，环境盘点 |
| [002](tasks/002.md) | `src/test/java/com/yizhaoqi/smartpai/service/HybridSearchAccessControlTest.java` 和自己的任务文件 | 轻量模型执行，主控审查断言 |
| [003](tasks/003.md) | `src/main/java/com/yizhaoqi/smartpai/service/HybridSearchService.java` 和自己的任务文件 | 主控或高能力模型 |
| [004](tasks/004.md) | 自己的任务文件，由主控更新 `STATUS.md` | 主控审查与集成 |

001 的资源盘点可与 002 的样例和断言审阅并行。002 的实测依赖隔离资源就绪。003 等待 002 的基线结果及主控决定，004 等待前置任务审查和候选验证。并行写入时使用独立 D 盘 worktree，测试资源互相隔离。独立分支的结果在集成前登记到进度页。
