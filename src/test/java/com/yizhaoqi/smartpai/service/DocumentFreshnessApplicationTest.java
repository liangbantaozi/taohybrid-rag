package com.yizhaoqi.smartpai.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.entity.EsDocument;
import com.yizhaoqi.smartpai.entity.SearchResult;
import com.yizhaoqi.smartpai.config.AppAuthProperties;
import com.yizhaoqi.smartpai.config.RedisConfig;
import com.yizhaoqi.smartpai.controller.ConversationController;
import com.yizhaoqi.smartpai.controller.ConversationSessionController;
import com.yizhaoqi.smartpai.controller.DocumentController;
import com.yizhaoqi.smartpai.model.Conversation;
import com.yizhaoqi.smartpai.model.ConversationSession;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.OrganizationTag;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.ConversationRepository;
import com.yizhaoqi.smartpai.repository.ConversationSessionRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfSystemProperty(named = "sdd002.application", matches = "true")
class DocumentFreshnessApplicationTest {
    private static final String SCHEMA = "taohybrid_sdd002";
    private static final String MARKER = "document-freshness-002";
    private static final String HISTORY = "/api/v1/users/conversation";
    private static final String SESSIONS = "/api/v1/users/conversations";
    private static final String REFERENCE = "/api/v1/documents/reference-detail";
    private static final String SEARCH_TEXT = "synthetic organization freshness handbook reference policy";

    @Test
    void organizationChangeCommitsAndOwnerReopensPersistedHistory() throws Exception {
        DataSource mysql = new DriverManagerDataSource(
                "jdbc:mysql://127.0.0.1:13317/" + SCHEMA
                        + "?sslMode=DISABLED&allowPublicKeyRetrieval=true&connectTimeout=3000&socketTimeout=5000",
                "root", "");
        JdbcTemplate jdbc = new JdbcTemplate(mysql);
        assertEquals(SCHEMA, jdbc.queryForObject("SELECT DATABASE()", String.class));
        assertEquals(List.of(MARKER),
                jdbc.queryForList("SELECT marker FROM sdd_fixture_marker", String.class));

        LettuceConnectionFactory lettuce = new LettuceConnectionFactory("127.0.0.1", 16382);
        lettuce.afterPropertiesSet();
        try {
            StringRedisTemplate redis = new StringRedisTemplate(lettuce);
            assertEquals(MARKER, redis.opsForValue().get("taohybrid:sdd:isolated-fixture"));

            try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
                context.registerBean(DataSource.class, () -> mysql);
                context.registerBean(StringRedisTemplate.class, () -> redis);
                context.registerBean(org.springframework.data.redis.connection.RedisConnectionFactory.class, () -> lettuce,
                        definition -> definition.setDestroyMethodName(""));
                context.getBeanFactory().registerSingleton("jwtUtils", mock(JwtUtils.class));
                context.register(FixtureConfig.class);
                context.refresh();
                try (RestClientTransport searchTransport = Boolean.getBoolean("sdd002.application.revokeSearch")
                        ? DocumentFreshnessIndexTest.openTransport() : null) {
                    exercise(context, jdbc, redis, searchTransport);
                }
            }
        } finally {
            lettuce.destroy();
        }
    }

    private static void exercise(AnnotationConfigApplicationContext context, JdbcTemplate jdbc,
                                 StringRedisTemplate redis, RestClientTransport searchTransport) throws Exception {
        String run = "sdd002-" + UUID.randomUUID();
        String oldParent = run + "-old-parent";
        String newParent = run + "-new-parent";
        String oldTag = run + "-old";
        String newTag = run + "-new";

        UserRepository users = context.getBean(UserRepository.class);
        OrganizationTagRepository tags = context.getBean(OrganizationTagRepository.class);
        User admin = saveUser(users, run + "-admin", User.Role.ADMIN, null);
        saveTag(tags, admin, oldParent, null);
        saveTag(tags, admin, newParent, null);
        saveTag(tags, admin, oldTag, oldParent);
        saveTag(tags, admin, newTag, newParent);
        User member = saveUser(users, run + "-member", User.Role.USER, oldTag);

        OrgTagCacheService cache = context.getBean(OrgTagCacheService.class);
        cache.cacheUserOrgTags(member.getUsername(), List.of(oldTag));
        assertEquals(List.of(oldTag), cache.getUserOrgTags(member.getUsername()));
        assertEquals(Set.of("DEFAULT", oldTag, oldParent),
                Set.copyOf(cache.getUserEffectiveOrgTags(member.getUsername())));
        String effectiveKey = "user:effective_org_tags:" + member.getUsername();
        assertTrue(Boolean.TRUE.equals(redis.hasKey(effectiveKey)));

        ConversationService conversations = context.getBean(ConversationService.class);
        conversations.ensureConversationSession(member.getId(), run, "Synthetic freshness session");
        String question = "Synthetic question marker";
        String answer = "Synthetic answer marker [1]";
        String documentId = UUID.randomUUID().toString().replace("-", "");
        User documentOwner = saveUser(users, run + "-document-owner", User.Role.USER, oldTag);
        cache.cacheUserOrgTags(documentOwner.getUsername(), List.of(oldTag));
        FileUploadRepository files = context.getBean(FileUploadRepository.class);
        String retainedDocumentId = UUID.randomUUID().toString().replace("-", "");
        saveFile(files, documentId, documentOwner, oldTag);
        saveFile(files, retainedDocumentId, member, oldTag);
        DocumentService documents = new DocumentService();
        ReflectionTestUtils.setField(documents, "fileUploadRepository", files);
        ReflectionTestUtils.setField(documents, "userRepository", users);
        ReflectionTestUtils.setField(documents, "orgTagCacheService", cache);
        conversations.recordConversation(member.getId(), question, answer, run, Map.of(
                "1", Map.of("fileMd5", documentId, "evidenceSnippet", "Synthetic revoked evidence"),
                "2", Map.of("fileMd5", retainedDocumentId, "evidenceSnippet", "Synthetic retained evidence")));

        JwtUtils jwt = context.getBean(JwtUtils.class);
        String token = run + "-history-fixture";
        String ownerToken = run + "-document-owner-fixture";
        when(jwt.extractUsernameFromToken(token)).thenReturn(member.getUsername());
        when(jwt.extractUserIdFromToken(token)).thenReturn(member.getId().toString());
        when(jwt.extractUserIdFromToken(ownerToken)).thenReturn(documentOwner.getId().toString());
        String authorization = "Bearer " + token;
        MockMvc referenceMvc = referenceMvc(documents, jwt, run, documentId);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                context.getBean(ConversationSessionController.class),
                context.getBean(ConversationController.class)).build();
        mvc.perform(get(HISTORY).header("Authorization", authorization).param("conversationId", run))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[1].referenceMappings['1'].evidenceSnippet").value("Synthetic revoked evidence"));
        referenceMvc.perform(get(REFERENCE).header("Authorization", authorization)
                        .param("sessionId", run).param("referenceNumber", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.fileMd5").value(documentId));

        HybridSearchService search = searchTransport == null ? null : prepareSearch(searchTransport, users, cache, files,
                documentId, documentOwner, retainedDocumentId, member, oldTag);
        if (search != null) {
            assertEquals(Set.of(documentId, retainedDocumentId), searchFiles(search, member),
                    "Expected both synthetic files before changing organization membership");
        }

        long started = System.nanoTime();
        context.getBean(UserService.class)
                .assignOrgTagsToUser(member.getId(), List.of(newTag), admin.getUsername());
        assertEquals(newTag,
                jdbc.queryForObject("SELECT org_tags FROM users WHERE id = ?", String.class, member.getId()));
        assertEquals(List.of(newTag), cache.getUserOrgTags(member.getUsername()));
        assertEquals(Set.of("DEFAULT", newTag, newParent),
                Set.copyOf(cache.getUserEffectiveOrgTags(member.getUsername())));
        assertTrue(Boolean.TRUE.equals(redis.hasKey(effectiveKey)));
        long observedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        if (search != null) {
            assertEquals(Set.of(retainedDocumentId), searchFiles(search, member),
                    "Expected only the still-authorized document after the committed organization change");
            long searchMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue(searchFiles(search, documentOwner).contains(documentId),
                    "Expected the same index to retain the document for its authorized owner");
            System.out.printf("document_freshness_application revoked_search_absent_ms=%d retained_hits=1%n", searchMs);
        }
        System.out.printf("document_freshness_application org_commit_and_cache_observed_ms=%d%n", observedMs);

        referenceMvc.perform(get(REFERENCE).header("Authorization", authorization)
                        .param("sessionId", run).param("referenceNumber", "1"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));
        long deniedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        referenceMvc.perform(get(REFERENCE).header("Authorization", "Bearer " + ownerToken)
                        .param("sessionId", run + "-document-owner").param("referenceNumber", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.fileMd5").value(documentId));
        System.out.printf("document_freshness_application revoked_reference_denied_ms=%d status=403%n", deniedMs);
        mvc.perform(get(SESSIONS).header("Authorization", authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].conversationId").value(run));
        mvc.perform(put(SESSIONS + "/{conversationId}/switch", run).header("Authorization", authorization))
                .andExpect(status().isOk());
        assertEquals(run, redis.opsForValue().get("user:" + member.getId() + ":current_conversation"));
        mvc.perform(get(HISTORY).header("Authorization", authorization).param("conversationId", run))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].role").value("user"))
                .andExpect(jsonPath("$.data[0].content").value(question))
                .andExpect(jsonPath("$.data[1].role").value("assistant"))
                .andExpect(jsonPath("$.data[1].conversationId").value(run))
                .andExpect(jsonPath("$.data[1].content").value(answer))
                .andExpect(jsonPath("$.data[1].referenceMappings['1']").doesNotExist())
                .andExpect(jsonPath("$.data[1].referenceMappings['2'].fileMd5").value(retainedDocumentId))
                .andExpect(jsonPath("$.data[1].referenceMappings['2'].evidenceSnippet").value("Synthetic retained evidence"));
        mvc.perform(get(HISTORY).header("Authorization", authorization))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[1].content").value(answer))
                .andExpect(jsonPath("$.data[1].referenceMappings['1']").doesNotExist())
                .andExpect(jsonPath("$.data[1].referenceMappings['2'].fileMd5").value(retainedDocumentId));
    }

    private static HybridSearchService prepareSearch(RestClientTransport transport, UserRepository users,
                                                      OrgTagCacheService cache, FileUploadRepository files,
                                                      String documentId, User documentOwner,
                                                      String retainedDocumentId, User member, String orgTag) throws Exception {
        ElasticsearchClient client = new ElasticsearchClient(transport);
        String index = "synthetic-document-freshness-revoke-" + UUID.randomUUID();
        ElasticsearchService indexing = DocumentFreshnessIndexTest.createIndex(client, index);
        indexing.bulkIndex(List.of(
                new EsDocument(documentId, documentId, 1, SEARCH_TEXT, null, null,
                        null, "synthetic", documentOwner.getId().toString(), orgTag, false),
                new EsDocument(retainedDocumentId, retainedDocumentId, 1, SEARCH_TEXT, null, null,
                        null, "synthetic", member.getId().toString(), orgTag, false)));
        client.indices().refresh(request -> request.index(index));

        HybridSearchService search = new HybridSearchService();
        ReflectionTestUtils.setField(search, "esClient", client);
        ReflectionTestUtils.setField(search, "userRepository", users);
        ReflectionTestUtils.setField(search, "orgTagCacheService", cache);
        ReflectionTestUtils.setField(search, "fileUploadRepository", files);
        ReflectionTestUtils.setField(search, "knowledgeIndexName", index);
        return search;
    }

    private static Set<String> searchFiles(HybridSearchService search, User viewer) {
        return search.searchBm25WithPermission(SEARCH_TEXT, viewer.getId().toString(), 10).stream()
                .map(SearchResult::getFileMd5).collect(Collectors.toSet());
    }

    private static void saveFile(FileUploadRepository files, String fileId, User owner, String orgTag) {
        FileUpload document = new FileUpload();
        document.setFileMd5(fileId);
        document.setFileName("synthetic-freshness.txt");
        document.setUserId(owner.getId().toString());
        document.setOrgTag(orgTag);
        document.setStatus(FileUpload.STATUS_COMPLETED);
        document.setVectorizationStatus(FileUpload.VECTORIZATION_STATUS_COMPLETED);
        files.save(document);
    }

    private static MockMvc referenceMvc(DocumentService documents, JwtUtils jwt, String sessionId, String documentId) {
        ChatHandler handler = mock(ChatHandler.class);
        var detail = new ChatHandler.ReferenceInfo(
                documentId, "synthetic-freshness.txt", null, null, null, null, null, null, null, null, null, null);
        when(handler.getReferenceDetail(sessionId, 1)).thenReturn(detail);
        when(handler.getReferenceDetail(sessionId + "-document-owner", 1)).thenReturn(detail);

        DocumentController controller = new DocumentController();
        ReflectionTestUtils.setField(controller, "documentService", documents);
        ReflectionTestUtils.setField(controller, "chatHandler", handler);
        ReflectionTestUtils.setField(controller, "jwtUtils", jwt);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private static User saveUser(UserRepository users, String username, User.Role role, String tag) {
        User user = new User();
        user.setUsername(username);
        user.setPassword("synthetic-fixture-placeholder");
        user.setRole(role);
        user.setOrgTags(tag);
        return users.save(user);
    }

    private static void saveTag(OrganizationTagRepository tags, User admin, String id, String parent) {
        OrganizationTag tag = new OrganizationTag();
        tag.setTagId(id);
        tag.setName(id);
        tag.setParentTag(parent);
        tag.setCreatedBy(admin);
        tags.save(tag);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableTransactionManagement
    @EnableJpaRepositories(basePackageClasses = UserRepository.class,
            includeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = {
                    UserRepository.class, OrganizationTagRepository.class,
                    ConversationRepository.class, ConversationSessionRepository.class, FileUploadRepository.class
            }))
    @Import({RedisConfig.class, OrgTagCacheService.class, UserService.class, ConversationService.class,
            ConversationController.class, ConversationSessionController.class})
    static class FixtureConfig {
        @Bean
        LocalContainerEntityManagerFactoryBean entityManagerFactory(DataSource mysql) {
            LocalContainerEntityManagerFactoryBean factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(mysql);
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setManagedTypes(PersistenceManagedTypes.of(User.class.getName(), OrganizationTag.class.getName(),
                    Conversation.class.getName(), ConversationSession.class.getName(), FileUpload.class.getName()));
            factory.setJpaPropertyMap(Map.of(
                    "hibernate.hbm2ddl.auto", "update",
                    "hibernate.physical_naming_strategy",
                    "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
            return factory;
        }

        @Bean
        JpaTransactionManager transactionManager(EntityManagerFactory entityManagerFactory) {
            return new JpaTransactionManager(entityManagerFactory);
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        AppAuthProperties appAuthProperties() {
            return new AppAuthProperties();
        }

        @Bean
        InviteCodeService inviteCodeService() {
            return mock(InviteCodeService.class);
        }

        @Bean
        UsageQuotaService usageQuotaService() {
            return mock(UsageQuotaService.class);
        }
    }
}
