package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import co.elastic.clients.transport.ElasticsearchTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.client.RerankClient;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.chunk.ContextualPrefixBuilder;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Stage5DynamicRrfRerankTest {

    @Test
    void queryWeightAnalyzerDistinguishesSemanticNaturalFromExactCodeAndClauses() {
        QueryWeightAnalyzer analyzer = new QueryWeightAnalyzer();

        QueryWeightAnalyzer.WeightProfile colloquial = analyzer.analyze("出差住酒店最多能报多少钱");
        assertEquals("SEMANTIC_NATURAL", colloquial.profileName());
        assertTrue(colloquial.denseWeight() > colloquial.bm25Weight(), "口语语义查询应由稠密向量占高权重");

        QueryWeightAnalyzer.WeightProfile errorCode = analyzer.analyze("升级 v2.3.1 后报错 ERR_CONN_REFUSED 怎么排查");
        assertEquals("EXACT_IDENTIFIER", errorCode.profileName());
        assertTrue(errorCode.bm25Weight() > errorCode.denseWeight(), "错误码与版本号查询应切换至 BM25 高权重");

        QueryWeightAnalyzer.WeightProfile legalArticle = analyzer.analyze("《员工手册》第十二条的免责条款是什么");
        assertEquals("EXACT_IDENTIFIER", legalArticle.profileName());
        assertTrue(legalArticle.bm25Weight() > legalArticle.denseWeight());
    }

    @Test
    void rerankClientSupportsDashScopeAndStandardFormatsAndDegradesCleanlyWithoutKey() throws Exception {
        RerankClient dashScopeNoKey = new RerankClient(
                new ObjectMapper(), null, true, "auto",
                "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank",
                "", "gte-rerank-v2", 1500
        );
        assertFalse(dashScopeNoKey.isOperational(), "云端 DashScope 未配 Key 时应判定不可用以便直接无感回退 RRF");
        assertTrue(dashScopeNoKey.rerank("测试", List.of("doc1"), 1).isEmpty());

        RerankClient parserClient = new RerankClient(
                new ObjectMapper(), null, true, "auto",
                "http://localhost:8000/v1/rerank",
                "", "bge-reranker-v2-m3", 1500
        );
        assertTrue(parserClient.isOperational(), "本地自托管开源重排服务无需强制云端 API Key");

        Map<String, Object> dashPayload = parserClient.buildRequestBody("报销标准", List.of("a", "b"), 2, true);
        assertTrue(dashPayload.containsKey("input"));
        assertTrue(dashPayload.containsKey("parameters"));

        List<RerankClient.RerankScore> dashParsed = parserClient.parseResponse(
                "{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.21},{\"index\":1,\"relevance_score\":0.94}]}}",
                2
        );
        assertEquals(2, dashParsed.size());
        assertEquals(1, dashParsed.get(0).index());
        assertEquals(0.94d, dashParsed.get(0).relevanceScore(), 1e-6);

        List<RerankClient.RerankScore> standardParsed = parserClient.parseResponse(
                "{\"results\":[{\"index\":1,\"relevance_score\":0.88},{\"index\":0,\"relevance_score\":0.31}]}",
                2
        );
        assertEquals(1, standardParsed.get(0).index());
        assertEquals(0.88d, standardParsed.get(0).relevanceScore(), 1e-6);
    }

    @Test
    @SuppressWarnings("unchecked")
    void parallelDynamicRrfRescuesParaphraseSemanticHitFeedsConTraPrefixToRerankerAndDegradesOnFailure() throws Exception {
        String query = "出差住酒店最多能报多少钱";
        User user = new User();
        user.setId(1L);
        user.setUsername("alice");

        UserRepository userRepo = mock(UserRepository.class);
        when(userRepo.findById(1L)).thenReturn(Optional.of(user));

        OrgTagCacheService orgTagCache = mock(OrgTagCacheService.class);
        when(orgTagCache.getUserEffectiveOrgTags("alice")).thenReturn(List.of("default"));

        EmbeddingClient embeddingClient = mock(EmbeddingClient.class);
        when(embeddingClient.embed(List.of(query), "1", EmbeddingClient.UsageType.QUERY))
                .thenReturn(List.of(new float[]{0.8f, 0.6f}));

        // 真正答案子块：词面与用户口语“住酒店最多报多少”无重合，仅靠向量路命中，原文无头无尾但带 ConTra 前缀
        EsDocument semanticAnswerDoc = new EsDocument(
                "id-sem", "md5-policy", 2,
                "一线城市单晚核销上限为 500 元，超标部分自理。",
                4, "单晚核销上限为 500 元",
                new float[]{0.8f, 0.6f}, "v4", "1", "default", true, null,
                "【文档: 差旅管理制度.pdf | 章节: 第三章 > 住宿核销标准 | 页码: 第4页】\n一线城市单晚核销上限为 500 元，超标部分自理。",
                "第三章 > 住宿核销标准"
        );
        // 词面干扰项：碰巧包含“出差”“酒店”字眼，在 BM25 路排第 1，实为无关通知
        EsDocument keywordDistractorDoc = new EsDocument(
                "id-bm25", "md5-notice", 1,
                "年度团建活动不在出差合作酒店举办，请知悉。",
                1, "年度团建活动",
                new float[]{0.1f, 0.1f}, "v4", "1", "default", true, null,
                null,
                "行政通知"
        );

        ElasticsearchTransport transport = mock(ElasticsearchTransport.class);
        when(transport.performRequest(any(SearchRequest.class), any(), any())).thenAnswer(inv -> {
            SearchRequest req = inv.getArgument(0);
            if (!req.knn().isEmpty()) {
                // 向量路精准命中语义相关的差旅住宿条款（无关团建通知未进入稠密高相似候选）
                return responseOf(hit(semanticAnswerDoc, 0.91));
            }
            // BM25 路完全没搜出同义不同词的 semanticAnswerDoc，只搜出了词面干扰项！
            return responseOf(hit(keywordDistractorDoc, 8.5));
        });

        FileUpload f1 = new FileUpload();
        f1.setFileMd5("md5-policy");
        f1.setFileName("差旅管理制度.pdf");
        FileUpload f2 = new FileUpload();
        f2.setFileMd5("md5-notice");
        f2.setFileName("团建通知.txt");
        FileUploadRepository uploadRepo = mock(FileUploadRepository.class);
        when(uploadRepo.findByFileMd5In(anyList())).thenReturn(List.of(f1, f2));

        RerankClient rerankClient = mock(RerankClient.class);
        when(rerankClient.isOperational()).thenReturn(true);
        when(rerankClient.rerank(eq(query), anyList(), anyInt())).thenAnswer(inv -> {
            List<String> docs = inv.getArgument(1);
            int policyIdx = -1;
            int noticeIdx = -1;
            for (int i = 0; i < docs.size(); i++) {
                if (docs.get(i).contains("差旅管理制度.pdf")) {
                    policyIdx = i;
                } else {
                    noticeIdx = i;
                }
            }
            return Optional.of(List.of(
                    new RerankClient.RerankScore(policyIdx, 0.97d),
                    new RerankClient.RerankScore(noticeIdx, 0.08d)
            ));
        });

        HybridSearchService searchService = new HybridSearchService();
        ReflectionTestUtils.setField(searchService, "esClient", new ElasticsearchClient(transport));
        ReflectionTestUtils.setField(searchService, "embeddingClient", embeddingClient);
        ReflectionTestUtils.setField(searchService, "userRepository", userRepo);
        ReflectionTestUtils.setField(searchService, "orgTagCacheService", orgTagCache);
        ReflectionTestUtils.setField(searchService, "fileUploadRepository", uploadRepo);
        ReflectionTestUtils.setField(searchService, "queryWeightAnalyzer", new QueryWeightAnalyzer());
        ReflectionTestUtils.setField(searchService, "rerankClient", rerankClient);
        ReflectionTestUtils.setField(searchService, "contextualPrefixBuilder", new ContextualPrefixBuilder());
        ReflectionTestUtils.setField(searchService, "knowledgeIndexName", "tao_kb");
        ReflectionTestUtils.setField(searchService, "dualLegRrfEnabled", true);

        List<SearchResult> results = searchService.searchWithPermission(query, "1", 2);

        assertEquals(2, results.size());
        assertEquals("md5-policy", results.get(0).getFileMd5(), "同义不同词的真实制度条款必须排在第 1 位");
        assertEquals("HYBRID_RRF_RERANK", results.get(0).getRetrievalMode());
        assertEquals(0.97d, results.get(0).getScore(), 1e-6);
        assertEquals("一线城市单晚核销上限为 500 元，超标部分自理。", results.get(0).getTextContent(),
                "返回给下游扩展与前端引用的文本必须保持无前缀纯净原文");
        assertEquals("单晚核销上限为 500 元", results.get(0).getAnchorText());

        // 验证送给 Cross-Encoder Reranker 的文本确实携带了 ConTra 可读上下文前缀（含存量老文档动态补齐前缀）
        ArgumentCaptor<List<String>> rerankDocsCaptor = ArgumentCaptor.forClass(List.class);
        verify(rerankClient).rerank(eq(query), rerankDocsCaptor.capture(), eq(2));
        assertTrue(rerankDocsCaptor.getValue().stream().allMatch(d -> d.startsWith("【文档: ")),
                "无论是新文档还是存量老文档，送入 Reranker 时均应具备可读上下文前缀");

        // 验证当 Reranker 超时返回 empty 时，无感降级为动态加权 RRF 结果且口语语义命中依然排第 1
        when(rerankClient.rerank(eq(query), anyList(), anyInt())).thenReturn(Optional.empty());
        List<SearchResult> degradedResults = searchService.searchWithPermission(query, "1", 2);
        assertEquals(2, degradedResults.size());
        assertEquals("md5-policy", degradedResults.get(0).getFileMd5());
        assertEquals("HYBRID_DYNAMIC_RRF", degradedResults.get(0).getRetrievalMode());
    }

    @Test
    void evaluationNdcgComputesPositionDiscountCorrectly() {
        SearchResult irrelevant = new SearchResult("md5-wrong", 1, "无关", 0.9);
        SearchResult relevant = new SearchResult("md5-target", 1, "命中", 0.8);

        double rank1Ndcg = RetrievalEvaluationService.ndcgAtLimit(List.of(relevant, irrelevant), Set.of("md5-target"), 5);
        double rank2Ndcg = RetrievalEvaluationService.ndcgAtLimit(List.of(irrelevant, relevant), Set.of("md5-target"), 5);

        assertEquals(1.0d, rank1Ndcg, 1e-6);
        assertEquals(1.0d / (Math.log(3) / Math.log(2)), rank2Ndcg, 1e-4);
    }

    @SafeVarargs
    private final SearchResponse<EsDocument> responseOf(Hit<EsDocument>... hits) {
        List<Hit<EsDocument>> list = List.of(hits);
        return SearchResponse.of(r -> r
                .took(1)
                .timedOut(false)
                .shards(s -> s.total(1).successful(1).failed(0))
                .hits(h -> h.hits(list).total(t -> t.value(list.size()).relation(TotalHitsRelation.Eq))));
    }

    private Hit<EsDocument> hit(EsDocument doc, double score) {
        return Hit.of(h -> h.index("tao_kb").id(doc.getId()).score(score).source(doc));
    }
}
