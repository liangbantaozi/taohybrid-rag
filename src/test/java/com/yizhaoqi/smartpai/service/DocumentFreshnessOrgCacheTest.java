package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.config.RedisConfig;
import com.yizhaoqi.smartpai.model.OrganizationTag;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.OrganizationTagRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@EnabledIfSystemProperty(named = "taohybrid.test.documentFreshness.enabled", matches = "true")
class DocumentFreshnessOrgCacheTest {
    private static final String FIXTURE_KEY = "taohybrid:sdd:isolated-fixture";
    private static final String FIXTURE_VALUE = "document-freshness-002";
    private static final String OLD_TAG = "synthetic-freshness-old";
    private static final String OLD_PARENT = "synthetic-freshness-old-parent";
    private static final String NEW_TAG = "synthetic-freshness-new";
    private static final String NEW_PARENT = "synthetic-freshness-new-parent";
    private static final long POLL_INTERVAL_MS = 50L;
    private static final long TIMEOUT_MS = 5_000L;

    @Test
    void measuresExplicitAndEffectiveTagCacheRefreshAfterAdminAssignment() throws InterruptedException {
        String configuredPort = System.getProperty("taohybrid.test.redis.port");
        assertNotNull(configuredPort, "Set taohybrid.test.redis.port to the isolated Redis port");
        int port = Integer.parseInt(configuredPort);
        assertTrue(port >= 1024 && port <= 65535, "Expected a non-privileged test port");

        LettuceConnectionFactory connectionFactory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration("127.0.0.1", port),
                LettuceClientConfiguration.builder().commandTimeout(Duration.ofSeconds(2)).build());
        connectionFactory.afterPropertiesSet();
        try {
            StringRedisTemplate sentinel = new StringRedisTemplate(connectionFactory);
            assertEquals(FIXTURE_VALUE, sentinel.opsForValue().get(FIXTURE_KEY), "Expected the isolated Redis fixture");

            RedisTemplate<String, Object> redis = new RedisConfig().redisTemplate(connectionFactory);
            redis.afterPropertiesSet();
            String username = "synthetic-document-freshness-" + UUID.randomUUID();
            String explicitKey = "user:org_tags:" + username;
            String effectiveKey = "user:effective_org_tags:" + username;
            String primaryKey = "user:primary_org:" + username;
            for (String key : List.of(explicitKey, effectiveKey, primaryKey)) {
                assertEquals(Boolean.FALSE, redis.hasKey(key), "Expected an unused synthetic cache key");
            }

            User user = new User();
            user.setId(101L);
            user.setUsername(username);
            user.setRole(User.Role.USER);
            user.setOrgTags(OLD_TAG);
            User admin = new User();
            admin.setUsername("synthetic-freshness-admin");
            admin.setRole(User.Role.ADMIN);

            UserRepository users = mock(UserRepository.class);
            when(users.findById(user.getId())).thenReturn(Optional.of(user));
            when(users.findByUsername(admin.getUsername())).thenReturn(Optional.of(admin));
            OrganizationTagRepository tags = mock(OrganizationTagRepository.class);
            when(tags.existsByTagId(NEW_TAG)).thenReturn(true);
            when(tags.findByTagId(OLD_TAG)).thenReturn(Optional.of(tagWithParent(OLD_TAG, OLD_PARENT)));
            when(tags.findByTagId(NEW_TAG)).thenReturn(Optional.of(tagWithParent(NEW_TAG, NEW_PARENT)));

            OrgTagCacheService cache = new OrgTagCacheService();
            ReflectionTestUtils.setField(cache, "redisTemplate", redis);
            ReflectionTestUtils.setField(cache, "organizationTagRepository", tags);
            UserService service = new UserService();
            ReflectionTestUtils.setField(service, "userRepository", users);
            ReflectionTestUtils.setField(service, "organizationTagRepository", tags);
            ReflectionTestUtils.setField(service, "orgTagCacheService", cache);

            cache.cacheUserOrgTags(username, List.of(OLD_TAG));
            assertEquals(List.of(OLD_TAG), cache.getUserOrgTags(username));
            assertEquals(Set.of("DEFAULT", OLD_TAG, OLD_PARENT), Set.copyOf(cache.getUserEffectiveOrgTags(username)));
            assertEquals(Boolean.TRUE, redis.hasKey(effectiveKey), "Expected the old effective tags in Redis");
            assertEquals(Set.of("DEFAULT", OLD_TAG, OLD_PARENT), Set.copyOf(cache.getUserEffectiveOrgTags(username)));

            long started = System.nanoTime();
            service.assignOrgTagsToUser(user.getId(), List.of(NEW_TAG), admin.getUsername());
            observeUpdatedTags(cache, username, started);

            assertEquals(Boolean.TRUE, redis.hasKey(effectiveKey), "Expected the updated effective tags in Redis");
            assertEquals(Set.of("DEFAULT", NEW_TAG, NEW_PARENT), Set.copyOf(cache.getUserEffectiveOrgTags(username)));
            assertEquals(NEW_TAG, user.getOrgTags());
            verify(users).save(user);
        } finally {
            connectionFactory.destroy();
        }
    }

    private static void observeUpdatedTags(OrgTagCacheService cache, String username, long started)
            throws InterruptedException {
        long deadline = started + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS);
        Long newFirstVisibleMs = null;
        Long oldFirstAbsentMs = null;
        while (System.nanoTime() < deadline) {
            List<String> explicit = cache.getUserOrgTags(username);
            List<String> effective = cache.getUserEffectiveOrgTags(username);
            long observed = System.nanoTime();
            if (observed >= deadline) {
                break;
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(observed - started);
            if (explicit != null && effective.contains("DEFAULT")) {
                if (newFirstVisibleMs == null && explicit.contains(NEW_TAG)
                        && effective.containsAll(List.of(NEW_TAG, NEW_PARENT))) {
                    newFirstVisibleMs = elapsedMs;
                }
                if (oldFirstAbsentMs == null && !explicit.contains(OLD_TAG)
                        && !effective.contains(OLD_TAG) && !effective.contains(OLD_PARENT)) {
                    oldFirstAbsentMs = elapsedMs;
                }
                if (List.of(NEW_TAG).equals(explicit)
                        && Set.of("DEFAULT", NEW_TAG, NEW_PARENT).equals(Set.copyOf(effective))) {
                    System.out.printf("document_freshness_org_cache new_first_visible_ms=%d old_first_absent_ms=%d"
                                    + " poll_interval_ms=%d timeout_ms=%d%n",
                            newFirstVisibleMs, oldFirstAbsentMs, POLL_INTERVAL_MS, TIMEOUT_MS);
                    return;
                }
            }
            Thread.sleep(POLL_INTERVAL_MS);
        }
        fail("Timed out waiting for the new explicit and effective tags and the removal of the old tags");
    }

    private static OrganizationTag tagWithParent(String tagId, String parentId) {
        OrganizationTag tag = new OrganizationTag();
        tag.setTagId(tagId);
        tag.setParentTag(parentId);
        return tag;
    }
}
