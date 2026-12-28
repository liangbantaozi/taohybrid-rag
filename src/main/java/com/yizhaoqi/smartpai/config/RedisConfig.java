package com.yizhaoqi.smartpai.config;

import com.yizhaoqi.smartpai.service.ChatHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

import java.nio.charset.StandardCharsets;

@Configuration
public class RedisConfig {

    private static final Logger logger = LoggerFactory.getLogger(RedisConfig.class);

    @Bean
    public RedisTemplate<String, Object> redisTemplate(RedisConnectionFactory connectionFactory) {
        RedisTemplate<String, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(connectionFactory);
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new GenericJackson2JsonRedisSerializer());
        return template;
    }

    @Bean
    @ConditionalOnBean(ChatHandler.class)
    @ConditionalOnProperty(name = "chat.stop.pubsub.enabled", havingValue = "true", matchIfMissing = true)
    public RedisMessageListenerContainer chatStopMessageListenerContainer(
            RedisConnectionFactory connectionFactory,
            ObjectProvider<ChatHandler> chatHandlerProvider) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.setErrorHandler(t -> logger.warn("Redis 跨节点停止订阅通道异常: {}", t.getMessage()));
        ChatHandler chatHandler = chatHandlerProvider.getIfAvailable();
        if (chatHandler != null) {
            container.addMessageListener((message, pattern) -> {
                String payload = new String(message.getBody(), StandardCharsets.UTF_8);
                chatHandler.handleRemoteStopSignal(payload);
            }, new ChannelTopic(ChatHandler.STOP_PUBSUB_CHANNEL));
        }
        return container;
    }
}
