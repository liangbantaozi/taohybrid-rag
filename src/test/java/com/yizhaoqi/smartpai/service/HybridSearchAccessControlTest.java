package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.KnnQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.util.ArrayList;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HybridSearchAccessControlTest {
    private static final Long USER_ID = 101L;
    private static final String USERNAME = "synthetic-user";
    private static final String ORG_TAG = "synthetic-org";
    private static final String SEARCH_TEXT = "synthetic handbook access policy";
    private static final String INDEX = "synthetic-access-control";
    private static final int TOP_K = 10;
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
                            .properties("textContent", property -> property.text(text -> text))
                            .properties("userId", property -> property.keyword(keyword -> keyword))
                            .properties("orgTag", property -> property.keyword(keyword -> keyword))
                            .properties("public", property -> property.boolean_(flag -> flag))
                            .properties("vector", property -> property.denseVector(vector -> vector
                                    .dims(2).index(true).similarity("cosine")))));

            List<EsDocument> fixtures = List.of(
                    chunk("owner", 1, USER_ID.toString(), "synthetic-other-org", false),
                    chunk("organization", 2, "102", ORG_TAG, false),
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
        assertAll(path,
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
}
