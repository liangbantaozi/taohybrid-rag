package com.yizhaoqi.smartpai.service.chunk;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class StructuredDocumentChunkerTest {

    private ChunkingProperties properties;
    private DocumentChunker documentChunker;
    private StructuredDocumentChunker structuredChunker;

    @BeforeEach
    void setUp() {
        properties = new ChunkingProperties();
        properties.setParentTargetSize(2000);
        properties.setChunkSize(120);
        properties.setOverlapSize(20);
        properties.setMinChunkSize(10);
        documentChunker = new DocumentChunker(properties);
        structuredChunker = new StructuredDocumentChunker(documentChunker);
    }

    @Test
    void markdownMaintainsHeadingStackSectionPathAndPreventsOrphanHeadings() {
        properties.setChunkSize(60);
        properties.setOverlapSize(10);
        properties.setMinChunkSize(1);

        String markdown = """
                # 第一章 架构设计

                ## 1.1 核心模块

                这是第一段较长的说明内容，用来验证当标题后紧跟需要拆分的多句长段落时，标题仍然必须和首子块绑定在一起。第二句继续补充架构细节与边界条件，确保正文会被切成多个子块。

                ### 1.1.1 检索链路

                检索链路采用混合检索与父子回填。

                ## 1.2 部署说明

                支持本地开发与容器部署。
                """;

        List<StructuredDocumentChunker.StructuredParent> parents = structuredChunker.chunkMarkdown(markdown, 2000);

        assertEquals(3, parents.size());

        StructuredDocumentChunker.StructuredParent p1 = parents.get(0);
        assertEquals("1.1 核心模块", p1.sectionTitle());
        assertEquals("第一章 架构设计 > 1.1 核心模块", p1.sectionPath());
        assertTrue(p1.children().size() >= 2, "长段落应拆分为多个子块");
        assertTrue(p1.children().get(0).text().contains("# 第一章 架构设计"));
        assertTrue(p1.children().get(0).text().contains("## 1.1 核心模块"));
        assertTrue(p1.children().get(0).text().contains("这是第一段较长的说明内容"));
        for (StructuredDocumentChunker.StructuredChild child : p1.children()) {
            assertEquals("1.1 核心模块", child.sectionTitle());
            assertEquals("第一章 架构设计 > 1.1 核心模块", child.sectionPath());
            assertNotEquals("# 第一章 架构设计", child.text().trim());
            assertNotEquals("## 1.1 核心模块", child.text().trim());
        }

        StructuredDocumentChunker.StructuredParent p2 = parents.get(1);
        assertEquals("1.1.1 检索链路", p2.sectionTitle());
        assertEquals("第一章 架构设计 > 1.1 核心模块 > 1.1.1 检索链路", p2.sectionPath());
        assertEquals(1, p2.children().size());
        assertTrue(p2.children().get(0).text().contains("### 1.1.1 检索链路"));
        assertTrue(p2.children().get(0).text().contains("检索链路采用混合检索与父子回填。"));

        StructuredDocumentChunker.StructuredParent p3 = parents.get(2);
        assertEquals("1.2 部署说明", p3.sectionTitle());
        assertEquals("第一章 架构设计 > 1.2 部署说明", p3.sectionPath());
        assertEquals(1, p3.children().size());
        assertTrue(p3.children().get(0).text().contains("## 1.2 部署说明"));
        assertTrue(p3.children().get(0).text().contains("支持本地开发与容器部署。"));
    }

    @Test
    void markdownHandlesTrailingOrphanHeadingAndHeadingTruncation() {
        String longLevel1 = "甲".repeat(260);
        String longLevel2 = "乙".repeat(300);
        String markdown = "# " + longLevel1 + "\n\n## " + longLevel2 + "\n\n正文内容。\n\n## 末尾孤立标题";

        List<StructuredDocumentChunker.StructuredParent> parents = structuredChunker.chunkMarkdown(markdown, 2000);

        assertEquals(1, parents.size());
        StructuredDocumentChunker.StructuredParent parent = parents.get(0);
        assertNotNull(parent.sectionTitle());
        assertNotNull(parent.sectionPath());
        assertTrue(parent.sectionTitle().length() <= StructuredDocumentChunker.MAX_SECTION_TITLE_LENGTH);
        assertTrue(parent.sectionPath().length() <= StructuredDocumentChunker.MAX_SECTION_PATH_LENGTH);
        assertEquals(1, parent.children().size());
        assertTrue(parent.children().get(0).text().contains("## 末尾孤立标题"));

        // 仅含标题的文档应保底保留，不丢失内容
        List<StructuredDocumentChunker.StructuredParent> onlyHeading = structuredChunker.chunkMarkdown("# 仅标题文档", 2000);
        assertEquals(1, onlyHeading.size());
        assertEquals("仅标题文档", onlyHeading.get(0).sectionTitle());
        assertEquals(1, onlyHeading.get(0).children().size());
        assertEquals("# 仅标题文档", onlyHeading.get(0).children().get(0).text());
    }

    @Test
    void markdownPreservesFencedCodeBlocksAndIgnoresHeadingsInsideCode() {
        properties.setChunkSize(180);
        properties.setOverlapSize(20);

        String markdown = """
                ## 示例代码

                ```java
                // # 这不是标题
                # 也不是标题
                public class Demo {
                    public static void main(String[] args) {
                        System.out.println("a.b;c.");
                    }
                }
                ```

                ~~~python
                # python comment not heading
                def greet():
                    return "hello. world; ok."
                ~~~
                """;

        List<StructuredDocumentChunker.StructuredParent> parents = structuredChunker.chunkMarkdown(markdown, 2000);

        assertEquals(1, parents.size());
        StructuredDocumentChunker.StructuredParent parent = parents.get(0);
        assertEquals("示例代码", parent.sectionTitle());
        assertEquals("示例代码", parent.sectionPath());
        assertEquals(2, parent.children().size());

        String firstChild = parent.children().get(0).text();
        assertTrue(firstChild.startsWith("## 示例代码\n\n```java"));
        assertTrue(firstChild.contains("System.out.println(\"a.b;c.\");"));
        assertTrue(firstChild.endsWith("```"));

        String secondChild = parent.children().get(1).text();
        assertTrue(secondChild.startsWith("~~~python"));
        assertTrue(secondChild.contains("return \"hello. world; ok.\""));
        assertTrue(secondChild.endsWith("~~~"));
    }

    @Test
    void markdownOversizedFencedCodeBlockSplitsByLinesPreservingFences() {
        properties.setChunkSize(70);
        properties.setOverlapSize(10);

        String markdown = """
                ```java
                int firstValue = computeAlpha(1, 2);
                int secondValue = computeBeta(3, 4);
                int thirdValue = computeGamma(5, 6);
                System.out.println(firstValue + secondValue + thirdValue);
                ```
                """;

        List<StructuredDocumentChunker.StructuredParent> parents = structuredChunker.chunkMarkdown(markdown, 2000);

        assertEquals(1, parents.size());
        List<StructuredDocumentChunker.StructuredChild> children = parents.get(0).children();
        assertTrue(children.size() >= 2, "超长代码块应按行拆分");
        for (StructuredDocumentChunker.StructuredChild child : children) {
            assertTrue(child.text().startsWith("```java\n"), "每个代码子块应保留起始围栏: " + child.text());
            assertTrue(child.text().endsWith("\n```"), "每个代码子块应保留结束围栏: " + child.text());
        }
        String joined = String.join("\n", children.stream().map(StructuredDocumentChunker.StructuredChild::text).toList());
        assertTrue(joined.contains("int firstValue = computeAlpha(1, 2);"));
        assertTrue(joined.contains("System.out.println(firstValue + secondValue + thirdValue);"));
    }

    @Test
    void markdownTableChunksRepeatHeaderInEveryChildAndBindHeading() {
        properties.setChunkSize(85);
        properties.setOverlapSize(15);

        String markdown = """
                ## 价格清单

                | 服务名称 | 计费方式 | 说明 |
                | --- | --- | --- |
                | 向量检索 | 按次计费 | 支持混合检索与重排 |
                | 文档解析 | 按页计费 | 支持PDF与Word解析 |
                | 问答生成 | 按量计费 | 支持引用证据回溯 |
                | 审计日志 | 免费内置 | 记录关键操作轨迹 |
                """;

        List<StructuredDocumentChunker.StructuredParent> parents = structuredChunker.chunkMarkdown(markdown, 2000);

        assertEquals(1, parents.size());
        List<StructuredDocumentChunker.StructuredChild> children = parents.get(0).children();
        assertTrue(children.size() >= 2, "多行表格超过 chunkSize 时应切分为多个表格子块");

        assertTrue(children.get(0).text().startsWith("## 价格清单\n\n| 服务名称 | 计费方式 | 说明 |\n| --- | --- | --- |\n"));
        for (int i = 1; i < children.size(); i++) {
            assertTrue(children.get(i).text().startsWith("| 服务名称 | 计费方式 | 说明 |\n| --- | --- | --- |\n"),
                    "表格子块 " + i + " 必须重复保留表头: " + children.get(i).text());
        }

        String allTableText = String.join("\n", children.stream().map(StructuredDocumentChunker.StructuredChild::text).toList());
        assertTrue(allTableText.contains("向量检索"));
        assertTrue(allTableText.contains("文档解析"));
        assertTrue(allTableText.contains("问答生成"));
        assertTrue(allTableText.contains("审计日志"));
    }

    @Test
    void genericTableChunkingPreservesHeaderEvenForSingleOversizedRow() {
        List<List<String>> rows = List.of(
                List.of("字段", "取值说明"),
                List.of("超长字段", "这是一条单行就明显超过目标分块长度限制的复杂说明文本，用来验证单行超长时表头依然被完整保留且不会丢弃数据。"),
                List.of("普通字段", "简短说明")
        );

        List<String> chunks = structuredChunker.chunkTable(rows, 45);

        assertEquals(2, chunks.size());
        assertTrue(chunks.get(0).startsWith("| 字段 | 取值说明 |\n| --- | --- |\n| 超长字段 |"));
        assertTrue(chunks.get(0).contains("不会丢弃数据。"));
        assertTrue(chunks.get(1).startsWith("| 字段 | 取值说明 |\n| --- | --- |\n| 普通字段 | 简短说明 |"));
    }

    @Test
    void oversizedTableSplitsAcrossParentsWhileKeepingHeaderInEveryParentAndChild() {
        properties.setParentTargetSize(120);
        properties.setChunkSize(75);
        properties.setOverlapSize(10);

        String markdown = """
                ## 指标明细

                | 指标 | 说明 |
                | --- | --- |
                | 召回率 | 衡量相关片段是否进入候选集 |
                | 精确率 | 衡量返回结果中真正相关的比例 |
                | 延迟 | 衡量检索与重排的端到端耗时 |
                | 覆盖率 | 衡量多格式文档的结构化解析比例 |
                """;

        List<StructuredDocumentChunker.StructuredParent> parents = structuredChunker.chunkMarkdown(markdown, 120);

        assertTrue(parents.size() >= 2, "超长表格应拆分为多个父块");
        assertTrue(parents.get(0).text().startsWith("## 指标明细\n\n| 指标 | 说明 |\n| --- | --- |\n"));
        assertTrue(parents.get(0).children().get(0).text().startsWith("## 指标明细\n\n| 指标 | 说明 |\n| --- | --- |\n"));
        for (int i = 1; i < parents.size(); i++) {
            assertEquals("指标明细", parents.get(i).sectionTitle());
            assertEquals("指标明细", parents.get(i).sectionPath());
            assertTrue(parents.get(i).text().startsWith("| 指标 | 说明 |\n| --- | --- |\n"));
            for (StructuredDocumentChunker.StructuredChild child : parents.get(i).children()) {
                assertTrue(child.text().startsWith("| 指标 | 说明 |\n| --- | --- |\n"));
            }
        }
    }

    @Test
    void pdfShortPagesAggregateIntoSharedParentWhilePreservingChildPageNumbers() {
        properties.setParentTargetSize(100);
        properties.setChunkSize(60);
        properties.setOverlapSize(0);
        properties.setMinChunkSize(1);

        List<StructuredDocumentChunker.PdfPage> pages = List.of(
                new StructuredDocumentChunker.PdfPage(1, "第一页短内容。"),
                new StructuredDocumentChunker.PdfPage(2, "   \n  "),
                new StructuredDocumentChunker.PdfPage(3, "第三页短内容。"),
                new StructuredDocumentChunker.PdfPage(4, "第四页短内容。"),
                new StructuredDocumentChunker.PdfPage(5, "第五页是明显超过父块长度上限的长页正文。".repeat(8)),
                new StructuredDocumentChunker.PdfPage(6, "第六页收尾。")
        );

        List<StructuredDocumentChunker.StructuredParent> parents = structuredChunker.chunkPdfPages(pages, 1000);

        assertTrue(parents.size() >= 3);

        // 前三个非空短页（第 1、3、4 页）合并为一个父块
        StructuredDocumentChunker.StructuredParent aggregated = parents.get(0);
        assertEquals(1, aggregated.pageNumber());
        assertEquals("第一页短内容。\n\n第三页短内容。\n\n第四页短内容。", aggregated.text());
        assertEquals(3, aggregated.children().size());
        assertEquals(1, aggregated.children().get(0).pageNumber());
        assertEquals("第一页短内容。", aggregated.children().get(0).text());
        assertEquals(3, aggregated.children().get(1).pageNumber());
        assertEquals("第三页短内容。", aggregated.children().get(1).text());
        assertEquals(4, aggregated.children().get(2).pageNumber());
        assertEquals("第四页短内容。", aggregated.children().get(2).text());

        // 中间第 5 页长页独立拆分为多个父块，页码全部为 5
        for (int i = 1; i < parents.size() - 1; i++) {
            assertEquals(5, parents.get(i).pageNumber());
            for (StructuredDocumentChunker.StructuredChild child : parents.get(i).children()) {
                assertEquals(5, child.pageNumber());
            }
        }

        // 最后第 6 页独立成父块
        StructuredDocumentChunker.StructuredParent last = parents.get(parents.size() - 1);
        assertEquals(6, last.pageNumber());
        assertEquals(1, last.children().size());
        assertEquals(6, last.children().get(0).pageNumber());
        assertEquals("第六页收尾。", last.children().get(0).text());
    }

    @Test
    void pdfChunkingRemainsCompatibleWithSmallParentTargetSizeScenario() {
        properties.setChunkSize(40);
        properties.setParentTargetSize(9);
        properties.setOverlapSize(0);
        properties.setMinChunkSize(1);

        List<StructuredDocumentChunker.PdfPage> pages = List.of(
                new StructuredDocumentChunker.PdfPage(2, "甲页合成证据。续段正文。"),
                new StructuredDocumentChunker.PdfPage(3, " "),
                new StructuredDocumentChunker.PdfPage(5, "乙页合成证据。")
        );

        List<StructuredDocumentChunker.StructuredParent> parents = structuredChunker.chunkPdfPages(pages, 1048576);

        assertEquals(3, parents.size());
        assertEquals("甲页合成证据。", parents.get(0).text());
        assertEquals(2, parents.get(0).pageNumber());
        assertEquals(2, parents.get(0).children().get(0).pageNumber());

        assertEquals("续段正文。", parents.get(1).text());
        assertEquals(2, parents.get(1).pageNumber());
        assertEquals(2, parents.get(1).children().get(0).pageNumber());

        assertEquals("乙页合成证据。", parents.get(2).text());
        assertEquals(5, parents.get(2).pageNumber());
        assertEquals(5, parents.get(2).children().get(0).pageNumber());
    }

    @Test
    void wordStructuredBlocksAggregateSectionsListsAndTables() {
        properties.setChunkSize(90);
        properties.setOverlapSize(10);
        properties.setMinChunkSize(10);

        List<StructuredDocumentChunker.StructuredBlock> blocks = List.of(
                StructuredDocumentChunker.StructuredBlock.heading(1, "产品手册"),
                StructuredDocumentChunker.StructuredBlock.heading(2, "功能清单"),
                StructuredDocumentChunker.StructuredBlock.paragraph("本节介绍核心能力与配置项。"),
                StructuredDocumentChunker.StructuredBlock.list("- 支持多格式文档解析\n- 支持结构元数据保留"),
                StructuredDocumentChunker.StructuredBlock.table(List.of(
                        List.of("配置项", "默认值", "作用"),
                        List.of("parentTargetSize", "2000", "控制父块目标大小上限"),
                        List.of("chunkSize", "512", "控制子块切片长度上限"),
                        List.of("overlapSize", "100", "控制相邻子块重叠窗口")
                ))
        );

        List<StructuredDocumentChunker.StructuredParent> parents = structuredChunker.chunkStructuredBlocks(blocks, 2000);

        assertEquals(1, parents.size());
        StructuredDocumentChunker.StructuredParent parent = parents.get(0);
        assertEquals("功能清单", parent.sectionTitle());
        assertEquals("产品手册 > 功能清单", parent.sectionPath());
        assertTrue(parent.children().size() >= 3);

        // 首子块绑定标题、段落与列表
        StructuredDocumentChunker.StructuredChild first = parent.children().get(0);
        assertTrue(first.text().contains("产品手册"));
        assertTrue(first.text().contains("功能清单"));
        assertTrue(first.text().contains("本节介绍核心能力与配置项。"));
        assertTrue(first.text().contains("- 支持多格式文档解析"));

        // 后续表格子块全部重复保留表头并继承章节路径
        List<StructuredDocumentChunker.StructuredChild> tableChildren = parent.children().subList(1, parent.children().size());
        assertTrue(tableChildren.size() >= 2);
        for (StructuredDocumentChunker.StructuredChild tableChild : tableChildren) {
            assertEquals("功能清单", tableChild.sectionTitle());
            assertEquals("产品手册 > 功能清单", tableChild.sectionPath());
            assertTrue(tableChild.text().startsWith("| 配置项 | 默认值 | 作用 |\n| --- | --- | --- |\n"),
                    "Word 表格子块应重复表头: " + tableChild.text());
        }
    }

    @Test
    void documentChunkerHandlesOcrUnpunctuatedLongTextAndLongAlphanumericTokens() throws Exception {
        properties.setChunkSize(32);
        properties.setOverlapSize(8);
        properties.setMinChunkSize(6);

        // 1. 无标点超长中文 OCR 文本
        String ocrChinese = "系统在没有标点符号的扫描件识别文本场景下需要依赖分词边界和固定长度兜底同时保留合理的上下文重叠窗口避免生成失控超长分块影响向量检索效果"
                + "工程实践中扫描合同发票和历史归档文件经常丢失句号逗号与换行符因此必须在分块器中稳定完成分词切分与固定长度兜底并验证相邻分块重叠上下文连续性";
        List<String> ocrChunks = documentChunker.chunk(ocrChinese);

        assertTrue(ocrChunks.size() >= 4, "无标点 OCR 长文本应被切分为多个块，实际=" + ocrChunks.size());
        int maxAllowedWithOverlap = properties.getChunkSize() + 2 * properties.getOverlapSize() + 2;
        for (String chunk : ocrChunks) {
            assertTrue(chunk.length() <= maxAllowedWithOverlap,
                    "分块长度失控: " + chunk.length() + ", content=" + chunk);
        }
        // 验证相邻块存在重叠窗口（格式为 overlap + "\n\n" + body）
        for (int i = 1; i < ocrChunks.size(); i++) {
            assertTrue(ocrChunks.get(i).contains("\n\n"), "相邻分块应包含 overlap 分隔: " + ocrChunks.get(i));
            String overlapPrefix = ocrChunks.get(i).substring(0, ocrChunks.get(i).indexOf("\n\n"));
            assertFalse(overlapPrefix.isEmpty());
            assertTrue(overlapPrefix.length() <= properties.getOverlapSize());
            assertTrue(ocrChunks.get(i - 1).endsWith(overlapPrefix),
                    "overlap 应来自前一块尾部: prev=" + ocrChunks.get(i - 1) + ", overlap=" + overlapPrefix);
        }

        // 2. 超长连续英文/数字串（单 token > chunkSize）
        String longTokenSentence = "前缀" + "ABC123DEF456GHI789JKL012MNO345PQR678STU901VWX234YZ".repeat(3) + "后缀";
        Method splitLongSentence = DocumentChunker.class.getDeclaredMethod("splitLongSentence", String.class, int.class);
        splitLongSentence.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<String> rawParts = (List<String>) splitLongSentence.invoke(documentChunker, longTokenSentence, 24);
        assertEquals(longTokenSentence, String.join("", rawParts), "splitLongSentence 拼接后必须严格等于原句");
        for (String part : rawParts) {
            assertTrue(part.length() <= 24, "超长英文数字词切分后每块长度不得超过 chunkSize: " + part.length());
        }

        List<String> tokenChunks = documentChunker.chunk(longTokenSentence);
        assertTrue(tokenChunks.size() >= 4);
        for (String chunk : tokenChunks) {
            assertTrue(chunk.length() <= maxAllowedWithOverlap,
                    "超长英文数字串 chunk 长度超限: " + chunk.length());
        }
    }

    @Test
    void documentChunkerPreservesSurrogatePairsAcrossSplittingAndOverlap() throws Exception {
        properties.setChunkSize(6);
        properties.setOverlapSize(3);
        properties.setMinChunkSize(1);

        String emojiSentence = "abc\uD83D\uDE00def\uD83D\uDE80ghi\uD83D\uDD25jkl";
        Method splitLongSentence = DocumentChunker.class.getDeclaredMethod("splitLongSentence", String.class, int.class);
        splitLongSentence.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<String> splitParts = (List<String>) splitLongSentence.invoke(documentChunker, emojiSentence, 4);
        assertEquals(emojiSentence, String.join("", splitParts));
        for (String part : splitParts) {
            assertTrue(part.length() <= 4, "分块长度超限: " + part.length());
            assertNoBrokenSurrogates(part);
        }

        List<String> chunks = documentChunker.chunk(emojiSentence);
        assertTrue(chunks.size() >= 2);
        for (String chunk : chunks) {
            assertNoBrokenSurrogates(chunk);
        }
    }

    private void assertNoBrokenSurrogates(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue(i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1)),
                        "发现孤立高代理项 at " + i + " in " + text);
                i++;
            } else {
                assertFalse(Character.isLowSurrogate(c), "发现孤立低代理项 at " + i + " in " + text);
            }
        }
    }
}
