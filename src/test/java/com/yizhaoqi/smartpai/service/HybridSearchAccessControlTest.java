package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.KnnQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.chunk.ChunkingProperties;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HybridSearchAccessControlTest {
    private static final Long USER_ID = 101L;
    private static final String USERNAME = "synthetic-user";
    private static final String ORG_TAG = "synthetic-org";
    private static final String SEARCH_TEXT = "synthetic handbook access policy";
    private static final String INDEX = "synthetic-access-control";
    private static final int TOP_K = 10;
    private static final String CHILD_ANCHOR = "handbook access policy";
    private static final int CHILD_PAGE = 7;
    private static final ChunkIdentity CROSS_ORG = new ChunkIdentity("cross-organization", 4);

    private final List<SearchRequest> requests = new ArrayList<>();
    private HybridSearchService service;
    private boolean failFirstSearch;

    @BeforeEach
    void setUp() throws IOException {
        requests.clear();
        failFirstSearch = false;
        ElasticsearchTransport transport = mock(ElasticsearchTransport.class);
        SearchResponse<EsDocument> emptyResponse = SearchResponse.of(response -> response
                .took(0)
                .timedOut(false)
                .shards(shards -> shards.total(1).successful(1).failed(0))
                .hits(hits -> hits.hits(List.of()).total(total -> total.value(0).relation(TotalHitsRelation.Eq))));
        when(transport.performRequest(any(SearchRequest.class), any(), any())).thenAnswer(invocation -> {
            requests.add(invocation.getArgument(0));
            if (failFirstSearch && requests.size() == 1) {
                throw new IOException("Synthetic transport failure");
            }
            return emptyResponse;
        });

        service = searchService(new ElasticsearchClient(transport), INDEX, List.of(new float[]{1.0f, 0.0f}));
    }

    private HybridSearchService searchService(ElasticsearchClient client, String index, List<float[]> embedding) {
        User user = new User();
        user.setId(USER_ID);
        user.setUsername(USERNAME);
        user.setRole(User.Role.USER);

        UserRepository userRepository = mock(UserRepository.class);
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user));
        OrgTagCacheService orgTagCacheService = mock(OrgTagCacheService.class);
        when(orgTagCacheService.getUserEffectiveOrgTags(USERNAME)).thenReturn(List.of(ORG_TAG));
        EmbeddingClient embeddingClient = mock(EmbeddingClient.class);
        when(embeddingClient.embed(List.of(SEARCH_TEXT), USER_ID.toString(), EmbeddingClient.UsageType.QUERY))
                .thenReturn(embedding);

        HybridSearchService service = new HybridSearchService();
        ReflectionTestUtils.setField(service, "esClient", client);
        ReflectionTestUtils.setField(service, "embeddingClient", embeddingClient);
        ReflectionTestUtils.setField(service, "userRepository", userRepository);
        ReflectionTestUtils.setField(service, "orgTagCacheService", orgTagCacheService);
        ReflectionTestUtils.setField(service, "fileUploadRepository", mock(FileUploadRepository.class));
        ReflectionTestUtils.setField(service, "knowledgeIndexName", index);
        return service;
    }

    @Test
    void hybridAppliesAccessControlToKeywordAndVectorCandidates() {
        service.searchWithPermission(SEARCH_TEXT, USER_ID.toString(), TOP_K);

        assertEquals(1, requests.size());
        assertKeywordAccessControl(requests.get(0));
        assertVectorAccessControl(requests.get(0));
    }

    @Test
    void vectorAppliesAccessControlBeforeSelectingCandidates() {
        service.searchVectorWithPermission(SEARCH_TEXT, USER_ID.toString(), TOP_K);

        assertEquals(1, requests.size());
        assertNull(requests.get(0).query(), "Expected vector search without a separate keyword branch");
        assertVectorAccessControl(requests.get(0));
    }

    @Test
    void bm25AppliesAccessControlToKeywordCandidates() {
        service.searchBm25WithPermission(SEARCH_TEXT, USER_ID.toString(), TOP_K);

        assertEquals(1, requests.size());
        assertTextOnlyAccessControl(requests.get(0));
    }

    @Test
    void failedHybridRequestFallsBackToPermissionAwareTextSearch() {
        failFirstSearch = true;

        service.searchWithPermission(SEARCH_TEXT, USER_ID.toString(), TOP_K);

        assertEquals(2, requests.size());
        assertFalse(requests.get(0).knn().isEmpty(), "The simulated failure must interrupt a hybrid request");
        assertKeywordAccessControl(requests.get(0));
        assertTextOnlyAccessControl(requests.get(1));
    }

    @Test
    void searchWithPermissionExpandsSameParentChildrenAndPreservesBestCitation() throws IOException {
        String fileMd5 = "md5-expanded-parent";
        String child2Text = "高分命中子块2：严格校验检索权限并保留引用坐标。";
        String child3Text = "次高分命中子块3：同一父块下的补充句子。";
        String parentText = "父块前文背景介绍。\n" + child2Text + "\n" + child3Text + "\n父块结尾说明。";

        EsDocument child2 = new EsDocument(
                fileMd5 + "-2", fileMd5, 2, child2Text,
                7, "高分命中子块2", new float[]{1.0f, 0.0f}, "synthetic",
                USER_ID.toString(), ORG_TAG, false, 700L
        );
        EsDocument child3 = new EsDocument(
                fileMd5 + "-3", fileMd5, 3, child3Text,
                8, "次高分命中子块3", new float[]{1.0f, 0.0f}, "synthetic",
                USER_ID.toString(), ORG_TAG, false, 700L
        );

        List<SearchRequest> capturedRequests = new ArrayList<>();
        ElasticsearchTransport transport = mockTransportWithResponses(
                capturedRequests,
                List.of(responseOf(hit(child2, 0.95), hit(child3, 0.81)))
        );

        DocumentVectorRepository documentVectorRepository = mock(DocumentVectorRepository.class);
        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(700L))).thenReturn(List.of(
                parentDoc(700L, fileMd5, parentText, USER_ID.toString(), ORG_TAG, false)
        ));

        FileUpload upload = new FileUpload();
        upload.setFileMd5(fileMd5);
        upload.setFileName("handbook.pdf");
        FileUploadRepository fileUploadRepository = mock(FileUploadRepository.class);
        when(fileUploadRepository.findByFileMd5In(anyList())).thenReturn(List.of(upload));

        HybridSearchService expandedService = searchServiceWithExpander(
                new ElasticsearchClient(transport),
                List.of(new float[]{1.0f, 0.0f}),
                documentVectorRepository,
                fileUploadRepository
        );

        List<SearchResult> results = expandedService.searchWithPermission(SEARCH_TEXT, USER_ID.toString(), TOP_K);

        assertEquals(1, capturedRequests.size());
        assertKeywordAccessControl(capturedRequests.get(0));
        assertVectorAccessControl(capturedRequests.get(0));

        assertEquals(1, results.size());
        SearchResult result = results.get(0);
        assertEquals(parentText, result.getTextContent());
        assertEquals(child2Text, result.getMatchedChunkText());
        assertEquals(fileMd5, result.getFileMd5());
        assertEquals(2, result.getChunkId());
        assertEquals(7, result.getPageNumber());
        assertEquals("高分命中子块2", result.getAnchorText());
        assertEquals(700L, result.getParentChunkId());
        assertEquals("handbook.pdf", result.getFileName());
        assertEquals("HYBRID", result.getRetrievalMode());
    }

    @Test
    void searchWithPermissionBlocksUnauthorizedParentAndNeighborDuringExpansion() throws IOException {
        String privateMd5 = "md5-private-boundary";
        String privateChildText = "用户101自有子块原文";
        EsDocument privateChild = new EsDocument(
                privateMd5 + "-2", privateMd5, 2, privateChildText,
                4, "自有子块锚点", new float[]{1.0f, 0.0f}, "synthetic",
                USER_ID.toString(), "other-org", false, 801L
        );

        String forbiddenOrgMd5 = "md5-forbidden-org-boundary";
        String orgChildText = "无权组织标签命中子块";
        EsDocument orgChild = new EsDocument(
                forbiddenOrgMd5 + "-2", forbiddenOrgMd5, 2, orgChildText,
                5, "组织子块锚点", new float[]{1.0f, 0.0f}, "synthetic",
                "202", "forbidden-org", false, 802L
        );

        List<SearchRequest> capturedRequests = new ArrayList<>();
        ElasticsearchTransport transport = mockTransportWithResponses(
                capturedRequests,
                List.of(responseOf(hit(privateChild, 0.94), hit(orgChild, 0.85)))
        );

        DocumentVectorRepository documentVectorRepository = mock(DocumentVectorRepository.class);
        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(801L, 802L))).thenReturn(List.of(
                parentDoc(801L, privateMd5, "他人私有绝密父块", "999", "secret-org", false),
                parentDoc(802L, forbiddenOrgMd5, "无权组织父块正文", "202", "forbidden-org", false)
        ));
        when(documentVectorRepository.findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(privateMd5, 1, 3))
                .thenReturn(List.of(
                        childDoc(811L, privateMd5, 1, "他人私有邻近块", 801L, "999", "secret-org", false),
                        childDoc(812L, privateMd5, 3, "跨owner公开邻近块", 801L, "999", "public-org", true)
                ));
        when(documentVectorRepository.findSearchableChunksByFileMd5AndChunkIdBetweenOrderByChunkIdAsc(forbiddenOrgMd5, 1, 3))
                .thenReturn(List.of(
                        childDoc(821L, forbiddenOrgMd5, 1, "无权组织邻近块", 802L, "202", "forbidden-org", false)
                ));

        HybridSearchService expandedService = searchServiceWithExpander(
                new ElasticsearchClient(transport),
                List.of(new float[]{1.0f, 0.0f}),
                documentVectorRepository,
                mock(FileUploadRepository.class)
        );

        List<SearchResult> results = expandedService.searchWithPermission(SEARCH_TEXT, USER_ID.toString(), TOP_K);

        assertEquals(1, capturedRequests.size());
        assertKeywordAccessControl(capturedRequests.get(0));
        assertVectorAccessControl(capturedRequests.get(0));

        assertEquals(2, results.size());
        assertEquals(privateChildText, results.get(0).getTextContent());
        assertEquals(privateChildText, results.get(0).getMatchedChunkText());
        assertFalse(results.get(0).getTextContent().contains("他人私有绝密父块"));
        assertFalse(results.get(0).getTextContent().contains("他人私有邻近块"));
        assertFalse(results.get(0).getTextContent().contains("跨owner公开邻近块"));

        assertEquals(orgChildText, results.get(1).getTextContent());
        assertEquals(orgChildText, results.get(1).getMatchedChunkText());
        assertFalse(results.get(1).getTextContent().contains("无权组织父块正文"));
        assertFalse(results.get(1).getTextContent().contains("无权组织邻近块"));
    }

    @Test
    void textFallbackPathTriggersContextExpansionWhenEmbeddingFails() throws IOException {
        String fileMd5 = "md5-text-fallback";
        String childText = "文本回退命中的子块正文";
        String parentText = "父块前文。\n" + childText + "\n父块后文补充。";

        EsDocument child = new EsDocument(
                fileMd5 + "-4", fileMd5, 4, childText,
                3, "回退锚点", null, "synthetic",
                USER_ID.toString(), ORG_TAG, false, 900L
        );

        List<SearchRequest> capturedRequests = new ArrayList<>();
        ElasticsearchTransport transport = mockTransportWithResponses(
                capturedRequests,
                List.of(responseOf(hit(child, 1.25)))
        );

        DocumentVectorRepository documentVectorRepository = mock(DocumentVectorRepository.class);
        when(documentVectorRepository.findParentsByVectorIdIn(Set.of(900L))).thenReturn(List.of(
                parentDoc(900L, fileMd5, parentText, USER_ID.toString(), ORG_TAG, false)
        ));

        HybridSearchService fallbackService = searchServiceWithExpander(
                new ElasticsearchClient(transport),
                Collections.emptyList(),
                documentVectorRepository,
                mock(FileUploadRepository.class)
        );

        List<SearchResult> results = fallbackService.searchWithPermission(SEARCH_TEXT, USER_ID.toString(), TOP_K);

        assertEquals(1, capturedRequests.size());
        assertTextOnlyAccessControl(capturedRequests.get(0));

        assertEquals(1, results.size());
        SearchResult expanded = results.get(0);
        assertEquals(parentText, expanded.getTextContent());
        assertEquals(childText, expanded.getMatchedChunkText());
        assertEquals(fileMd5, expanded.getFileMd5());
        assertEquals(4, expanded.getChunkId());
        assertEquals(3, expanded.getPageNumber());
        assertEquals("回退锚点", expanded.getAnchorText());
        assertEquals("TEXT_ONLY", expanded.getRetrievalMode());
    }

    @Test
    @EnabledIfSystemProperty(named = "taohybrid.test.elasticsearch.enabled", matches = "true")
    void realElasticsearchReturnsAllAuthorizedChunksOnEachPath() throws IOException {
        assertRealElasticsearchResults(false);
    }

    @Test
    @EnabledIfSystemProperty(named = "taohybrid.test.elasticsearch.candidateMatrix", matches = "true")
    void realElasticsearchCandidateEnforcesCompleteAccessMatrix() throws IOException {
        assertAll("Local permission checks before connecting to Elasticsearch",
                () -> {
                    setUp();
                    hybridAppliesAccessControlToKeywordAndVectorCandidates();
                },
                () -> {
                    setUp();
                    vectorAppliesAccessControlBeforeSelectingCandidates();
                },
                () -> {
                    setUp();
                    bm25AppliesAccessControlToKeywordCandidates();
                },
                () -> {
                    setUp();
                    failedHybridRequestFallsBackToPermissionAwareTextSearch();
                });
        assertRealElasticsearchResults(true);
    }

    private void assertRealElasticsearchResults(boolean includeCrossOrg) throws IOException {
        String configuredPort = System.getProperty("taohybrid.test.elasticsearch.port");
        assertNotNull(configuredPort, "Set taohybrid.test.elasticsearch.port to the isolated HTTP port");
        int port = Integer.parseInt(configuredPort);
        assertTrue(port >= 1024 && port <= 65535, "Expected a non-privileged test port");
        String index = INDEX + "-" + UUID.randomUUID();
        try (RestClientTransport transport = new RestClientTransport(
                RestClient.builder(new HttpHost("127.0.0.1", port, "http")).build(), new JacksonJsonpMapper())) {
            ElasticsearchClient client = new ElasticsearchClient(transport);
            assertEquals("taohybrid-sdd001-local", client.info().clusterName(), "Expected the isolated SDD cluster");
            client.indices().create(request -> request.index(index)
                    .settings(settings -> settings.numberOfShards("1").numberOfReplicas("0"))
                    .mappings(mapping -> mapping
                            .properties("fileMd5", property -> property.keyword(keyword -> keyword))
                            .properties("chunkId", property -> property.integer(integer -> integer))
                            .properties("parentChunkId", property -> property.long_(number -> number))
                            .properties("textContent", property -> property.text(text -> text))
                            .properties("userId", property -> property.keyword(keyword -> keyword))
                            .properties("orgTag", property -> property.keyword(keyword -> keyword))
                            .properties("public", property -> property.boolean_(flag -> flag))
                            .properties("vector", property -> property.denseVector(vector -> vector
                                    .dims(2).index(true).similarity("cosine")))));

            EsDocument child = chunk("organization", 2, "102", ORG_TAG, false);
            child.setParentChunkId(728L);
            child.setPageNumber(CHILD_PAGE);
            child.setAnchorText(CHILD_ANCHOR);
            List<EsDocument> fixtures = List.of(
                    chunk("owner", 1, USER_ID.toString(), "synthetic-other-org", false),
                    child,
                    chunk("public", 3, "102", "synthetic-other-org", true));
            for (EsDocument fixture : fixtures) {
                client.index(request -> request.index(index).id(fixture.getId()).document(fixture));
            }
            if (includeCrossOrg) {
                EsDocument crossOrg = chunk(CROSS_ORG.fileMd5(), CROSS_ORG.chunkId(), "102", "synthetic-other-org", false);
                client.index(request -> request.index(index).id(crossOrg.getId()).document(crossOrg));
            }
            client.indices().refresh(request -> request.index(index));
            Set<ChunkIdentity> expected = fixtures.stream()
                    .map(fixture -> new ChunkIdentity(fixture.getFileMd5(), fixture.getChunkId()))
                    .collect(Collectors.toSet());

            HybridSearchService realService = searchService(client, index, List.of(new float[]{1.0f, 0.0f}));
            HybridSearchService fallbackService = searchService(client, index, List.of());
            assertAll("Elasticsearch retrieval paths",
                    () -> assertResults("hybrid", "HYBRID", expected,
                            realService.searchWithPermission(SEARCH_TEXT, USER_ID.toString(), TOP_K)),
                    () -> assertResults("vector", "VECTOR", expected,
                            realService.searchVectorWithPermission(SEARCH_TEXT, USER_ID.toString(), TOP_K)),
                    () -> assertResults("BM25", "TEXT_ONLY", expected,
                            realService.searchBm25WithPermission(SEARCH_TEXT, USER_ID.toString(), TOP_K)),
                    () -> assertResults("fallback", "TEXT_ONLY", expected,
                            fallbackService.searchWithPermission(SEARCH_TEXT, USER_ID.toString(), TOP_K)));
        }
    }

    private EsDocument chunk(String fileMd5, int chunkId, String owner, String org, boolean isPublic) {
        return new EsDocument(fileMd5 + "-" + chunkId, fileMd5, chunkId, SEARCH_TEXT, null, null,
                new float[]{1.0f, 0.0f}, "synthetic", owner, org, isPublic);
    }

    private void assertResults(String path, String mode, Set<ChunkIdentity> expected, List<SearchResult> results) {
        List<ChunkIdentity> actual = results.stream()
                .map(result -> new ChunkIdentity(result.getFileMd5(), result.getChunkId()))
                .toList();
        SearchResult child = results.stream()
                .filter(result -> "organization".equals(result.getFileMd5()))
                .findFirst()
                .orElseThrow();
        assertAll(path,
                () -> assertEquals(2, child.getChunkId(), "Child reference chunk ID"),
                () -> assertEquals(CHILD_PAGE, child.getPageNumber(), "Child reference page"),
                () -> assertEquals(CHILD_ANCHOR, child.getAnchorText(), "Child reference anchor"),
                () -> assertEquals(SEARCH_TEXT, child.getMatchedChunkText(), "Child reference evidence"),
                () -> assertEquals(0L, actual.stream().filter(CROSS_ORG::equals).count(), "Cross-organization hits"),
                () -> assertEquals(expected, Set.copyOf(actual), "Authorized chunk identities"),
                () -> assertEquals(expected.size(), results.size(), "Hit count"),
                () -> assertTrue(results.stream().allMatch(result -> mode.equals(result.getRetrievalMode())),
                        "Retrieval mode"));
    }

    private record ChunkIdentity(String fileMd5, int chunkId) {
    }

    private void assertTextOnlyAccessControl(SearchRequest request) {
        assertTrue(request.knn().isEmpty(), "Expected keyword search without vector candidates");
        assertKeywordAccessControl(request);
    }

    private void assertKeywordAccessControl(SearchRequest request) {
        assertEquals(List.of(INDEX), request.index());
        assertNotNull(request.query(), "Expected a keyword query");
        assertTrue(request.query().isBool(), "Expected a boolean keyword query");
        BoolQuery keyword = request.query().bool();
        assertTrue(keyword.must().stream().anyMatch(query -> query.isMatch()
                && "textContent".equals(query.match().field())
                && SEARCH_TEXT.equals(query.match().query().stringValue())));
        assertAccessControlFilter(keyword.filter(), "keyword");
    }

    private void assertVectorAccessControl(SearchRequest request) {
        assertEquals(List.of(INDEX), request.index());
        assertEquals(1, request.knn().size(), "Expected one vector candidate branch");
        KnnQuery vector = request.knn().get(0);
        assertEquals("vector", vector.field());
        assertEquals(List.of(1.0f, 0.0f), vector.queryVector());
        assertAccessControlFilter(vector.filter(), "vector");
    }

    private void assertAccessControlFilter(List<Query> filters, String branch) {
        assertEquals(1, filters.size(), "Expected a mandatory access control filter on " + branch);
        Query filter = filters.get(0);
        assertTrue(filter.isBool(), "Expected a boolean access control filter on " + branch);
        BoolQuery access = filter.bool();
        assertTrue(access.must().isEmpty() && access.mustNot().isEmpty() && access.filter().isEmpty());
        assertTrue(access.minimumShouldMatch() == null || "1".equals(access.minimumShouldMatch()),
                "Expected at least one permission rule to be required on " + branch);
        assertEquals(3, access.should().size());
        assertTrue(access.should().stream().allMatch(Query::isTerm));

        Map<String, FieldValue> rules = access.should().stream()
                .map(Query::term)
                .collect(Collectors.toMap(rule -> rule.field(), rule -> rule.value()));
        assertEquals(Set.of("userId", "orgTag", "public"), rules.keySet());
        assertEquals(USER_ID.toString(), rules.get("userId").stringValue());
        assertEquals(ORG_TAG, rules.get("orgTag").stringValue());
        assertTrue(rules.get("public").booleanValue());
    }

    private ElasticsearchTransport mockTransportWithResponses(List<SearchRequest> capturedRequests,
                                                             List<SearchResponse<EsDocument>> responses) throws IOException {
        ElasticsearchTransport transport = mock(ElasticsearchTransport.class);
        when(transport.performRequest(any(SearchRequest.class), any(), any())).thenAnswer(invocation -> {
            capturedRequests.add(invocation.getArgument(0));
            int index = Math.min(capturedRequests.size() - 1, responses.size() - 1);
            return responses.get(index);
        });
        return transport;
    }

    @SafeVarargs
    private final SearchResponse<EsDocument> responseOf(Hit<EsDocument>... hitArray) {
        List<Hit<EsDocument>> hitList = List.of(hitArray);
        double maxScore = hitList.stream()
                .map(Hit::score)
                .filter(java.util.Objects::nonNull)
                .mapToDouble(Double::doubleValue)
                .max()
                .orElse(0.0d);
        return SearchResponse.of(response -> response
                .took(0)
                .timedOut(false)
                .shards(shards -> shards.total(1).successful(1).failed(0))
                .hits(hits -> hits.hits(hitList)
                        .total(total -> total.value(hitList.size()).relation(TotalHitsRelation.Eq))
                        .maxScore(maxScore)));
    }

    private Hit<EsDocument> hit(EsDocument doc, double score) {
        return Hit.of(h -> h
                .index(INDEX)
                .id(doc.getId())
                .score(score)
                .source(doc));
    }

    private HybridSearchService searchServiceWithExpander(ElasticsearchClient client,
                                                            List<float[]> embedding,
                                                            DocumentVectorRepository documentVectorRepository,
                                                            FileUploadRepository fileUploadRepository) {
        HybridSearchService expandedService = searchService(client, INDEX, embedding);
        ReflectionTestUtils.setField(expandedService, "fileUploadRepository", fileUploadRepository);
        RetrievalContextExpander expander = new RetrievalContextExpander(
                documentVectorRepository,
                new ChunkingProperties()
        );
        ReflectionTestUtils.setField(expandedService, "retrievalContextExpander", expander);
        return expandedService;
    }

    private DocumentVector parentDoc(Long vectorId, String fileMd5, String text,
                                     String userId, String orgTag, boolean isPublic) {
        DocumentVector doc = new DocumentVector();
        doc.setVectorId(vectorId);
        doc.setFileMd5(fileMd5);
        doc.setChunkId(-1);
        doc.setChunkType(DocumentVector.PARENT);
        doc.setTextContent(text);
        doc.setUserId(userId);
        doc.setOrgTag(orgTag);
        doc.setPublic(isPublic);
        return doc;
    }

    private DocumentVector childDoc(Long vectorId, String fileMd5, int chunkId, String text,
                                    Long parentChunkId, String userId, String orgTag, boolean isPublic) {
        DocumentVector doc = new DocumentVector();
        doc.setVectorId(vectorId);
        doc.setFileMd5(fileMd5);
        doc.setChunkId(chunkId);
        doc.setChunkType(DocumentVector.CHILD);
        doc.setParentChunkId(parentChunkId);
        doc.setTextContent(text);
        doc.setUserId(userId);
        doc.setOrgTag(orgTag);
        doc.setPublic(isPublic);
        return doc;
    }
}
