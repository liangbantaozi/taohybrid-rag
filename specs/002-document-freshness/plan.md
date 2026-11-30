# 002 文档新鲜度实施计划

依据 [规格](spec.md)，从 `82d9d14` 开始。各任务串行使用 D 盘工作区和隔离依赖，按 [进度](STATUS.md) 核对实际可用内存。

| 任务 | 本轮写入范围 | 验证入口 |
| --- | --- | --- |
| [001 索引层实测](tasks/001.md) | `src/test/java/com/yizhaoqi/smartpai/service/DocumentFreshnessIndexTest.java`、本任务文件 | `ElasticsearchService.bulkIndex`、`deleteByFileMd5`、已授权检索 |
| [002 缓存、引用与会话](tasks/002.md) | 本任务文件、`src/test/java/com/yizhaoqi/smartpai/service/DocumentFreshnessOrgCacheTest.java`、`src/test/java/com/yizhaoqi/smartpai/service/DocumentFreshnessApplicationTest.java`。首次联调覆盖真实 MySQL、Redis 和生产 Web 入口切片。经用户确认，修订范围增加 `ConversationController.java`、`ConversationService.java` 和 `reference-preview-page.vue`。 | 文档重建和删除、用户组织成员变更、引用预览、会话重开 |
| 阶段集成 | `STATUS.md` 和本阶段已审查的交付 | 复核实测结果、剩余路径及 GitHub 发布门槛 |

索引测试使用已核实的本地 Elasticsearch 8.10.4，唯一合成索引以及固定向量或关键词。引用和会话重开采用真实 MySQL、Redis、生产 HTTP 控制器及无头浏览器组件分层验证，分别记录各层的替身边界。若发现跨模块生产改动，先登记方案、涉及文件与影响。
