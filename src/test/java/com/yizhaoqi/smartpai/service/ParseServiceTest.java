package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.service.chunk.ChunkingProperties;
import com.yizhaoqi.smartpai.service.chunk.DocumentChunker;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFStyles;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTDecimalNumber;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPrGeneral;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTString;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTStyle;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STStyleType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.annotation.Transactional;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ParseService 的测试类
 * 主要测试 splitLongSentence 方法的功能
 */
@SpringBootTest
class ParseServiceTest {

    private final DocumentChunker documentChunker = new DocumentChunker(new ChunkingProperties());

    @Autowired
    private ParseService parseService;

    @Autowired
    private ChunkingProperties chunkingProperties;

    @Autowired
    private DocumentVectorRepository vectors;

    @PersistenceContext
    private EntityManager entityManager;

    @Test
    @Transactional
    void reparseReplacesLegacyAndPreviouslyPersistedRowsForSameOwner() throws Exception {
        String fileMd5 = UUID.randomUUID().toString().replace("-", "");
        String owner = "synthetic-owner";
        DocumentVector legacy = new DocumentVector();
        legacy.setFileMd5(fileMd5);
        legacy.setChunkId(1);
        legacy.setTextContent("Synthetic old text.");
        legacy.setUserId(owner);
        vectors.save(legacy);
        byte[] document = "<html><body>Synthetic replacement text.</body></html>".getBytes(StandardCharsets.UTF_8);

        parseService.parseAndSave(fileMd5, new ByteArrayInputStream(document), owner, "synthetic-org", false);
        List<DocumentVector> firstRows = persistedRows(fileMd5);
        assertEquals(2, firstRows.size());
        assertEquals(DocumentVector.PARENT, firstRows.get(0).getChunkType());
        assertNotEquals(legacy.getVectorId(), firstRows.get(1).getVectorId());

        parseService.parseAndSave(fileMd5, new ByteArrayInputStream(document), owner, "synthetic-org", false);
        List<DocumentVector> rows = persistedRows(fileMd5);
        assertEquals(List.of(-1, 1), rows.stream().map(DocumentVector::getChunkId).toList());
        DocumentVector parent = rows.get(0);
        DocumentVector child = rows.get(1);
        assertNotEquals(firstRows.get(0).getVectorId(), parent.getVectorId());
        assertEquals(DocumentVector.PARENT, parent.getChunkType());
        assertEquals(DocumentVector.CHILD, child.getChunkType());
        assertEquals(parent.getVectorId(), child.getParentChunkId());
        assertEquals("Synthetic replacement text.", child.getTextContent());
        assertEquals(List.of(child), vectors.findByFileMd5OrderByChunkIdAsc(fileMd5));
    }

    private List<DocumentVector> persistedRows(String fileMd5) {
        return entityManager.createQuery(
                        "select d from DocumentVector d where d.fileMd5 = :fileMd5 order by d.chunkId asc",
                        DocumentVector.class)
                .setParameter("fileMd5", fileMd5)
                .getResultList();
    }

    @Test
    void testSplitLongSentence_NormalChineseText() throws Exception {
        // 准备测试数据 - 正常中文文本
        String sentence = "这是一个测试句子，用来验证HanLP分词功能是否正常工作。我们需要确保它能够正确地进行语义切割，而不是简单的字符分割。";
        int chunkSize = 30;

        // 使用反射调用私有方法
        Method method = DocumentChunker.class.getDeclaredMethod("splitLongSentence", String.class, int.class);
        method.setAccessible(true);
        
        @SuppressWarnings("unchecked")
        List<String> result = (List<String>) method.invoke(documentChunker, sentence, chunkSize);

        // 验证结果
        assertNotNull(result, "分割结果不应为空");
        assertFalse(result.isEmpty(), "分割结果不应为空列表");
        
        // 验证每个分块的长度都不超过限制（除了最后一个可能较短）
        for (int i = 0; i < result.size() - 1; i++) {
            assertTrue(result.get(i).length() <= chunkSize, 
                "分块 " + i + " 的长度超过了限制: " + result.get(i).length());
        }
        
        // 验证所有分块拼接后等于原文
        String reconstructed = String.join("", result);
        assertEquals(sentence, reconstructed, "分割后重新拼接应该等于原文");
        
        // 打印结果用于调试
        System.out.println("原文长度: " + sentence.length());
        System.out.println("分块数量: " + result.size());
        for (int i = 0; i < result.size(); i++) {
            System.out.println("分块 " + i + " (长度:" + result.get(i).length() + "): " + result.get(i));
        }
    }

    @Test
    void testSplitLongSentence_ShortText() throws Exception {
        // 准备测试数据 - 短文本
        String sentence = "短文本测试";
        int chunkSize = 100;

        Method method = DocumentChunker.class.getDeclaredMethod("splitLongSentence", String.class, int.class);
        method.setAccessible(true);
        
        @SuppressWarnings("unchecked")
        List<String> result = (List<String>) method.invoke(documentChunker, sentence, chunkSize);

        // 验证结果 - 短文本应该只有一个分块
        assertEquals(1, result.size(), "短文本应该只有一个分块");
        assertEquals(sentence, result.get(0), "短文本分块内容应该等于原文");
    }

    @Test
    void testSplitLongSentence_EmptyText() throws Exception {
        // 准备测试数据 - 空文本
        String sentence = "";
        int chunkSize = 100;

        Method method = DocumentChunker.class.getDeclaredMethod("splitLongSentence", String.class, int.class);
        method.setAccessible(true);
        
        @SuppressWarnings("unchecked")
        List<String> result = (List<String>) method.invoke(documentChunker, sentence, chunkSize);

        // 验证结果 - 空文本应该返回空列表或包含一个空字符串
        assertTrue(result.isEmpty() || (result.size() == 1 && result.get(0).isEmpty()), 
            "空文本应该返回空列表或包含一个空字符串");
    }

    @Test
    void testSplitLongSentence_MixedLanguage() throws Exception {
        // 准备测试数据 - 中英文混合
        String sentence = "这是一个Chinese and English混合的text文本，用来测试mixed language处理能力。";
        int chunkSize = 25;

        Method method = DocumentChunker.class.getDeclaredMethod("splitLongSentence", String.class, int.class);
        method.setAccessible(true);
        
        @SuppressWarnings("unchecked")
        List<String> result = (List<String>) method.invoke(documentChunker, sentence, chunkSize);

        // 验证结果
        assertNotNull(result);
        assertFalse(result.isEmpty());
        
        // 验证拼接后等于原文
        String reconstructed = String.join("", result);
        assertEquals(sentence, reconstructed, "混合语言文本分割后重新拼接应该等于原文");
        
        System.out.println("混合语言测试 - 原文长度: " + sentence.length());
        System.out.println("分块数量: " + result.size());
        for (int i = 0; i < result.size(); i++) {
            System.out.println("分块 " + i + ": " + result.get(i));
        }
    }

    @Test
    void testSplitLongSentence_VerySmallChunkSize() throws Exception {
        // 准备测试数据 - 非常小的分块大小
        String sentence = "测试极小分块";
        int chunkSize = 3;

        Method method = DocumentChunker.class.getDeclaredMethod("splitLongSentence", String.class, int.class);
        method.setAccessible(true);
        
        @SuppressWarnings("unchecked")
        List<String> result = (List<String>) method.invoke(documentChunker, sentence, chunkSize);

        // 验证结果
        assertNotNull(result);
        assertFalse(result.isEmpty());
        
        // 验证拼接后等于原文
        String reconstructed = String.join("", result);
        assertEquals(sentence, reconstructed, "极小分块测试重新拼接应该等于原文");
    }

    @Test
    void testSplitLongSentence_LongText() throws Exception {
        // 准备测试数据 - 长文本
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            longText.append("这是一个很长的测试文本，用来验证HanLP分词在处理长文本时的性能和准确性。");
            longText.append("我们希望它能够智能地根据语义进行分割，而不是简单地按照字符数量进行切分。");
        }
        
        String sentence = longText.toString();
        int chunkSize = 50;

        Method method = DocumentChunker.class.getDeclaredMethod("splitLongSentence", String.class, int.class);
        method.setAccessible(true);
        
        @SuppressWarnings("unchecked")
        List<String> result = (List<String>) method.invoke(documentChunker, sentence, chunkSize);

        // 验证结果
        assertNotNull(result);
        assertTrue(result.size() > 1, "长文本应该被分割成多个块");
        
        // 验证拼接后等于原文
        String reconstructed = String.join("", result);
        assertEquals(sentence, reconstructed, "长文本分割后重新拼接应该等于原文");
        
        System.out.println("长文本测试 - 原文长度: " + sentence.length());
        System.out.println("分块数量: " + result.size());
    }

    @Test
    @Transactional
    void docxEndToEndPersistsHierarchySplitsTablesWithHeaderAndMatchesEstimate() throws Exception {
        String fileMd5 = randomMd5();
        byte[] docxBytes = createSyntheticDocxBytes(15);

        parseService.parseAndSave(fileMd5, new ByteArrayInputStream(docxBytes),
                "u-docx-it", "org-docx", true, "spec.docx");
        ParseService.EmbeddingEstimate estimate = parseService.estimateEmbeddingUsage(
                new ByteArrayInputStream(docxBytes), "spec.docx");

        entityManager.flush();
        entityManager.clear();

        List<DocumentVector> rows = persistedRows(fileMd5);
        List<DocumentVector> parents = filterByChunkType(rows, DocumentVector.PARENT);
        List<DocumentVector> children = filterByChunkType(rows, DocumentVector.CHILD);

        assertFalse(parents.isEmpty());
        assertTrue(children.size() >= 3, "Word 端到端应持久化包含正文与拆分表格的多个子块");
        assertEquals(children.size(), estimate.estimatedChunkCount());
        assertTrue(estimate.estimatedTokens() > 0);
        assertPersistedRelationsAndPermissions(parents, children, rows, fileMd5, "u-docx-it", "org-docx", true);
        assertEquals(children.stream().map(DocumentVector::getVectorId).toList(),
                vectors.findByFileMd5OrderByChunkIdAsc(fileMd5).stream().map(DocumentVector::getVectorId).toList());

        for (DocumentVector row : rows) {
            assertNotNull(row.getSectionTitle());
            assertFalse(row.getSectionTitle().isBlank());
            assertNotNull(row.getSectionPath());
            assertFalse(row.getSectionPath().isBlank());
        }

        List<String> paths = children.stream().map(DocumentVector::getSectionPath).distinct().toList();
        assertTrue(paths.contains("第一章 系统架构 > 1.1 核心能力"), "实际路径: " + paths);
        assertTrue(paths.contains("第一章 系统架构 > 1.2 配置参数表"), "实际路径: " + paths);

        for (DocumentVector child : children) {
            String trimmed = child.getTextContent().trim();
            assertNotEquals("第一章 系统架构", trimmed);
            assertNotEquals("1.1 核心能力", trimmed);
            assertNotEquals("1.2 配置参数表", trimmed);
        }

        String joinedChildren = children.stream().map(DocumentVector::getTextContent).collect(Collectors.joining("\n"));
        assertTrue(joinedChildren.contains("支持 Word 多级标题层级路径解析与追踪"));
        assertTrue(joinedChildren.contains("支持多行表格跨块切分并自动重复表头"));

        String expectedHeader = "| 参数名称 | 默认值 | 作用说明 |\n| --- | --- | --- |";
        List<DocumentVector> tableChildren = children.stream()
                .filter(c -> c.getTextContent().contains("| 参数名称 | 默认值 | 作用说明 |"))
                .toList();
        assertTrue(tableChildren.size() >= 2, "多行表格超过 chunkSize 后应切分为多个子块，实际=" + tableChildren.size());
        for (DocumentVector tableChild : tableChildren) {
            assertTrue(tableChild.getTextContent().contains(expectedHeader),
                    "落库表格子块必须重复包含表头: " + tableChild.getTextContent());
            assertEquals("1.2 配置参数表", tableChild.getSectionTitle());
            assertEquals("第一章 系统架构 > 1.2 配置参数表", tableChild.getSectionPath());
        }
    }

    @Test
    @Transactional
    void markdownEndToEndPersistsStructureCodeBlocksTablesAndMatchesEstimate() throws Exception {
        String fileMd5 = randomMd5();
        String codeBlock = """
                ```java
                // # 代码注释不应被识别为标题
                public Result handle(String requestId) {
                    return Result.ok(requestId);
                }
                ```""";
        StringBuilder tableBuilder = new StringBuilder();
        tableBuilder.append("| 指标项 | 阈值 | 处理策略 |\n| --- | --- | --- |\n");
        for (int i = 1; i <= 15; i++) {
            tableBuilder.append("| METRIC_").append(i)
                    .append(" | ").append(i * 5).append("ms")
                    .append(" | 第").append(i).append("项检索与上下文重排阶段的阈值告警和降级策略说明 |\n");
        }

        String markdown = """
                # 第一章 研发规范

                ## 1.1 接口实现

                接口需要保持幂等处理并输出结构化检索证据，确保父块回填上下文完整。

                %s

                ## 1.2 指标清单

                %s
                """.formatted(codeBlock, tableBuilder.toString());
        byte[] mdBytes = markdown.getBytes(StandardCharsets.UTF_8);

        parseService.parseAndSave(fileMd5, new ByteArrayInputStream(mdBytes),
                "u-md-it", "org-md", false, "guide.md");
        ParseService.EmbeddingEstimate estimate = parseService.estimateEmbeddingUsage(
                new ByteArrayInputStream(mdBytes), "guide.md");

        entityManager.flush();
        entityManager.clear();

        List<DocumentVector> rows = persistedRows(fileMd5);
        List<DocumentVector> parents = filterByChunkType(rows, DocumentVector.PARENT);
        List<DocumentVector> children = filterByChunkType(rows, DocumentVector.CHILD);

        assertFalse(parents.isEmpty());
        assertEquals(children.size(), estimate.estimatedChunkCount());
        assertTrue(estimate.estimatedTokens() > 0);
        assertPersistedRelationsAndPermissions(parents, children, rows, fileMd5, "u-md-it", "org-md", false);

        List<String> paths = children.stream().map(DocumentVector::getSectionPath).distinct().toList();
        assertTrue(paths.contains("第一章 研发规范 > 1.1 接口实现"), "实际路径: " + paths);
        assertTrue(paths.contains("第一章 研发规范 > 1.2 指标清单"), "实际路径: " + paths);

        for (DocumentVector child : children) {
            String trimmed = child.getTextContent().trim();
            assertNotEquals("# 第一章 研发规范", trimmed);
            assertNotEquals("## 1.1 接口实现", trimmed);
            assertNotEquals("## 1.2 指标清单", trimmed);
            assertNotEquals("# 代码注释不应被识别为标题", trimmed);
        }

        assertTrue(children.stream().anyMatch(c -> c.getTextContent().contains(codeBlock)),
                "围栏代码块应在落库子块中完整保留");

        String expectedHeader = "| 指标项 | 阈值 | 处理策略 |\n| --- | --- | --- |";
        List<DocumentVector> tableChildren = children.stream()
                .filter(c -> c.getTextContent().contains("| 指标项 | 阈值 | 处理策略 |"))
                .toList();
        assertTrue(tableChildren.size() >= 2, "Markdown 表格应切分为多个子块，实际=" + tableChildren.size());
        for (DocumentVector tableChild : tableChildren) {
            assertTrue(tableChild.getTextContent().contains(expectedHeader),
                    "落库表格子块必须重复包含表头: " + tableChild.getTextContent());
        }
    }

    @Test
    @Transactional
    void pdfMultiShortPagesAggregateIntoSharedParentWithOriginalPageNumbersInDb() throws Exception {
        String fileMd5 = randomMd5();
        ParseService target = AopTestUtils.getTargetObject(parseService);
        ParseService pdfParser = Mockito.spy(target);
        Mockito.doReturn(List.of(
                new ParseService.LiteParsePage(1, "第1页短文本：系统启动时完成知识库向量索引初始化。"),
                new ParseService.LiteParsePage(2, "第2页短文本：检索问答时按权限过滤并回填父块上下文。")))
                .when(pdfParser).parsePdfWithLiteParse(Mockito.any(InputStream.class));
        byte[] pdfBytes = "%PDF-1.7\n".getBytes(StandardCharsets.UTF_8);

        pdfParser.parseAndSave(fileMd5, new ByteArrayInputStream(pdfBytes),
                "u-pdf-it", "org-pdf", true, "short-pages.pdf");
        ParseService.EmbeddingEstimate estimate = pdfParser.estimateEmbeddingUsage(
                new ByteArrayInputStream(pdfBytes), "short-pages.pdf");

        entityManager.flush();
        entityManager.clear();

        List<DocumentVector> rows = persistedRows(fileMd5);
        List<DocumentVector> parents = filterByChunkType(rows, DocumentVector.PARENT);
        List<DocumentVector> children = filterByChunkType(rows, DocumentVector.CHILD);

        assertEquals(1, parents.size());
        assertEquals(2, children.size());
        assertEquals(2, estimate.estimatedChunkCount());
        assertPersistedRelationsAndPermissions(parents, children, rows, fileMd5, "u-pdf-it", "org-pdf", true);

        DocumentVector parent = parents.get(0);
        assertEquals(1, parent.getPageNumber());
        assertEquals(parent.getVectorId(), children.get(0).getParentChunkId());
        assertEquals(parent.getVectorId(), children.get(1).getParentChunkId());
        assertEquals(1, children.get(0).getPageNumber());
        assertEquals(2, children.get(1).getPageNumber());
        assertTrue(children.get(0).getTextContent().contains("第1页短文本"));
        assertTrue(children.get(1).getTextContent().contains("第2页短文本"));
    }

    @Test
    @Transactional
    void ocrUnpunctuatedAndLongTokenTextBoundsPersistedChunksAndMatchesEstimate() throws Exception {
        String fileMd5 = randomMd5();
        String unpunctuatedChinese = ("系统在没有标点符号的扫描件识别文本场景下需要依赖分词边界和固定长度兜底同时保留合理的上下文重叠窗口避免生成失控超长分块影响向量检索与父块回填效果"
                + "工程实践中扫描合同发票和历史归档文件经常丢失句号逗号与换行符因此必须在分块器中稳定完成分词切分与固定长度兜底").repeat(12);
        String longAlphanumeric = "TOK0123456789ABCDEF".repeat(45);
        byte[] txtBytes = (unpunctuatedChinese + "\n\n" + longAlphanumeric).getBytes(StandardCharsets.UTF_8);

        parseService.parseAndSave(fileMd5, new ByteArrayInputStream(txtBytes),
                "u-ocr-it", "org-ocr", false, "ocr-raw.txt");
        ParseService.EmbeddingEstimate estimate = parseService.estimateEmbeddingUsage(
                new ByteArrayInputStream(txtBytes), "ocr-raw.txt");

        entityManager.flush();
        entityManager.clear();

        List<DocumentVector> rows = persistedRows(fileMd5);
        List<DocumentVector> parents = filterByChunkType(rows, DocumentVector.PARENT);
        List<DocumentVector> children = filterByChunkType(rows, DocumentVector.CHILD);

        assertTrue(parents.size() >= 2, "长文本应聚合为多个父块，实际=" + parents.size());
        assertTrue(children.size() >= 4, "无标点中文与超长字母数字文本应切分为多个子块，实际=" + children.size());
        assertEquals(children.size(), estimate.estimatedChunkCount());
        assertTrue(estimate.estimatedTokens() > 0);
        assertPersistedRelationsAndPermissions(parents, children, rows, fileMd5, "u-ocr-it", "org-ocr", false);

        int maxAllowed = chunkingProperties.getChunkSize() + 2 * chunkingProperties.getOverlapSize() + 2;
        for (DocumentVector child : children) {
            assertTrue(child.getTextContent().length() <= maxAllowed,
                    "落库子块长度超限: " + child.getTextContent().length() + ", limit=" + maxAllowed);
        }
    }

    private String randomMd5() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private List<DocumentVector> filterByChunkType(List<DocumentVector> rows, String chunkType) {
        return rows.stream().filter(r -> chunkType.equals(r.getChunkType())).toList();
    }

    private void assertPersistedRelationsAndPermissions(
            List<DocumentVector> parents,
            List<DocumentVector> children,
            List<DocumentVector> allRows,
            String fileMd5,
            String userId,
            String orgTag,
            boolean isPublic) {
        Set<Long> parentIds = parents.stream().map(DocumentVector::getVectorId).collect(Collectors.toSet());
        for (DocumentVector child : children) {
            assertNotNull(child.getParentChunkId());
            assertTrue(parentIds.contains(child.getParentChunkId()));
            assertNotNull(child.getAnchorText());
            assertFalse(child.getAnchorText().isBlank());
        }
        for (DocumentVector row : allRows) {
            assertEquals(fileMd5, row.getFileMd5());
            assertEquals(userId, row.getUserId());
            assertEquals(orgTag, row.getOrgTag());
            assertEquals(isPublic, row.isPublic());
        }
    }

    private byte[] createSyntheticDocxBytes(int tableDataRows) throws Exception {
        try (XWPFDocument doc = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            XWPFStyles styles = doc.createStyles();
            addWordStyle(styles, "Heading1", "heading 1", 0);
            addWordStyle(styles, "Heading2", "heading 2", 1);
            addWordStyle(styles, "ListParagraph", "List Paragraph", -1);

            addStyledParagraph(doc, "Heading1", "第一章 系统架构");
            addStyledParagraph(doc, "Heading2", "1.1 核心能力");
            addStyledParagraph(doc, null, "本节详细说明文档解析、结构感知分块、表头重复保留以及向量持久化链路的实现规范与边界约束。");
            addStyledParagraph(doc, "ListParagraph", "- 支持 Word 多级标题层级路径解析与追踪");
            addStyledParagraph(doc, "ListParagraph", "- 支持多行表格跨块切分并自动重复表头");
            addStyledParagraph(doc, "Heading2", "1.2 配置参数表");

            XWPFTable table = doc.createTable(1 + tableDataRows, 3);
            setTableRow(table.getRow(0), "参数名称", "默认值", "作用说明");
            for (int i = 1; i <= tableDataRows; i++) {
                setTableRow(table.getRow(i),
                        "PARAM_" + i,
                        String.valueOf(i * 100),
                        "控制第" + i + "项结构化分块策略与向量持久化边界约束说明");
            }
            doc.write(out);
            return out.toByteArray();
        }
    }

    private void addWordStyle(XWPFStyles styles, String styleId, String name, int outlineLevel) {
        CTStyle ctStyle = CTStyle.Factory.newInstance();
        ctStyle.setType(STStyleType.PARAGRAPH);
        ctStyle.setStyleId(styleId);
        CTString styleName = CTString.Factory.newInstance();
        styleName.setVal(name);
        ctStyle.setName(styleName);
        if (outlineLevel >= 0) {
            CTPPrGeneral ppr = CTPPrGeneral.Factory.newInstance();
            CTDecimalNumber lvl = CTDecimalNumber.Factory.newInstance();
            lvl.setVal(BigInteger.valueOf(outlineLevel));
            ppr.setOutlineLvl(lvl);
            ctStyle.setPPr(ppr);
        }
        styles.addStyle(new XWPFStyle(ctStyle));
    }

    private void addStyledParagraph(XWPFDocument doc, String styleId, String text) {
        XWPFParagraph paragraph = doc.createParagraph();
        if (styleId != null) {
            paragraph.setStyle(styleId);
        }
        XWPFRun run = paragraph.createRun();
        run.setText(text);
    }

    private void setTableRow(XWPFTableRow row, String col1, String col2, String col3) {
        row.getCell(0).setText(col1);
        row.getCell(1).setText(col2);
        row.getCell(2).setText(col3);
    }
}
