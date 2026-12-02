package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.DeleteByQueryRequest;
import co.elastic.clients.elasticsearch.core.DeleteByQueryResponse;
import co.elastic.clients.elasticsearch.indices.ElasticsearchIndicesClient;
import co.elastic.clients.elasticsearch.indices.RefreshRequest;
import co.elastic.clients.elasticsearch.indices.RefreshResponse;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.yizhaoqi.smartpai.client.EmbeddingClient;
import com.yizhaoqi.smartpai.controller.DocumentController;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.model.DocumentVector;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.ChunkInfoRepository;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectResponse;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.StatObjectArgs;
import io.minio.errors.ErrorResponseException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.TypedQuery;
import okhttp3.Headers;
import org.apache.http.HttpHost;
import org.elasticsearch.client.RestClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DocumentFreshnessIndexTest {
    private static final long USER_ID = 101L;
    private static final String INDEX_PREFIX = "synthetic-document-freshness-";
    private static final String QUERY = "synthetic freshness handbook policy version marker";
    private static final String OLD_TEXT = QUERY + " original";
    private static final String NEW_TEXT = QUERY + " replacement";
    private static final long PARENT_ID = 728L;
    private static final String CONTROL_TEXT = QUERY + " control";
    private static final String TARGET_FILE = "synthetic-freshness-target";
    private static final String CONTROL_FILE = "synthetic-freshness-control";
    private static final String DELETE_FILE = "afa8240afdaf28bb427b487aad2789d7";
    private static final String DELETE_BUCKET = "taohybrid-sdd002-fixture";
    private static final String DELETE_SESSION = "synthetic-freshness-delete-session";
    private static final String DELETE_OWNER_TOKEN_FIXTURE = "synthetic-owner-placeholder";
    private static final long POLL_INTERVAL_MS = 100L;
    private static final long TIMEOUT_MS = 15_000L;

    @Test
    void reindexRejectsAmbiguousOwnersBeforeChangingTheIndex() throws Exception {
        String userId = Long.toString(USER_ID);
        ElasticsearchService indexing = mock(ElasticsearchService.class);
        ReindexFixture fixture = reindexFixture(indexing, userId);
        FileUpload otherOwner = new FileUpload();
        otherOwner.setFileMd5(TARGET_FILE);
        otherOwner.setUserId("102");
        when(fixture.lockedUploads().getResultList()).thenReturn(List.of(fixture.upload(), otherOwner));

        assertThrows(RuntimeException.class, () -> fixture.documents().reindexDocument(TARGET_FILE, userId));

        assertEquals(FileUpload.VECTORIZATION_STATUS_PENDING, fixture.upload().getVectorizationStatus());
        verifyNoInteractions(indexing, fixture.parser());
    }

    @Test
    void reindexRetriesAfterFailedIndexCleanupWithoutParsingTheFailedAttempt() throws Exception {
        String userId = Long.toString(USER_ID);
        ElasticsearchService indexing = mock(ElasticsearchService.class);
        ReindexFixture fixture = reindexFixture(indexing, userId);
        doThrow(new IllegalStateException("Synthetic cleanup failure")).doNothing()
                .when(indexing).deleteByFileMd5(TARGET_FILE);

        assertThrows(RuntimeException.class, () -> fixture.documents().reindexDocument(TARGET_FILE, userId));

        assertFalse(FileUpload.VECTORIZATION_STATUS_COMPLETED.equals(fixture.upload().getVectorizationStatus()));
        verifyNoInteractions(fixture.parser());

        var result = fixture.documents().reindexDocument(TARGET_FILE, userId);

        assertEquals(1, result.actualChunkCount());
        assertEquals(FileUpload.VECTORIZATION_STATUS_COMPLETED, fixture.upload().getVectorizationStatus());
        verify(indexing, times(2)).deleteByFileMd5(TARGET_FILE);
        ArgumentCaptor<List<EsDocument>> indexed = ArgumentCaptor.forClass(List.class);
        verify(indexing).bulkIndex(indexed.capture());
        assertEquals(1, indexed.getValue().size());
        EsDocument child = indexed.getValue().get(0);
        assertEquals(PARENT_ID, child.getParentChunkId());
        assertEquals(1, child.getChunkId());
        assertEquals(NEW_TEXT, child.getTextContent());
    }

    @Test
    void reindexCleansPartialBulkFailureBeforeSuccessfulRetry() throws Exception {
        String userId = Long.toString(USER_ID);
        ElasticsearchService indexing = mock(ElasticsearchService.class);
        ReindexFixture fixture = reindexFixture(indexing, userId);
        doThrow(new IllegalStateException("Synthetic partial bulk failure")).doNothing()
                .when(indexing).bulkIndex(any());

        assertThrows(RuntimeException.class, () -> fixture.documents().reindexDocument(TARGET_FILE, userId));

        assertFalse(FileUpload.VECTORIZATION_STATUS_COMPLETED.equals(fixture.upload().getVectorizationStatus()));
        var indexCalls = inOrder(indexing);
        indexCalls.verify(indexing).deleteByFileMd5(TARGET_FILE);
        indexCalls.verify(indexing).bulkIndex(any());
        indexCalls.verify(indexing).deleteByFileMd5(TARGET_FILE);

        var result = fixture.documents().reindexDocument(TARGET_FILE, userId);
        assertEquals(1, result.actualChunkCount());
        assertEquals(FileUpload.VECTORIZATION_STATUS_COMPLETED, fixture.upload().getVectorizationStatus());
        verify(indexing, times(3)).deleteByFileMd5(TARGET_FILE);
        verify(indexing, times(2)).bulkIndex(any());
    }

    @Test
    void rejectsDeleteByQueryVersionConflictAndRefreshesBeforeRetryCleanup() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        ElasticsearchIndicesClient indices = mock(ElasticsearchIndicesClient.class);
        when(client.indices()).thenReturn(indices);
        when(indices.refresh(any(RefreshRequest.class))).thenReturn(RefreshResponse.of(r ->
                r.shards(s -> s.total(1).successful(1).failed(0))));
        when(client.deleteByQuery(any(DeleteByQueryRequest.class)))
                .thenReturn(DeleteByQueryResponse.of(r -> r.versionConflicts(1L)));

        ElasticsearchService indexing = new ElasticsearchService();
        ReflectionTestUtils.setField(indexing, "esClient", client);
        ReflectionTestUtils.setField(indexing, "knowledgeIndexName", INDEX_PREFIX + "unit");

        var failure = assertThrows(RuntimeException.class, () -> indexing.deleteByFileMd5(TARGET_FILE));
        assertEquals("Elasticsearch 未完成文档清理", failure.getCause().getMessage());
        var order = inOrder(indices, client);
        var request = ArgumentCaptor.forClass(DeleteByQueryRequest.class);
        order.verify(indices).refresh(any(RefreshRequest.class));
        order.verify(client).deleteByQuery(request.capture());
        assertTrue(request.getValue().refresh());
        assertEquals(TARGET_FILE, request.getValue().query().term().value().stringValue());
    }

    @Test
    @EnabledIfSystemProperty(named = "taohybrid.test.documentFreshness.enabled", matches = "true")
    void measuresBm25VisibilityAfterChunkReplacementAndDeletion() throws Exception {
        String index = INDEX_PREFIX + UUID.randomUUID();
        try (RestClientTransport transport = openTransport()) {
            ElasticsearchClient client = new ElasticsearchClient(transport);
            ElasticsearchService indexing = createIndex(client, index);
            HybridSearchService search = bm25Service(client, index);

            long initialStarted = System.nanoTime();
            indexing.bulkIndex(List.of(chunk(TARGET_FILE, OLD_TEXT), chunk(CONTROL_FILE, CONTROL_TEXT)));
            observe(search, initialStarted, List.of(
                    new Milestone("initial_version_visible", hits -> hasControl(hits)
                            && targetTexts(hits).equals(List.of(OLD_TEXT)))));

            long replacementStarted = System.nanoTime();
            indexing.bulkIndex(List.of(chunk(TARGET_FILE, NEW_TEXT)));
            observe(search, replacementStarted, List.of(
                    new Milestone("replacement_new_first_visible", hits -> targetTexts(hits).contains(NEW_TEXT)),
                    new Milestone("replacement_old_first_absent", hits -> !targetTexts(hits).contains(OLD_TEXT))));
            assertEquals(List.of(NEW_TEXT), targetTexts(search(search)), "Expected only the new version before deletion");
            assertEquals(1L, indexing.countByFileMd5(TARGET_FILE), "Expected one confirmed synthetic target row");

            long deletionStarted = System.nanoTime();
            indexing.deleteByFileMd5(TARGET_FILE);
            observe(search, deletionStarted, List.of(
                    new Milestone("deletion_first_absent", hits -> targetTexts(hits).isEmpty())));
            assertEquals(0L, indexing.countByFileMd5(TARGET_FILE), "Expected the synthetic target row to be gone");
            assertEquals(1L, indexing.countByFileMd5(CONTROL_FILE), "Expected the synthetic control row to remain");
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "taohybrid.test.documentFreshness.enabled", matches = "true")
    @EnabledIfSystemProperty(named = "taohybrid.test.documentFreshness.reindex.enabled", matches = "true")
    void measuresBm25VisibilityAfterHttpReindex() throws Exception {
        String index = INDEX_PREFIX + UUID.randomUUID();
        try (RestClientTransport transport = openTransport()) {
            ElasticsearchClient client = new ElasticsearchClient(transport);
            ElasticsearchService indexing = createIndex(client, index);
            HybridSearchService search = bm25Service(client, index);
            String userId = Long.toString(USER_ID);
            MockMvc mvc = reindexMvc(indexing, userId);

            long initialStarted = System.nanoTime();
            indexing.bulkIndex(List.of(chunk(TARGET_FILE, OLD_TEXT), chunk(CONTROL_FILE, CONTROL_TEXT)));
            observe(search, initialStarted, List.of(
                    new Milestone("reindex_initial_version_visible", hits -> targetTexts(hits).equals(List.of(OLD_TEXT)))));

            FutureTask<MvcResult> request = new FutureTask<>(() -> mvc.perform(
                            post("/api/v1/documents/{fileMd5}/reindex", TARGET_FILE)
                                    .requestAttr("userId", userId)
                                    .requestAttr("role", "USER"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(200))
                    .andExpect(jsonPath("$.data.fileMd5").value(TARGET_FILE))
                    .andExpect(jsonPath("$.data.actualChunkCount").value(1))
                    .andExpect(jsonPath("$.data.actualEmbeddingTokens").value(7))
                    .andExpect(jsonPath("$.data.modelVersion").value("synthetic"))
                    .andReturn());
            Thread requestThread = new Thread(request, "document-freshness-reindex");
            long started = System.nanoTime();
            requestThread.start();
            try {
                observe(search, started, List.of(
                        new Milestone("reindex_new_first_visible", hits -> targetTexts(hits).contains(NEW_TEXT)),
                        new Milestone("reindex_old_first_absent", hits -> !targetTexts(hits).contains(OLD_TEXT))));
                assertEquals(200, request.get(TIMEOUT_MS, TimeUnit.MILLISECONDS).getResponse().getStatus());
            } finally {
                request.cancel(true);
                requestThread.join(TIMEOUT_MS);
            }

            assertEquals(List.of(NEW_TEXT), targetTexts(search(search)));
            var indexedHits = client.search(requestBuilder -> requestBuilder.index(index)
                    .query(query -> query.term(term -> term.field("fileMd5").value(TARGET_FILE))), EsDocument.class)
                    .hits().hits();
            assertEquals(1, indexedHits.size());
            EsDocument indexedChild = indexedHits.get(0).source();
            assertNotNull(indexedChild);
            assertEquals(1, indexedChild.getChunkId());
            assertEquals(PARENT_ID, indexedChild.getParentChunkId());
            assertEquals(1L, indexing.countByFileMd5(TARGET_FILE));
            assertEquals(1L, indexing.countByFileMd5(CONTROL_FILE));
            System.out.printf("document_freshness_index event=reindex_http_completed status=200 vectorization_status=%s%n",
                    FileUpload.VECTORIZATION_STATUS_COMPLETED);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "taohybrid.test.documentFreshness.enabled", matches = "true")
    @EnabledIfSystemProperty(named = "taohybrid.test.documentFreshness.delete.enabled", matches = "true")
    void measuresHttpDeletionAndVerifiesMinioObjectRemoval() throws Exception {
        String index = INDEX_PREFIX + UUID.randomUUID();
        try (RestClientTransport transport = openTransport()) {
            ElasticsearchClient client = new ElasticsearchClient(transport);
            ElasticsearchService indexing = createIndex(client, index);
            HybridSearchService search = bm25Service(client, index);
            MinioClient minio = deletionMinioClient();
            String object = "merged/" + DELETE_FILE;
            StatObjectArgs stat = StatObjectArgs.builder().bucket(DELETE_BUCKET).object(object).build();
            assertFalse(minio.bucketExists(BucketExistsArgs.builder().bucket(DELETE_BUCKET).build()),
                    "The dedicated deletion fixture bucket must be absent before the test");
            minio.makeBucket(MakeBucketArgs.builder().bucket(DELETE_BUCKET).build());
            byte[] content = OLD_TEXT.getBytes(StandardCharsets.UTF_8);
            var uploaded = minio.putObject(PutObjectArgs.builder().bucket(DELETE_BUCKET).object(object)
                    .headers(Map.of("If-None-Match", "*"))
                    .stream(new ByteArrayInputStream(content), content.length, -1).build());
            var before = minio.statObject(stat);
            assertEquals(content.length, before.size(), "Expected the newly uploaded synthetic object");
            assertEquals(uploaded.etag(), before.etag(), "Expected the newly uploaded object's ETag");

            long initialStarted = System.nanoTime();
            indexing.bulkIndex(List.of(chunk(DELETE_FILE, OLD_TEXT), chunk(CONTROL_FILE, CONTROL_TEXT)));
            observe(search, initialStarted, List.of(new Milestone("delete_http_initial_version_visible",
                    hits -> targetTexts(hits, DELETE_FILE).equals(List.of(OLD_TEXT)))));
            assertEquals(1L, indexing.countByFileMd5(DELETE_FILE));

            String userId = Long.toString(USER_ID);
            MockMvc mvc = deletionMvc(indexing, minio, userId);
            var previewRequest = get("/api/v1/documents/preview")
                    .header("Authorization", "Bearer " + DELETE_OWNER_TOKEN_FIXTURE)
                    .param("fileName", DELETE_FILE).param("fileMd5", DELETE_FILE);
            var referenceRequest = get("/api/v1/documents/reference-detail")
                    .header("Authorization", "Bearer " + DELETE_OWNER_TOKEN_FIXTURE)
                    .param("sessionId", DELETE_SESSION).param("referenceNumber", "1");
            mvc.perform(previewRequest).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200));
            mvc.perform(referenceRequest).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.fileMd5").value(DELETE_FILE));
            long started = System.nanoTime();
            FutureTask<Void> request = new FutureTask<>(() -> {
                mvc.perform(delete("/api/v1/documents/{fileMd5}", DELETE_FILE)
                                .requestAttr("userId", userId)
                                .requestAttr("role", "USER"))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.code").value(200));
                System.out.printf("document_freshness_index event=delete_http_completed status=200 elapsed_ms=%d%n",
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                return null;
            });
            Thread requestThread = new Thread(request, "document-freshness-delete");
            requestThread.start();
            try {
                observe(search, started, List.of(new Milestone("delete_http_es_first_absent",
                        hits -> targetTexts(hits, DELETE_FILE).isEmpty())));
                request.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } finally {
                request.cancel(true);
                requestThread.join(TIMEOUT_MS);
            }

            assertEquals(0L, indexing.countByFileMd5(DELETE_FILE));
            assertEquals(1L, indexing.countByFileMd5(CONTROL_FILE));
            ErrorResponseException missing = assertThrows(ErrorResponseException.class, () -> minio.statObject(stat));
            assertEquals("NoSuchKey", missing.errorResponse().code(), "Expected the deleted object key to be absent");
            System.out.println("document_freshness_index event=delete_minio_object_absent code=NoSuchKey");
            mvc.perform(previewRequest).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value(404));
            mvc.perform(referenceRequest).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value(403));
            System.out.println("document_freshness_index event=delete_owner_access_denied preview_status=404 reference_status=403");
        }
    }

    private static MinioClient deletionMinioClient() {
        String user = System.getenv("TAOHYBRID_SDD002_MINIO_USER");
        String password = System.getenv("TAOHYBRID_SDD002_MINIO_PASSWORD");
        assertTrue(user != null && !user.isBlank() && password != null && !password.isBlank(),
                "Both isolated MinIO credential environment variables must be set");
        return MinioClient.builder().endpoint("http://127.0.0.1:19002").credentials(user, password).build();
    }

    private static MockMvc deletionMvc(ElasticsearchService indexing, MinioClient minio, String userId) {
        FileUpload upload = new FileUpload();
        upload.setFileMd5(DELETE_FILE);
        // Keep the production fallback confined to the same approved object key.
        upload.setFileName(DELETE_FILE);
        upload.setUserId(userId);
        upload.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_COMPLETED);
        AtomicBoolean exists = new AtomicBoolean(true);
        FileUploadRepository files = mock(FileUploadRepository.class);
        when(files.findFirstByFileMd5AndUserIdOrderByCreatedAtDesc(DELETE_FILE, userId))
                .thenAnswer(invocation -> exists.get() ? Optional.of(upload) : Optional.empty());
        when(files.findFirstByFileMd5OrderByCreatedAtDesc(DELETE_FILE))
                .thenAnswer(invocation -> exists.get() ? Optional.of(upload) : Optional.empty());
        when(files.findByUserIdOrIsPublicTrue(userId))
                .thenAnswer(invocation -> exists.get() ? List.of(upload) : List.of());
        when(files.deleteByFileMd5(DELETE_FILE)).thenAnswer(invocation -> exists.getAndSet(false) ? 1 : 0);
        User user = new User();
        user.setId(USER_ID);
        user.setUsername("synthetic-freshness-user");
        UserRepository users = mock(UserRepository.class);
        when(users.findById(USER_ID)).thenReturn(Optional.of(user));
        OrgTagCacheService tags = mock(OrgTagCacheService.class);
        when(tags.getUserEffectiveOrgTags(user.getUsername())).thenReturn(List.of());
        GraphDocumentStateService graph = mock(GraphDocumentStateService.class);
        when(graph.deleteGraphByFile(DELETE_FILE))
                .thenReturn(new GraphDocumentStateService.GraphFileCleanupResult(0, 0, 0, 0));

        DocumentService documents = new DocumentService();
        ReflectionTestUtils.setField(documents, "fileUploadRepository", files);

        when(stubLockedUploads(documents).getResultList())
                .thenAnswer(invocation -> exists.get() ? List.of(upload) : List.of());
        ReflectionTestUtils.setField(documents, "documentVectorRepository", mock(DocumentVectorRepository.class));
        ReflectionTestUtils.setField(documents, "chunkInfoRepository", mock(ChunkInfoRepository.class));
        ReflectionTestUtils.setField(documents, "elasticsearchService", indexing);
        ReflectionTestUtils.setField(documents, "stringRedisTemplate", mock(StringRedisTemplate.class));
        ReflectionTestUtils.setField(documents, "graphDocumentStateService", graph);
        UploadService uploads = mock(UploadService.class);
        when(uploads.transToPublicUrl(any())).thenAnswer(invocation -> invocation.getArgument(0));
        ReflectionTestUtils.setField(documents, "uploadService", uploads);
        ReflectionTestUtils.setField(documents, "minioClient", minio);
        ReflectionTestUtils.setField(documents, "bucketName", DELETE_BUCKET);
        ReflectionTestUtils.setField(documents, "userRepository", users);
        ReflectionTestUtils.setField(documents, "orgTagCacheService", tags);

        DocumentController controller = new DocumentController();
        ReflectionTestUtils.setField(controller, "documentService", documents);
        ReflectionTestUtils.setField(controller, "fileUploadRepository", files);
        JwtUtils jwt = mock(JwtUtils.class);
        when(jwt.extractUserIdFromToken(DELETE_OWNER_TOKEN_FIXTURE)).thenReturn(userId);
        ChatHandler chat = mock(ChatHandler.class);
        when(chat.getReferenceDetail(DELETE_SESSION, 1)).thenReturn(new ChatHandler.ReferenceInfo(
                DELETE_FILE, DELETE_FILE, null, null, null, null, null, null, null, null, null, null));
        ReflectionTestUtils.setField(controller, "jwtUtils", jwt);
        ReflectionTestUtils.setField(controller, "chatHandler", chat);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private static ReindexFixture reindexFixture(ElasticsearchService indexing, String userId) throws Exception {
        FileUpload upload = new FileUpload();
        upload.setFileMd5(TARGET_FILE);
        upload.setFileName("synthetic-freshness.txt");
        upload.setUserId(userId);
        upload.setOrgTag("synthetic");
        upload.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_PENDING);
        FileUploadRepository files = mock(FileUploadRepository.class);
        when(files.findFirstByFileMd5OrderByCreatedAtDesc(TARGET_FILE)).thenReturn(Optional.of(upload));

        UploadService uploads = mock(UploadService.class);
        byte[] content = NEW_TEXT.getBytes(StandardCharsets.UTF_8);
        when(uploads.getMergedFileStream(TARGET_FILE)).thenAnswer(invocation -> new GetObjectResponse(
                new Headers.Builder().build(), "synthetic", "synthetic", TARGET_FILE, new ByteArrayInputStream(content)));

        AtomicReference<List<DocumentVector>> parsedChunks = new AtomicReference<>(List.of());
        DocumentVectorRepository vectors = mock(DocumentVectorRepository.class);
        when(vectors.findSearchableChunksForOwner(TARGET_FILE, userId, "synthetic", false))
                .thenAnswer(invocation -> parsedChunks.get());

        ParseService parser = mock(ParseService.class);
        doAnswer(invocation -> {
            InputStream input = invocation.getArgument(1);
            DocumentVector chunk = new DocumentVector();
            chunk.setFileMd5(TARGET_FILE);
            chunk.setChunkId(1);
            chunk.setChunkType(DocumentVector.CHILD);
            chunk.setParentChunkId(PARENT_ID);
            chunk.setTextContent(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            parsedChunks.set(List.of(chunk));
            return null;
        }).when(parser).parseAndSave(eq(TARGET_FILE), any(InputStream.class), eq(userId), eq("synthetic"), eq(false), eq("synthetic-freshness.txt"));

        EmbeddingClient embeddings = mock(EmbeddingClient.class);
        when(embeddings.embedWithUsage(List.of(NEW_TEXT), userId, EmbeddingClient.UsageType.UPLOAD))
                .thenReturn(new EmbeddingClient.EmbeddingUsageResult(List.of(new float[]{1, 0, 0}), 7, "synthetic"));
        VectorizationService vectorization = new VectorizationService();
        ReflectionTestUtils.setField(vectorization, "embeddingClient", embeddings);
        ReflectionTestUtils.setField(vectorization, "elasticsearchService", indexing);
        ReflectionTestUtils.setField(vectorization, "documentVectorRepository", vectors);

        DocumentService documents = new DocumentService();
        ReflectionTestUtils.setField(documents, "fileUploadRepository", files);

        TypedQuery<FileUpload> lockedUploads = stubLockedUploads(documents);
        when(lockedUploads.getResultList()).thenReturn(List.of(upload));
        ReflectionTestUtils.setField(documents, "documentVectorRepository", vectors);
        ReflectionTestUtils.setField(documents, "uploadService", uploads);
        ReflectionTestUtils.setField(documents, "elasticsearchService", indexing);
        ReflectionTestUtils.setField(documents, "stringRedisTemplate", mock(StringRedisTemplate.class));
        ReflectionTestUtils.setField(documents, "parseService", parser);
        ReflectionTestUtils.setField(documents, "vectorizationService", vectorization);
        return new ReindexFixture(documents, upload, files, parser, lockedUploads);
    }

    private static TypedQuery<FileUpload> stubLockedUploads(DocumentService documents) {
        EntityManager entityManager = mock(EntityManager.class);
        TypedQuery<FileUpload> query = mock(TypedQuery.class, RETURNS_SELF);
        when(entityManager.createQuery(any(String.class), eq(FileUpload.class))).thenReturn(query);
        ReflectionTestUtils.setField(documents, "entityManager", entityManager);
        return query;
    }

    private static MockMvc reindexMvc(ElasticsearchService indexing, String userId) throws Exception {
        ReindexFixture fixture = reindexFixture(indexing, userId);
        DocumentController controller = new DocumentController();
        ReflectionTestUtils.setField(controller, "documentService", fixture.documents());
        ReflectionTestUtils.setField(controller, "fileUploadRepository", fixture.files());
        return MockMvcBuilders.standaloneSetup(controller)
                .alwaysExpect(result -> assertEquals(
                        FileUpload.VECTORIZATION_STATUS_COMPLETED, fixture.upload().getVectorizationStatus()))
                .build();
    }

    static RestClientTransport openTransport() {
        String configuredPort = System.getProperty("taohybrid.test.elasticsearch.port");
        assertNotNull(configuredPort, "Set taohybrid.test.elasticsearch.port to the isolated HTTP port");
        int port = Integer.parseInt(configuredPort);
        assertTrue(port >= 1024 && port <= 65535, "Expected a non-privileged test port");

        return new RestClientTransport(
                RestClient.builder(new HttpHost("127.0.0.1", port, "http"))
                        .setRequestConfigCallback(config -> config.setConnectTimeout(2_000).setSocketTimeout(3_000))
                        .build(),
                new JacksonJsonpMapper());
    }

    static ElasticsearchService createIndex(ElasticsearchClient client, String index) throws Exception {
        assertEquals("taohybrid-sdd001-local", client.info().clusterName(), "Expected the isolated SDD cluster");
        assertTrue(client.indices().create(request -> request.index(index)
                .settings(settings -> settings.numberOfShards("1").numberOfReplicas("0"))
                .mappings(mapping -> mapping
                        .properties("fileMd5", property -> property.keyword(keyword -> keyword))
                        .properties("chunkId", property -> property.integer(integer -> integer))
                        .properties("parentChunkId", property -> property.long_(number -> number))
                        .properties("textContent", property -> property.text(text -> text))
                        .properties("userId", property -> property.keyword(keyword -> keyword))
                        .properties("orgTag", property -> property.keyword(keyword -> keyword))
                        .properties("public", property -> property.boolean_(flag -> flag))))
                .acknowledged(), "Expected a newly created synthetic index");

        ElasticsearchService indexing = new ElasticsearchService();
        ReflectionTestUtils.setField(indexing, "esClient", client);
        ReflectionTestUtils.setField(indexing, "knowledgeIndexName", index);
        return indexing;
    }

    private static void observe(HybridSearchService search, long started, List<Milestone> milestones)
            throws InterruptedException {
        List<Milestone> pending = new ArrayList<>(milestones);
        long deadline = started + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        while (System.nanoTime() < deadline) {
            List<SearchResult> hits = search(search);
            long observed = System.nanoTime();
            if (observed >= deadline) {
                break;
            }
            if (hasControl(hits)) {
                pending.removeIf(milestone -> {
                    if (!milestone.matches().test(hits)) {
                        return false;
                    }
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(observed - started);
                    System.out.printf(
                            "document_freshness_index event=%s elapsed_ms=%d poll_interval_ms=%d timeout_ms=%d%n",
                            milestone.name(), elapsedMs, POLL_INTERVAL_MS, TIMEOUT_MS);
                    return true;
                });
                if (pending.isEmpty()) {
                    return;
                }
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
        fail("Timed out waiting for valid BM25 observations: " + pending.stream().map(Milestone::name).toList());
    }

    private static boolean hasControl(List<SearchResult> hits) {
        return hits.stream().filter(hit -> CONTROL_FILE.equals(hit.getFileMd5())
                && CONTROL_TEXT.equals(hit.getTextContent())).count() == 1;
    }

    private static List<String> targetTexts(List<SearchResult> hits) {
        return targetTexts(hits, TARGET_FILE);
    }

    private static List<String> targetTexts(List<SearchResult> hits, String fileMd5) {
        return hits.stream()
                .filter(hit -> fileMd5.equals(hit.getFileMd5()))
                .map(SearchResult::getTextContent)
                .toList();
    }

    private static List<SearchResult> search(HybridSearchService service) {
        return service.searchBm25WithPermission(QUERY, Long.toString(USER_ID), 10);
    }

    private static EsDocument chunk(String fileMd5, String text) {
        return new EsDocument(fileMd5 + "-1", fileMd5, 1, text, null, null,
                null, "synthetic", Long.toString(USER_ID), "synthetic", false);
    }

    private static HybridSearchService bm25Service(ElasticsearchClient client, String index) {
        User user = new User();
        user.setId(USER_ID);
        user.setUsername("synthetic-freshness-user");
        user.setRole(User.Role.USER);
        UserRepository users = mock(UserRepository.class);
        when(users.findById(USER_ID)).thenReturn(Optional.of(user));
        OrgTagCacheService tags = mock(OrgTagCacheService.class);
        when(tags.getUserEffectiveOrgTags(user.getUsername())).thenReturn(List.of());

        HybridSearchService service = new HybridSearchService();
        ReflectionTestUtils.setField(service, "esClient", client);
        ReflectionTestUtils.setField(service, "userRepository", users);
        ReflectionTestUtils.setField(service, "orgTagCacheService", tags);
        ReflectionTestUtils.setField(service, "fileUploadRepository", mock(FileUploadRepository.class));
        ReflectionTestUtils.setField(service, "knowledgeIndexName", index);
        return service;
    }

    private record ReindexFixture(
            DocumentService documents, FileUpload upload, FileUploadRepository files, ParseService parser,
            TypedQuery<FileUpload> lockedUploads) {
    }

    private record Milestone(String name, Predicate<List<SearchResult>> matches) {
    }
}
