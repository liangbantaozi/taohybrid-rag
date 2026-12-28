package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.service.chunk.ContextualPrefixBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

// 向量化服务类
@Service
public class VectorizationService {

    private static final Logger logger = LoggerFactory.getLogger(VectorizationService.class);

    @Autowired
    private EmbeddingClient embeddingClient;

    @Autowired
    private ElasticsearchService elasticsearchService;

    @Autowired
    private DocumentVectorRepository documentVectorRepository;

    @Autowired
    private GraphExtractionService graphExtractionService;

    @Autowired
    private GraphDocumentStateService graphDocumentStateService;

    @Autowired(required = false)
    private FileUploadRepository fileUploadRepository;

    @Autowired(required = false)
    private ContextualPrefixBuilder contextualPrefixBuilder;

    @Value("${rag.graph.extraction-enabled:false}")
    private boolean graphExtractionEnabled;

    @Value("${rag.contextual-prefix.enabled:true}")
    private boolean contextualPrefixEnabled = true;

    /**
     * 执行向量化操作
     * @param fileMd5 文件指纹
     * @param userId 上传用户ID
     * @param orgTag 组织标签
     * @param isPublic 是否公开
     */
    public void vectorize(String fileMd5, String userId, String orgTag, boolean isPublic) {
        vectorizeWithUsage(fileMd5, userId, orgTag, isPublic, userId);
    }

    public void vectorize(String fileMd5, String userId, String orgTag, boolean isPublic, String requesterId) {
        vectorizeWithUsage(fileMd5, userId, orgTag, isPublic, requesterId);
    }

    public VectorizationUsageResult vectorizeWithUsage(String fileMd5, String userId, String orgTag, boolean isPublic, String requesterId) {
        try {
            logger.info("开始向量化文件，fileMd5: {}, userId: {}, orgTag: {}, isPublic: {}", 
                       fileMd5, userId, orgTag, isPublic);
                       
            if (documentVectorRepository.existsByFileMd5AndUserIdNot(fileMd5, userId)) {
                throw new IllegalStateException("文件指纹已被其他用户使用，无法向量化");
            }
            List<DocumentVector> chunks = documentVectorRepository.findSearchableChunksForOwner(
                    fileMd5, userId, orgTag, isPublic
            );
            if (chunks.isEmpty()) {
                if (documentVectorRepository.countByFileMd5(fileMd5) > 0) {
                    throw new IllegalStateException("文件分块的访问范围与向量化任务不一致");
                }
                logger.warn("未找到分块内容，fileMd5: {}", fileMd5);
                return new VectorizationUsageResult(0, 0, embeddingClient.currentModelVersion());
            }

            String sourceFileName = resolveFileNameQuietly(fileMd5);
            ContextualPrefixBuilder prefixBuilder = contextualPrefixBuilder != null
                    ? contextualPrefixBuilder
                    : new ContextualPrefixBuilder();

            // ConTra 范式：为每个子块（含第 2..N 子块与 PDF 跨页子块）构建可读上下文前缀用于向量化、BM25 与 Reranker，
            // 同时保持 EsDocument.textContent 与 anchorText 为纯净原文，不破坏前端引用高亮与邻近块重叠去重。
            List<String> contextualTexts = chunks.stream()
                    .map(chunk -> contextualPrefixEnabled
                            ? prefixBuilder.buildContextualText(
                                    sourceFileName,
                                    chunk.getSectionPath(),
                                    chunk.getSectionTitle(),
                                    chunk.getPageNumber(),
                                    chunk.getTextContent())
                            : chunk.getTextContent())
                    .toList();

            // 调用外部模型基于带可读上下文前缀的增强文本生成向量
            EmbeddingClient.EmbeddingUsageResult embeddingResult = embeddingClient.embedWithUsage(
                    contextualTexts,
                    requesterId,
                    EmbeddingClient.UsageType.UPLOAD
            );
            List<float[]> vectors = embeddingResult.vectors();

            // 构建 Elasticsearch 文档并存储（解耦纯净展示原文 textContent 与检索重排增强文本 contextualText）
            List<EsDocument> esDocuments = IntStream.range(0, chunks.size())
                    .mapToObj(i -> new EsDocument(
                            UUID.randomUUID().toString(),
                            fileMd5,
                            chunks.get(i).getChunkId(),
                            chunks.get(i).getTextContent(),
                            chunks.get(i).getPageNumber(),
                            chunks.get(i).getAnchorText(),
                            vectors.get(i),
                            embeddingResult.modelVersion(),
                            userId,
                            orgTag,
                            isPublic,
                            chunks.get(i).getParentChunkId(),
                            contextualTexts.get(i),
                            chunks.get(i).getSectionPath()
                    ))
                    .toList();

            elasticsearchService.bulkIndex(esDocuments); // 批量存储到 Elasticsearch

            rebuildGraphIfEnabled(fileMd5, userId, orgTag, isPublic);

            logger.info("向量化完成，fileMd5: {}", fileMd5);
            return new VectorizationUsageResult(
                    embeddingResult.totalTokens(),
                    chunks.size(),
                    embeddingResult.modelVersion()
            );
        } catch (Exception e) {
            logger.error("向量化失败，fileMd5: {}", fileMd5, e);
            String message = e.getMessage();
            if (message == null || message.isBlank()) {
                throw new RuntimeException("向量化失败", e);
            }
            throw new RuntimeException("向量化失败: " + message, e);
        }
    }

    private void rebuildGraphIfEnabled(String fileMd5, String userId, String orgTag, boolean isPublic) {
        if (!graphExtractionEnabled) {
            return;
        }

        try {
            if (!graphDocumentStateService.isAutoBuildAllowed(fileMd5, userId, orgTag, isPublic)) {
                logger.info("Graph RAG 抽取跳过，文件未启用建图: fileMd5={}", fileMd5);
                return;
            }
            graphDocumentStateService.markBuilding(fileMd5, userId, orgTag, isPublic);
            GraphExtractionService.GraphExtractionResult result = graphExtractionService.rebuildForFile(fileMd5, userId, orgTag, isPublic);
            graphDocumentStateService.markCompleted(fileMd5, result);
            logger.info(
                    "Graph RAG 抽取完成，fileMd5: {}, chunks: {}, entities: {}, mentions: {}, relations: {}, buildMs: {}",
                    fileMd5,
                    result.chunkCount(),
                    result.entityCount(),
                    result.mentionCount(),
                    result.relationCount(),
                    result.buildMs()
            );
        } catch (Exception e) {
            markGraphFailedSafely(fileMd5, e);
            logger.warn("Graph RAG 抽取失败，保持向量化结果返回，fileMd5: {}, error: {}", fileMd5, e.getMessage(), e);
        }
    }

    private void markGraphFailedSafely(String fileMd5, Exception extractionException) {
        try {
            graphDocumentStateService.markFailed(fileMd5, extractionException.getMessage());
        } catch (Exception stateException) {
            logger.warn(
                    "Graph RAG 失败状态标记失败，保持向量化结果返回，fileMd5: {}, error: {}",
                    fileMd5,
                    stateException.getMessage(),
                    stateException
            );
        }
    }
    private String resolveFileNameQuietly(String fileMd5) {
        if (fileUploadRepository == null || fileMd5 == null || fileMd5.isBlank()) {
            return null;
        }
        try {
            return fileUploadRepository.findFirstByFileMd5OrderByCreatedAtDesc(fileMd5)
                    .map(FileUpload::getFileName)
                    .orElse(null);
        } catch (Exception e) {
            logger.debug("查询文件名用于上下文前缀失败，降级仅使用章节与页码前缀: fileMd5={}", fileMd5);
            return null;
        }
    }

    public record VectorizationUsageResult(int actualEmbeddingTokens, int actualChunkCount, String modelVersion) {
    }
}
