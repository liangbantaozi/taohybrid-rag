package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.service.chunk.ChunkingProperties;
import com.yizhaoqi.smartpai.service.chunk.ContextualPrefixBuilder;
import com.yizhaoqi.smartpai.service.chunk.DocumentChunker;
import com.yizhaoqi.smartpai.service.chunk.StructuredDocumentChunker;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Stage4ContextualPrefixTest {

    @Test
    void contextualPrefixBuilderBuildsIdempotentReadablePrefixAndStripsLosslessly() {
        ContextualPrefixBuilder builder = new ContextualPrefixBuilder();
        String raw = "试用期按上述标准的 80% 发放，次月 15 日随薪资到账。";

        String prefixed = builder.buildContextualText(
                "2026薪酬制度.pdf",
                "第四章 薪酬福利 > 4.3 研发岗补贴",
                "4.3 研发岗补贴",
                12,
                raw
        );

        assertEquals("【文档: 2026薪酬制度.pdf | 章节: 第四章 薪酬福利 > 4.3 研发岗补贴 | 页码: 第12页】\n" + raw, prefixed);
        // 幂等防重复拼接
        assertEquals(prefixed, builder.buildContextualText("2026薪酬制度.pdf", "其他", "其他", 12, prefixed));
        // 无损剥离还原纯净原文
        assertEquals(raw, ContextualPrefixBuilder.stripPrefix(prefixed));
        assertEquals(raw, ContextualPrefixBuilder.stripPrefix(raw));
    }

    @Test
    void pdfChunkerTracksHierarchicalHeadingsAcrossPagesWithoutAlteringRawChunkText() {
        ChunkingProperties props = new ChunkingProperties();
        props.setParentTargetSize(60);
        props.setChunkSize(50);
        props.setOverlapSize(0);
        props.setMinChunkSize(1);
        StructuredDocumentChunker chunker = new StructuredDocumentChunker(new DocumentChunker(props));

        List<StructuredDocumentChunker.PdfPage> pages = List.of(
                new StructuredDocumentChunker.PdfPage(1, "第四章 薪酬福利\n4.3 研发岗补贴\n正式员工每月享有研发专项补贴。"),
                new StructuredDocumentChunker.PdfPage(2, "试用期按上述标准的80%发放，次月15日随薪资到账。")
        );

        List<StructuredDocumentChunker.StructuredParent> parents = chunker.chunkPdfPages(pages, 1000);
        assertEquals(2, parents.size());

        StructuredDocumentChunker.StructuredChild page2Child = parents.get(1).children().get(0);
        assertEquals(2, page2Child.pageNumber());
        assertEquals("4.3 研发岗补贴", page2Child.sectionTitle());
        assertEquals("第四章 薪酬福利 > 4.3 研发岗补贴", page2Child.sectionPath());
        assertEquals("试用期按上述标准的80%发放，次月15日随薪资到账。", page2Child.text(),
                "PDF 子块原文必须保持纯净，不混入合成前缀");
    }

    @Test
    @SuppressWarnings("unchecked")
    void vectorizationServiceEmbedsAndIndexesConTraPrefixForEverySubChunkWhileKeepingDisplayAndAnchorClean() {
        EmbeddingClient embeddingClient = mock(EmbeddingClient.class);
        ElasticsearchService elasticsearchService = mock(ElasticsearchService.class);
        DocumentVectorRepository vectorRepo = mock(DocumentVectorRepository.class);
        FileUploadRepository uploadRepo = mock(FileUploadRepository.class);

        FileUpload upload = new FileUpload();
        upload.setFileMd5("md5-handbook");
        upload.setFileName("员工手册2026.pdf");
        when(uploadRepo.findFirstByFileMd5OrderByCreatedAtDesc("md5-handbook")).thenReturn(Optional.of(upload));

        DocumentVector child1 = new DocumentVector();
        child1.setFileMd5("md5-handbook");
        child1.setChunkId(1);
        child1.setChunkType(DocumentVector.CHILD);
        child1.setParentChunkId(10L);
        child1.setPageNumber(11);
        child1.setSectionTitle("4.3 研发岗补贴");
        child1.setSectionPath("第四章 薪酬福利 > 4.3 研发岗补贴");
        child1.setTextContent("4.3 研发岗补贴\n正式员工每月享有专项技术津贴。");
        child1.setAnchorText("正式员工每月享有专项技术津贴");

        // 第 2 个子块在切分后原文缺失文档名与章节主语
        DocumentVector child2 = new DocumentVector();
        child2.setFileMd5("md5-handbook");
        child2.setChunkId(2);
        child2.setChunkType(DocumentVector.CHILD);
        child2.setParentChunkId(10L);
        child2.setPageNumber(12);
        child2.setSectionTitle("4.3 研发岗补贴");
        child2.setSectionPath("第四章 薪酬福利 > 4.3 研发岗补贴");
        child2.setTextContent("试用期按上述标准的 80% 发放。");
        child2.setAnchorText("试用期按上述标准的 80% 发放");

        when(vectorRepo.existsByFileMd5AndUserIdNot("md5-handbook", "1")).thenReturn(false);
        when(vectorRepo.findSearchableChunksForOwner("md5-handbook", "1", "default", true))
                .thenReturn(List.of(child1, child2));
        when(embeddingClient.embedWithUsage(anyList(), eq("1"), eq(EmbeddingClient.UsageType.UPLOAD)))
                .thenReturn(new EmbeddingClient.EmbeddingUsageResult(
                        List.of(new float[]{0.1f, 0.2f}, new float[]{0.3f, 0.4f}),
                        64,
                        "dashscope:text-embedding-v4:2048"
                ));

        VectorizationService service = new VectorizationService();
        ReflectionTestUtils.setField(service, "embeddingClient", embeddingClient);
        ReflectionTestUtils.setField(service, "elasticsearchService", elasticsearchService);
        ReflectionTestUtils.setField(service, "documentVectorRepository", vectorRepo);
        ReflectionTestUtils.setField(service, "fileUploadRepository", uploadRepo);
        ReflectionTestUtils.setField(service, "contextualPrefixBuilder", new ContextualPrefixBuilder());
        ReflectionTestUtils.setField(service, "graphExtractionEnabled", false);
        ReflectionTestUtils.setField(service, "contextualPrefixEnabled", true);

        service.vectorize("md5-handbook", "1", "default", true);

        ArgumentCaptor<List<String>> embedTextsCaptor = ArgumentCaptor.forClass(List.class);
        verify(embeddingClient).embedWithUsage(embedTextsCaptor.capture(), eq("1"), any());
        List<String> embeddedTexts = embedTextsCaptor.getValue();
        assertEquals(2, embeddedTexts.size());
        assertTrue(embeddedTexts.get(1).startsWith("【文档: 员工手册2026.pdf | 章节: 第四章 薪酬福利 > 4.3 研发岗补贴 | 页码: 第12页】\n"),
                "第 2..N 个子块算向量时必须携带完整 ConTra 可读前缀");

        ArgumentCaptor<List<EsDocument>> esDocsCaptor = ArgumentCaptor.forClass(List.class);
        verify(elasticsearchService).bulkIndex(esDocsCaptor.capture());
        List<EsDocument> esDocs = esDocsCaptor.getValue();
        assertEquals(2, esDocs.size());

        EsDocument doc2 = esDocs.get(1);
        assertEquals("试用期按上述标准的 80% 发放。", doc2.getTextContent(),
                "EsDocument.textContent 必须保持纯净原文，防止污染前端展示与父块裁剪");
        assertEquals("试用期按上述标准的 80% 发放", doc2.getAnchorText(),
                "anchorText 必须保持纯净原文，确保前端 PDF 高亮不漂移");
        assertFalse(doc2.getTextContent().contains("【文档:"));
        assertTrue(doc2.getContextualText().contains("员工手册2026.pdf")
                && doc2.getContextualText().contains("4.3 研发岗补贴")
                && doc2.getContextualText().endsWith("试用期按上述标准的 80% 发放。"));
        assertEquals("第四章 薪酬福利 > 4.3 研发岗补贴", doc2.getSectionPath());
    }
}
