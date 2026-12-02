package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.service.chunk.ChunkingProperties;
import com.yizhaoqi.smartpai.service.chunk.DocumentChunker;
import jakarta.persistence.EntityManager;

import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFStyles;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTDecimalNumber;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTPPrGeneral;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTString;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.CTStyle;
import org.openxmlformats.schemas.wordprocessingml.x2006.main.STStyleType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ParseService 的单元测试类 (不依赖Spring Context)
 * 专门测试 splitLongSentence 方法的功能
 */
class ParseServiceUnitTest {

    private final ChunkingProperties chunkingProperties = new ChunkingProperties();
    private final DocumentChunker documentChunker = new DocumentChunker(chunkingProperties);
    private ParseService parseService;

    @BeforeEach
    void setUp() {
        parseService = new ParseService(documentChunker);
        // 设置配置值
        chunkingProperties.setOverlapSize(0);
        chunkingProperties.setMinChunkSize(1);
        ReflectionTestUtils.setField(parseService, "bufferSize", 8192);
        ReflectionTestUtils.setField(parseService, "parentChunkSize", 1048576);
        ReflectionTestUtils.setField(parseService, "entityManager", mock(EntityManager.class));
        ReflectionTestUtils.setField(parseService, "maxMemoryThreshold", 0.8);
        ReflectionTestUtils.setField(parseService, "aliyunOcrEnabled", false);
        ReflectionTestUtils.setField(parseService, "aliyunOcrCallbackToken", "");
        ReflectionTestUtils.setField(parseService, "serverPort", 8081);
        ReflectionTestUtils.setField(parseService, "serverContextPath", "");
    }

    @Test
    void testSplitLongSentence_BasicFunctionality() throws Exception {
        // 测试基本功能
        String sentence = "这是一个测试句子，用来验证分词效果。";
        int chunkSize = 15;

        Method method = DocumentChunker.class.getDeclaredMethod("splitLongSentence", String.class, int.class);
        method.setAccessible(true);
        
        @SuppressWarnings("unchecked")
        List<String> result = (List<String>) method.invoke(documentChunker, sentence, chunkSize);

        assertNotNull(result);
        assertFalse(result.isEmpty());
        
        // 验证拼接后等于原文
        String reconstructed = String.join("", result);
        assertEquals(sentence, reconstructed);
        
        System.out.println("=== 基本功能测试 ===");
        System.out.println("原文: " + sentence + " (长度: " + sentence.length() + ")");
        System.out.println("分块数量: " + result.size());
        for (int i = 0; i < result.size(); i++) {
            System.out.println("分块 " + i + ": " + result.get(i) + " (长度: " + result.get(i).length() + ")");
        }
    }

    @Test
    void testSplitLongSentence_EdgeCases() throws Exception {
        Method method = DocumentChunker.class.getDeclaredMethod("splitLongSentence", String.class, int.class);
        method.setAccessible(true);

        // 测试空字符串
        @SuppressWarnings("unchecked")
        List<String> emptyResult = (List<String>) method.invoke(documentChunker, "", 100);
        assertTrue(emptyResult.isEmpty() || (emptyResult.size() == 1 && emptyResult.get(0).isEmpty()));

        // 测试单个字符
        @SuppressWarnings("unchecked")
        List<String> singleCharResult = (List<String>) method.invoke(documentChunker, "测", 10);
        assertEquals(1, singleCharResult.size());
        assertEquals("测", singleCharResult.get(0));

        // 测试很长的文本
        StringBuilder longText = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            longText.append("这是第").append(i).append("段文本。");
        }
        
        @SuppressWarnings("unchecked")
        List<String> longResult = (List<String>) method.invoke(documentChunker, longText.toString(), 30);
        assertTrue(longResult.size() > 1);
        
        // 验证拼接
        String reconstructed = String.join("", longResult);
        assertEquals(longText.toString(), reconstructed);

        System.out.println("=== 边界情况测试 ===");
        System.out.println("长文本分块数量: " + longResult.size());
    }

    @Test
    void testSplitLongSentence_ChunkSizeValidation() throws Exception {
        String sentence = "这是用来测试分块大小限制的句子，包含标点符号和数字123。";
        
        Method method = DocumentChunker.class.getDeclaredMethod("splitLongSentence", String.class, int.class);
        method.setAccessible(true);

        // 测试不同的分块大小
        int[] chunkSizes = {5, 10, 20, 50};
        
        for (int chunkSize : chunkSizes) {
            @SuppressWarnings("unchecked")
            List<String> result = (List<String>) method.invoke(documentChunker, sentence, chunkSize);
            
            // 验证每个分块（除了最后一个）都不超过限制
            for (int i = 0; i < result.size() - 1; i++) {
                assertTrue(result.get(i).length() <= chunkSize, 
                    "分块大小 " + chunkSize + " 时，分块 " + i + " 长度超限: " + result.get(i).length());
            }
            
            // 验证拼接结果
            String reconstructed = String.join("", result);
            assertEquals(sentence, reconstructed, "分块大小 " + chunkSize + " 时拼接结果不匹配");
            
            System.out.println("分块大小 " + chunkSize + " -> 分块数量: " + result.size());
        }
    }

    @Test
    void testSplitLongSentence_Performance() throws Exception {
        // 性能测试
        StringBuilder largeText = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            largeText.append("这是一个用于性能测试的长句子，包含各种中文字符和标点符号。");
        }
        
        String sentence = largeText.toString();
        int chunkSize = 100;
        
        Method method = DocumentChunker.class.getDeclaredMethod("splitLongSentence", String.class, int.class);
        method.setAccessible(true);

        long startTime = System.currentTimeMillis();
        
        @SuppressWarnings("unchecked")
        List<String> result = (List<String>) method.invoke(documentChunker, sentence, chunkSize);
        
        long endTime = System.currentTimeMillis();
        long duration = endTime - startTime;

        assertNotNull(result);
        assertTrue(result.size() > 1);
        
        // 验证拼接结果
        String reconstructed = String.join("", result);
        assertEquals(sentence, reconstructed);

        System.out.println("=== 性能测试 ===");
        System.out.println("原文长度: " + sentence.length());
        System.out.println("分块数量: " + result.size());
        System.out.println("处理时间: " + duration + "ms");
        
        // 性能断言：处理时间应该在合理范围内
        assertTrue(duration < 5000, "处理时间过长: " + duration + "ms");
    }

    @Test
    void testSplitTextIntoChunksWithSemantics_AddsSentenceOverlap() throws Exception {
        chunkingProperties.setOverlapSize(10);
        chunkingProperties.setMinChunkSize(1);

        String text = "第一句内容较长。第二句内容较长。第三句内容较长。第四句内容较长。";

        List<String> result = chunk(text, 20);

        assertEquals(2, result.size());
        assertEquals("第一句内容较长。第二句内容较长。", result.get(0));
        assertTrue(result.get(1).startsWith("第二句内容较长。\n\n第三句内容较长。"));
    }

    @Test
    void testSplitTextIntoChunksWithSemantics_MergesShortChunks() throws Exception {
        chunkingProperties.setOverlapSize(0);
        chunkingProperties.setMinChunkSize(10);

        String text = "标题\n\n第一句内容较长。第二句内容较长。第三句内容较长。";

        List<String> result = chunk(text, 20);

        assertFalse(result.contains("标题"));
        assertTrue(result.get(0).startsWith("标题\n\n第一句内容较长。"));
        assertTrue(result.stream().allMatch(chunk -> chunk != null && !chunk.isBlank()));
    }

    @Test
    void testSplitTextIntoChunksWithSemantics_EmptyTextReturnsNoChunks() throws Exception {
        assertTrue(chunk("", 16).isEmpty());
        assertTrue(chunk("   \n\n  ", 16).isEmpty());
    }

    @Test
    void streamingSaveAndEstimateUseTheSameOrderedChunks() throws Exception {
        chunkingProperties.setChunkSize(20);
        chunkingProperties.setOverlapSize(10);
        ReflectionTestUtils.setField(parseService, "parentChunkSize", 4096);
        DocumentVectorRepository vectors = mockVectorWrites();
        UsageQuotaService usage = mock(UsageQuotaService.class);
        ReflectionTestUtils.setField(parseService, "documentVectorRepository", vectors);
        ReflectionTestUtils.setField(parseService, "usageQuotaService", usage);
        String text = "第一句内容较长。第二句内容较长。第三句内容较长。第四句内容较长。";
        byte[] document = ("<html><head><meta charset=\"UTF-8\"></head><body>" + text + "</body></html>")
                .getBytes(StandardCharsets.UTF_8);
        List<String> expectedChunks = List.of(
                "第一句内容较长。第二句内容较长。",
                "第二句内容较长。\n\n第三句内容较长。第四句内容较长。");
        when(usage.estimateEmbeddingTokens(expectedChunks)).thenReturn(42);

        parseService.parseAndSave("synthetic-file", new ByteArrayInputStream(document), "synthetic-user", "synthetic-org", true);
        ParseService.EmbeddingEstimate estimate = parseService.estimateEmbeddingUsage(new ByteArrayInputStream(document));

        List<DocumentVector> rows = savedRows(vectors, 3);
        DocumentVector parent = rows.get(0);
        List<DocumentVector> children = rows.subList(1, 3);
        assertParent(parent, -1, text, null);
        assertChildren(children, List.of(1, 2), parent, expectedChunks);
        verify(vectors).deleteByFileMd5AndUserId("synthetic-file", "synthetic-user");
        assertEquals(List.of(expectedChunks.get(0), expectedChunks.get(1).replace("\n\n", " ")),
                children.stream().map(DocumentVector::getAnchorText).toList());
        for (DocumentVector row : rows) {
            assertEquals("synthetic-file", row.getFileMd5());
            assertEquals("synthetic-user", row.getUserId());
            assertEquals("synthetic-org", row.getOrgTag());
            assertTrue(row.isPublic());
            assertNull(row.getPageNumber());
        }
        verify(usage).estimateEmbeddingTokens(expectedChunks);
        assertEquals(new ParseService.EmbeddingEstimate(42, 2), estimate);
    }

    @Test
    void streamingSaveAndEstimateAccumulateAcrossBuffers() throws Exception {
        chunkingProperties.setChunkSize(40);
        chunkingProperties.setParentTargetSize(12);
        DocumentVectorRepository vectors = mockVectorWrites();
        UsageQuotaService usage = mock(UsageQuotaService.class);
        ReflectionTestUtils.setField(parseService, "documentVectorRepository", vectors);
        ReflectionTestUtils.setField(parseService, "usageQuotaService", usage);
        byte[] document = """
                <html><head><meta charset="UTF-8"></head>
                <body>第一批合成文档证据。第二批合成文档证据。</body></html>
                """.getBytes(StandardCharsets.UTF_8);
        List<String> firstBatch = List.of("第一批合成文档证据。");
        List<String> secondBatch = List.of("第二批合成文档证据。");
        when(usage.estimateEmbeddingTokens(firstBatch)).thenReturn(11);
        when(usage.estimateEmbeddingTokens(secondBatch)).thenReturn(23);

        parseService.parseAndSave("synthetic-file", new ByteArrayInputStream(document));
        ParseService.EmbeddingEstimate estimate = parseService.estimateEmbeddingUsage(new ByteArrayInputStream(document));

        List<DocumentVector> rows = savedRows(vectors, 4);
        assertParent(rows.get(0), -1, firstBatch.get(0), null);
        assertParent(rows.get(2), -2, secondBatch.get(0), null);
        assertChildren(List.of(rows.get(1)), List.of(1), rows.get(0), firstBatch);
        assertChildren(List.of(rows.get(3)), List.of(2), rows.get(2), secondBatch);
        verify(usage).estimateEmbeddingTokens(firstBatch);
        verify(usage).estimateEmbeddingTokens(secondBatch);
        assertEquals(new ParseService.EmbeddingEstimate(34, 2), estimate);
    }

    @Test
    void pdfSaveAndEstimateKeepPagesSeparateAndChunkIdsContinuous() throws Exception {
        chunkingProperties.setChunkSize(40);
        chunkingProperties.setParentTargetSize(9);
        DocumentVectorRepository vectors = mockVectorWrites();
        UsageQuotaService usage = mock(UsageQuotaService.class);
        ReflectionTestUtils.setField(parseService, "documentVectorRepository", vectors);
        ReflectionTestUtils.setField(parseService, "usageQuotaService", usage);
        ParseService pdfParser = spy(parseService);
        doReturn(List.of(new ParseService.LiteParsePage(2, "甲页合成证据。续段正文。"),
                new ParseService.LiteParsePage(3, " "), new ParseService.LiteParsePage(5, "乙页合成证据。")))
                .when(pdfParser).parsePdfWithLiteParse(any(InputStream.class));
        byte[] pdf = "%PDF-1.7\n".getBytes(StandardCharsets.UTF_8);
        when(usage.estimateEmbeddingTokens(List.of("甲页合成证据。"))).thenReturn(13);
        when(usage.estimateEmbeddingTokens(List.of("续段正文。"))).thenReturn(7);
        when(usage.estimateEmbeddingTokens(List.of("乙页合成证据。"))).thenReturn(29);

        pdfParser.parseAndSave("synthetic-file", new ByteArrayInputStream(pdf));
        assertEquals(new ParseService.EmbeddingEstimate(49, 3),
                pdfParser.estimateEmbeddingUsage(new ByteArrayInputStream(pdf)));
        verify(pdfParser, times(2)).parsePdfWithLiteParse(any(InputStream.class));

        List<DocumentVector> rows = savedRows(vectors, 6);
        assertParent(rows.get(0), -1, "甲页合成证据。", 2);
        assertParent(rows.get(2), -2, "续段正文。", 2);
        assertParent(rows.get(4), -3, "乙页合成证据。", 5);
        assertChildren(List.of(rows.get(1)), List.of(1), rows.get(0), List.of("甲页合成证据。"));
        assertChildren(List.of(rows.get(3)), List.of(2), rows.get(2), List.of("续段正文。"));
        assertChildren(List.of(rows.get(5)), List.of(3), rows.get(4), List.of("乙页合成证据。"));
        verify(usage).estimateEmbeddingTokens(List.of("甲页合成证据。"));
        verify(usage).estimateEmbeddingTokens(List.of("续段正文。"));
        verify(usage).estimateEmbeddingTokens(List.of("乙页合成证据。"));
    }

    @Test
    void parentGroupingKeepsParagraphBoundariesAcrossInputFragments() {
        chunkingProperties.setParentTargetSize(20);
        List<String> parents = new ArrayList<>();
        DocumentChunker.ParentGrouping grouping = documentChunker.parentGrouping(100, parents::add);

        grouping.append("1234567890abcdef\n");
        grouping.append("\n甲乙丙丁。");
        grouping.finish();

        assertEquals(List.of("1234567890abcdef", "甲乙丙丁。"), parents);
    }

    @Test
    void parentGroupingKeepsSurrogatePairsAtHardBoundaries() {
        chunkingProperties.setParentTargetSize(4);
        List<String> parents = new ArrayList<>();
        DocumentChunker.ParentGrouping grouping = documentChunker.parentGrouping(100, parents::add);

        grouping.append("abc\uD83D");
        grouping.append("\uDE00d");
        grouping.finish();

        assertEquals(List.of("abc", "\uD83D\uDE00d"), parents);
    }

    @Test
    void parseRejectsOtherOwnersBeforeChangingRows() throws Exception {
        DocumentVectorRepository vectors = mock(DocumentVectorRepository.class);
        ReflectionTestUtils.setField(parseService, "documentVectorRepository", vectors);
        when(vectors.existsByFileMd5AndUserIdNot("synthetic-file", "synthetic-user")).thenReturn(true);

        assertThrows(IllegalStateException.class, () -> parseService.parseAndSave("synthetic-file",
                new ByteArrayInputStream(new byte[0]), "synthetic-user", "synthetic-org", false));
        verify(vectors, never()).deleteByFileMd5AndUserId("synthetic-file", "synthetic-user");
        verify(vectors, never()).save(any(DocumentVector.class));
    }

    @Test
    void bindsChunkingDefaultsAndCanonicalProperties() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(ChunkingTestConfiguration.class);
        runner.run(context -> {
            ChunkingProperties properties = context.getBean(ChunkingProperties.class);
            assertEquals(2000, properties.getParentTargetSize());
            assertEquals(512, properties.getChunkSize());
            assertEquals(100, properties.getOverlapSize());
            assertEquals(100, properties.getMinChunkSize());
        });
        runner.withPropertyValues("file.parsing.chunk-size=128", "file.parsing.overlap-size=24",
                        "file.parsing.min-chunk-size=12", "file.parsing.parent-target-size=1800")
                .run(context -> {
                    ChunkingProperties properties = context.getBean(ChunkingProperties.class);
                    assertEquals(1800, properties.getParentTargetSize());
                    assertEquals(128, properties.getChunkSize());
                    assertEquals(24, properties.getOverlapSize());
                    assertEquals(12, properties.getMinChunkSize());
                });
    }

    @Test
    void bindsLegacyChunkingEnvironmentVariables() {
        new ApplicationContextRunner().withUserConfiguration(ChunkingTestConfiguration.class)
                .withInitializer(context -> context.getEnvironment().getPropertySources().replace(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                        new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                                Map.of("FILE_PARSING_CHUNK_SIZE", "144", "FILE_PARSING_OVERLAP_SIZE", "28",
                                        "FILE_PARSING_MIN_CHUNK_SIZE", "14"))))
                .run(context -> {
                    ChunkingProperties properties = context.getBean(ChunkingProperties.class);
                    assertEquals(144, properties.getChunkSize());
                    assertEquals(28, properties.getOverlapSize());
                    assertEquals(14, properties.getMinChunkSize());
                });
    }

    @Test
    void bindsLegacyChunkingValuesFromDotenvAndPrefersSystemEnvironment() {
        new ApplicationContextRunner().withUserConfiguration(ChunkingTestConfiguration.class)
                .withInitializer(context -> {
                    String environmentSourceName = StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME;
                    var sources = context.getEnvironment().getPropertySources();
                    sources.replace(environmentSourceName,
                            new SystemEnvironmentPropertySource(environmentSourceName,
                                    Map.of("FILE_PARSING_OVERLAP_SIZE", "36")));
                    sources.addAfter(environmentSourceName,
                            new SystemEnvironmentPropertySource("paismartDotenv",
                                    Map.of("FILE_PARSING_CHUNK_SIZE", "160", "FILE_PARSING_OVERLAP_SIZE", "32",
                                            "FILE_PARSING_MIN_CHUNK_SIZE", "16")));
                })
                .run(context -> {
                    ChunkingProperties properties = context.getBean(ChunkingProperties.class);
                    assertEquals(160, properties.getChunkSize());
                    assertEquals(36, properties.getOverlapSize());
                    assertEquals(16, properties.getMinChunkSize());
                });
    }

    @EnableConfigurationProperties(ChunkingProperties.class)
    static class ChunkingTestConfiguration {
    }

    @Test
    void testBuildLiteParseCommand_UsesJsonOutputAndOcrOptions() throws Exception {
        ReflectionTestUtils.setField(parseService, "liteParseCommand", "lit");
        ReflectionTestUtils.setField(parseService, "liteParseOcrEnabled", true);
        ReflectionTestUtils.setField(parseService, "liteParseOcrLanguage", "chi_sim+eng");
        ReflectionTestUtils.setField(parseService, "liteParseTessdataPath", "");
        ReflectionTestUtils.setField(parseService, "liteParseMaxPages", 200);
        ReflectionTestUtils.setField(parseService, "liteParseDpi", 180);
        ReflectionTestUtils.setField(parseService, "liteParseNumWorkers", 2);

        Method method = ParseService.class.getDeclaredMethod("buildLiteParseCommand", Path.class, Path.class);
        method.setAccessible(true);

        Path outputPath = Path.of("tmp", "output.json");

        @SuppressWarnings("unchecked")
        List<String> command = (List<String>) method.invoke(parseService, Path.of("tmp", "input.pdf"), outputPath);

        assertEquals("lit", command.get(0));
        assertTrue(command.contains("parse"));
        assertTrue(command.contains("--format"));
        assertTrue(command.contains("json"));
        int outputOptionIndex = command.indexOf("--output");
        assertTrue(outputOptionIndex >= 0);
        assertEquals(outputPath.toString(), command.get(outputOptionIndex + 1));
        assertTrue(command.contains("--ocr-language"));
        assertTrue(command.contains("chi_sim+eng"));
        assertFalse(command.contains("--ocr-server-url"));
        assertTrue(command.contains("--num-workers"));
        assertTrue(command.contains("2"));
        assertFalse(command.contains("--no-ocr"));
        assertFalse(command.contains("--tessdata-path"));
    }

    @Test
    void testBuildLiteParseCommand_AutoUsesInternalAliyunAdapterWhenEnabled() throws Exception {
        ReflectionTestUtils.setField(parseService, "liteParseCommand", "lit");
        ReflectionTestUtils.setField(parseService, "liteParseOcrEnabled", true);
        ReflectionTestUtils.setField(parseService, "liteParseOcrLanguage", "chi_sim");
        ReflectionTestUtils.setField(parseService, "aliyunOcrEnabled", true);
        ReflectionTestUtils.setField(parseService, "aliyunOcrCallbackToken", "token 1");
        ReflectionTestUtils.setField(parseService, "serverPort", 8081);
        ReflectionTestUtils.setField(parseService, "serverContextPath", "");
        ReflectionTestUtils.setField(parseService, "liteParseMaxPages", 200);
        ReflectionTestUtils.setField(parseService, "liteParseDpi", 300);
        ReflectionTestUtils.setField(parseService, "liteParseNumWorkers", 0);

        Method method = ParseService.class.getDeclaredMethod("buildLiteParseCommand", Path.class, Path.class);
        method.setAccessible(true);

        @SuppressWarnings("unchecked")
        List<String> command = (List<String>) method.invoke(parseService, Path.of("/tmp/input.pdf"), Path.of("/tmp/output.json"));

        assertTrue(command.contains("--ocr-server-url"));
        assertTrue(command.contains("http://127.0.0.1:8081/api/v1/internal/ocr/liteparse?token=token+1"));
    }

    @Test
    void testNormalizeLiteParseText_CleansChineseOcrSpacingAndPageFooter() throws Exception {
        String text = """
                哥们 明年

                  我 靠 TaoHybridRAG 拿 到 的 日 常实习

                  学 习 这人 么 快噢直接 用

                  我 把 派 聪明放 第 一 个了，  感 觉 面试 官 都 围绕这
                  问
                  个

                  No. 2 / 37
                测 试 RAG 文 档 ， 清 洗 空 白
                """;

        String normalized = normalizeLiteParseText(text);

        assertTrue(normalized.contains("哥们明年"));
        assertTrue(normalized.contains("我靠TaoHybridRAG拿到的日常实习"));
        assertTrue(normalized.contains("学习这人么快噢直接用"));
        assertTrue(normalized.contains("测试RAG文档，清洗空白"));
        assertFalse(normalized.contains("No. 2 / 37"));
    }

    @Test
    void testNormalizeLiteParseText_CleansAliyunOcrPageOneOutputBeforeEmbedding() throws Exception {
        String text = """
                    paismart-让天下所有的⾯渣都能逆袭

                ⼤家好，我是⼆哥呀。

                TaoHybridRAG 是 2025年 9 ⽉份上线的，截⽌到⽬前，已经取得了⾮常瞩⽬的成绩，我这⾥晒⼀下哈。


                二哥，目前靠着星球面渣逆袭+rag项目+球友分
                享优质面经侥幸oc了深圳招银网络和合肥科大讯飞
                java，但是十月还想冲一冲大厂，请问有机会吗，其
                实上面两家都是我线下面oc的，我个人也感觉自己
                线下发挥会好一些，想问问历年大中厂在10月国庆
                后还会陆续开展线下双选会的情况吗，谢谢二哥女


                14：26


                那必须有










                No. 1 / 37%
                """;

        String normalized = normalizeLiteParseText(text);

        assertTrue(normalized.contains("TaoHybridRAG是2025年9⽉份上线的"));
        assertTrue(normalized.contains("二哥，目前靠着星球面渣逆袭+rag项目+球友分"));
        assertTrue(normalized.contains("享优质面经侥幸oc了深圳招银网络和合肥科大讯飞"));
        assertTrue(normalized.contains("那必须有"));
        assertFalse(normalized.contains("No. 1 / 37"));
        assertFalse(normalized.contains("\n\n\n"));
    }

    @Test
    void previewNormalizeLiteParseText_PrintsBeforeAndAfter() throws Exception {
        String text = """
                哥们 明年

                  我 靠 TaoHybridRAG 拿 到 的 日 常实习

                  学 习 这人 么 快噢直接 用

                  我 把 派 聪明放 第 一 个了，  感 觉 面试 官 都 围绕这
                  问
                  个

                  No. 2 / 37
                """;

        System.out.println("=== LiteParse OCR 清洗前 ===");
        System.out.println(text);
        System.out.println("=== LiteParse OCR 清洗后 ===");
        System.out.println(normalizeLiteParseText(text));
    }

    @Test
    void previewNormalizeLiteParseText_PageOneSample() throws Exception {
        String text = """
                哥，  目 前 靠 着 星球 面 渣 逆 十       项    目
                二                                             十
                                             rag            球友分
                享     面经侥幸                   络
                优质     oc     了 深圳 招 银 网             和 合肥 科大讯 飞
                java， 但 是十月   还 想 冲 一 冲 大  厂 ，请    问有 机 会   吗 ，其
                实 上 面 两家 都 是 我 线 下     的   ， 我 个    人也       自己
                    面oc                                      感觉
                                                  大中厂在     月 国庆
                线 下 发 挥 会好 一  些 ，想 问问 历年       10
                后 还 会 陆续 开展 线 下 双 选 会 的 情况     吗    ，谢 谢 二 哥

                                           14:26

                                               有
                                               有

                                               No. 1 / 37
                """;

        System.out.println("=== LiteParse OCR 第1页清洗前 ===");
        System.out.println(text);
        System.out.println("=== LiteParse OCR 第1页清洗后 ===");
        System.out.println(normalizeLiteParseText(text));
    }

    @Test
    void docxEndToEndPreservesHierarchySplitsTablesWithHeaderAndMatchesEstimate() throws Exception {
        chunkingProperties.setParentTargetSize(2000);
        chunkingProperties.setChunkSize(140);
        chunkingProperties.setOverlapSize(10);
        chunkingProperties.setMinChunkSize(10);
        DocumentVectorRepository vectors = mockVectorWrites();
        UsageQuotaService usage = stubUsageEstimator();
        ReflectionTestUtils.setField(parseService, "documentVectorRepository", vectors);
        ReflectionTestUtils.setField(parseService, "usageQuotaService", usage);

        byte[] docxBytes = createSyntheticDocxBytes(6);

        parseService.parseAndSave("docx-md5", new ByteArrayInputStream(docxBytes),
                "u-docx", "org-alpha", true, "spec.docx");
        ParseService.EmbeddingEstimate estimate = parseService.estimateEmbeddingUsage(
                new ByteArrayInputStream(docxBytes), "spec.docx");

        List<DocumentVector> rows = captureSavedRows(vectors);
        List<DocumentVector> parents = filterByChunkType(rows, DocumentVector.PARENT);
        List<DocumentVector> children = filterByChunkType(rows, DocumentVector.CHILD);

        assertFalse(parents.isEmpty());
        assertTrue(children.size() >= 3, "Word 文档应生成包含正文与多块表格的子块");
        assertEquals(children.size(), estimate.estimatedChunkCount());
        assertTrue(estimate.estimatedTokens() > 0);
        assertParentChildRelationsAndPermissions(parents, children, rows, "docx-md5", "u-docx", "org-alpha", true);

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
        assertTrue(joinedChildren.contains("支持多级标题路径追踪"));
        assertTrue(joinedChildren.contains("支持表格切分与表头重复"));

        String expectedHeader = "| 参数名 | 默认值 | 作用说明 |\n| --- | --- | --- |";
        List<DocumentVector> tableChildren = children.stream()
                .filter(c -> c.getTextContent().contains("| 参数名 | 默认值 | 作用说明 |"))
                .toList();
        assertTrue(tableChildren.size() >= 2, "多行表格应拆分为多个子块，实际=" + tableChildren.size());
        for (DocumentVector tableChild : tableChildren) {
            assertTrue(tableChild.getTextContent().contains(expectedHeader),
                    "表格子块必须重复包含表头: " + tableChild.getTextContent());
            assertEquals("1.2 配置参数表", tableChild.getSectionTitle());
            assertEquals("第一章 系统架构 > 1.2 配置参数表", tableChild.getSectionPath());
        }
    }

    @Test
    void markdownEndToEndPreservesCodeBlocksSplitsTablesAndMatchesEstimate() throws Exception {
        chunkingProperties.setParentTargetSize(2000);
        chunkingProperties.setChunkSize(160);
        chunkingProperties.setOverlapSize(10);
        chunkingProperties.setMinChunkSize(10);
        DocumentVectorRepository vectors = mockVectorWrites();
        UsageQuotaService usage = stubUsageEstimator();
        ReflectionTestUtils.setField(parseService, "documentVectorRepository", vectors);
        ReflectionTestUtils.setField(parseService, "usageQuotaService", usage);

        String codeBlock = """
                ```java
                // # 代码注释不应被当作标题
                public String ping(String id) {
                    return "ok:" + id;
                }
                ```""";
        String markdown = """
                # 第一章 研发规范

                ## 1.1 接口实现

                接口需要保证幂等处理并输出结构化检索证据。

                %s

                ## 1.2 指标清单

                | 指标 | 阈值 | 说明 |
                | --- | --- | --- |
                | 召回率 | 0.90 | 衡量相关片段进入候选集的比例 |
                | 精确率 | 0.85 | 衡量命中片段中真正相关的比例 |
                | 响应耗时 | 500ms | 衡量检索与重排端到端延迟上限 |
                | 覆盖率 | 0.95 | 衡量多格式文档结构化解析比例 |
                | 完整率 | 1.00 | 衡量表格表头跨块重复保留比例 |
                """.formatted(codeBlock);
        byte[] mdBytes = markdown.getBytes(StandardCharsets.UTF_8);

        parseService.parseAndSave("md-md5", new ByteArrayInputStream(mdBytes),
                "u-md", "org-beta", false, "guide.md");
        ParseService.EmbeddingEstimate estimate = parseService.estimateEmbeddingUsage(
                new ByteArrayInputStream(mdBytes), "guide.md");

        List<DocumentVector> rows = captureSavedRows(vectors);
        List<DocumentVector> parents = filterByChunkType(rows, DocumentVector.PARENT);
        List<DocumentVector> children = filterByChunkType(rows, DocumentVector.CHILD);

        assertFalse(parents.isEmpty());
        assertEquals(children.size(), estimate.estimatedChunkCount());
        assertParentChildRelationsAndPermissions(parents, children, rows, "md-md5", "u-md", "org-beta", false);

        List<String> paths = children.stream().map(DocumentVector::getSectionPath).distinct().toList();
        assertTrue(paths.contains("第一章 研发规范 > 1.1 接口实现"));
        assertTrue(paths.contains("第一章 研发规范 > 1.2 指标清单"));

        for (DocumentVector child : children) {
            String trimmed = child.getTextContent().trim();
            assertNotEquals("# 第一章 研发规范", trimmed);
            assertNotEquals("## 1.1 接口实现", trimmed);
            assertNotEquals("## 1.2 指标清单", trimmed);
            assertNotEquals("# 代码注释不应被当作标题", trimmed);
        }

        assertTrue(children.stream().anyMatch(c -> c.getTextContent().contains(codeBlock)),
                "围栏代码块应完整保留");

        String expectedHeader = "| 指标 | 阈值 | 说明 |\n| --- | --- | --- |";
        List<DocumentVector> tableChildren = children.stream()
                .filter(c -> c.getTextContent().contains("| 指标 | 阈值 | 说明 |"))
                .toList();
        assertTrue(tableChildren.size() >= 2, "Markdown 表格应切分为多个子块，实际=" + tableChildren.size());
        for (DocumentVector tableChild : tableChildren) {
            assertTrue(tableChild.getTextContent().contains(expectedHeader),
                    "表格子块必须重复包含表头: " + tableChild.getTextContent());
        }
    }

    @Test
    void pdfMultiShortPagesAggregateIntoSingleParentWithOriginalPageNumbers() throws Exception {
        chunkingProperties.setParentTargetSize(500);
        chunkingProperties.setChunkSize(100);
        chunkingProperties.setOverlapSize(0);
        chunkingProperties.setMinChunkSize(1);
        DocumentVectorRepository vectors = mockVectorWrites();
        UsageQuotaService usage = stubUsageEstimator();
        ReflectionTestUtils.setField(parseService, "documentVectorRepository", vectors);
        ReflectionTestUtils.setField(parseService, "usageQuotaService", usage);

        ParseService pdfParser = spy(parseService);
        doReturn(List.of(
                new ParseService.LiteParsePage(1, "第1页短内容：初始化向量索引。"),
                new ParseService.LiteParsePage(2, "第2页短内容：回填父块上下文。")))
                .when(pdfParser).parsePdfWithLiteParse(any(InputStream.class));
        byte[] pdfBytes = "%PDF-1.7\n".getBytes(StandardCharsets.UTF_8);

        pdfParser.parseAndSave("pdf-short-md5", new ByteArrayInputStream(pdfBytes),
                "u-pdf", "org-gamma", true, "short.pdf");
        ParseService.EmbeddingEstimate estimate = pdfParser.estimateEmbeddingUsage(
                new ByteArrayInputStream(pdfBytes), "short.pdf");

        List<DocumentVector> rows = captureSavedRows(vectors);
        List<DocumentVector> parents = filterByChunkType(rows, DocumentVector.PARENT);
        List<DocumentVector> children = filterByChunkType(rows, DocumentVector.CHILD);

        assertEquals(1, parents.size());
        assertEquals(2, children.size());
        assertEquals(2, estimate.estimatedChunkCount());
        assertParentChildRelationsAndPermissions(parents, children, rows, "pdf-short-md5", "u-pdf", "org-gamma", true);

        DocumentVector parent = parents.get(0);
        assertEquals(1, parent.getPageNumber());
        assertEquals(parent.getVectorId(), children.get(0).getParentChunkId());
        assertEquals(parent.getVectorId(), children.get(1).getParentChunkId());
        assertEquals(1, children.get(0).getPageNumber());
        assertEquals(2, children.get(1).getPageNumber());
        assertTrue(children.get(0).getTextContent().contains("第1页短内容"));
        assertTrue(children.get(1).getTextContent().contains("第2页短内容"));
    }

    @Test
    void ocrUnpunctuatedAndLongTokenTextBoundsChunkLengthsAndMatchesEstimate() throws Exception {
        chunkingProperties.setParentTargetSize(600);
        chunkingProperties.setChunkSize(48);
        chunkingProperties.setOverlapSize(8);
        chunkingProperties.setMinChunkSize(6);
        DocumentVectorRepository vectors = mockVectorWrites();
        UsageQuotaService usage = stubUsageEstimator();
        ReflectionTestUtils.setField(parseService, "documentVectorRepository", vectors);
        ReflectionTestUtils.setField(parseService, "usageQuotaService", usage);

        String unpunctuatedChinese = "系统在没有标点符号的扫描件识别文本场景下需要依赖分词边界和固定长度兜底同时保留合理的上下文重叠窗口避免生成失控超长分块影响向量检索与父块上下文回填效果"
                + "工程实践中扫描合同发票和历史归档文件经常丢失句号逗号与换行符因此必须在分块器中稳定完成分词切分与固定长度兜底";
        String longAlphanumeric = "ABC123DEF456GHI789JKL012".repeat(6);
        byte[] txtBytes = (unpunctuatedChinese + "\n\n" + longAlphanumeric).getBytes(StandardCharsets.UTF_8);

        parseService.parseAndSave("ocr-md5", new ByteArrayInputStream(txtBytes),
                "u-ocr", "org-delta", false, "ocr-raw.txt");
        ParseService.EmbeddingEstimate estimate = parseService.estimateEmbeddingUsage(
                new ByteArrayInputStream(txtBytes), "ocr-raw.txt");

        List<DocumentVector> rows = captureSavedRows(vectors);
        List<DocumentVector> parents = filterByChunkType(rows, DocumentVector.PARENT);
        List<DocumentVector> children = filterByChunkType(rows, DocumentVector.CHILD);

        assertFalse(parents.isEmpty());
        assertTrue(children.size() >= 6, "无标点长文本与超长字母数字串应被稳定切分为多个子块，实际=" + children.size());
        assertEquals(children.size(), estimate.estimatedChunkCount());
        assertParentChildRelationsAndPermissions(parents, children, rows, "ocr-md5", "u-ocr", "org-delta", false);

        int maxAllowed = 48 + 2 * 8 + 2;
        for (DocumentVector child : children) {
            assertTrue(child.getTextContent().length() <= maxAllowed,
                    "子块长度超限: " + child.getTextContent().length() + ", content=" + child.getTextContent());
        }
    }

    @SuppressWarnings("unchecked")
    private UsageQuotaService stubUsageEstimator() {
        UsageQuotaService usage = mock(UsageQuotaService.class);
        when(usage.estimateEmbeddingTokens(anyList())).thenAnswer(invocation -> {
            List<String> texts = (List<String>) invocation.getArgument(0);
            return texts.stream().mapToInt(String::length).sum();
        });
        return usage;
    }

    private List<DocumentVector> captureSavedRows(DocumentVectorRepository vectors) {
        ArgumentCaptor<DocumentVector> saved = ArgumentCaptor.forClass(DocumentVector.class);
        verify(vectors, atLeastOnce()).save(saved.capture());
        return saved.getAllValues();
    }

    private List<DocumentVector> filterByChunkType(List<DocumentVector> rows, String chunkType) {
        return rows.stream().filter(r -> chunkType.equals(r.getChunkType())).toList();
    }

    private void assertParentChildRelationsAndPermissions(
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
            addStyledParagraph(doc, null, "本节介绍文档解析、结构感知分块与向量持久化链路。");
            addStyledParagraph(doc, "ListParagraph", "- 支持多级标题路径追踪");
            addStyledParagraph(doc, "ListParagraph", "- 支持表格切分与表头重复");
            addStyledParagraph(doc, "Heading2", "1.2 配置参数表");

            XWPFTable table = doc.createTable(1 + tableDataRows, 3);
            setTableRow(table.getRow(0), "参数名", "默认值", "作用说明");
            for (int i = 1; i <= tableDataRows; i++) {
                setTableRow(table.getRow(i),
                        "PARAM_" + i,
                        String.valueOf(i * 100),
                        "控制第" + i + "项结构化分块与向量持久化行为说明");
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

    private DocumentVectorRepository mockVectorWrites() {
        DocumentVectorRepository vectors = mock(DocumentVectorRepository.class);
        AtomicLong nextId = new AtomicLong(100);
        when(vectors.save(any(DocumentVector.class))).thenAnswer(invocation -> {
            DocumentVector row = invocation.getArgument(0);
            row.setVectorId(nextId.getAndIncrement());
            return row;
        });
        return vectors;
    }

    private List<DocumentVector> savedRows(DocumentVectorRepository vectors, int count) {
        ArgumentCaptor<DocumentVector> saved = ArgumentCaptor.forClass(DocumentVector.class);
        verify(vectors, times(count)).save(saved.capture());
        return saved.getAllValues();
    }

    private void assertParent(DocumentVector parent, int chunkId, String text, Integer pageNumber) {
        assertEquals(DocumentVector.PARENT, parent.getChunkType());
        assertEquals(chunkId, parent.getChunkId());
        assertEquals(text, parent.getTextContent());
        assertEquals(pageNumber, parent.getPageNumber());
        assertNull(parent.getParentChunkId());
    }

    private void assertChildren(List<DocumentVector> children, List<Integer> ids, DocumentVector parent,
            List<String> texts) {
        assertEquals(ids, children.stream().map(DocumentVector::getChunkId).toList());
        assertEquals(texts, children.stream().map(DocumentVector::getTextContent).toList());
        for (DocumentVector child : children) {
            assertEquals(DocumentVector.CHILD, child.getChunkType());
            assertEquals(parent.getVectorId(), child.getParentChunkId());
            assertEquals(parent.getPageNumber(), child.getPageNumber());
        }
    }

    private List<String> chunk(String text, int chunkSize) {
        chunkingProperties.setChunkSize(chunkSize);
        return documentChunker.chunk(text);
    }

    private String normalizeLiteParseText(String text) throws Exception {
        Method method = ParseService.class.getDeclaredMethod("normalizeLiteParseText", String.class);
        method.setAccessible(true);
        return (String) method.invoke(parseService, text);
    }
}
