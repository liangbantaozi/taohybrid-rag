package com.yizhaoqi.smartpai.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 多会话感知的 WebSocket 会话注册表：
 * 1. 支持同一用户多标签页 / 多端同时在线（userId -> Map<sessionId, WebSocketSession>），互不顶号；
 * 2. 支持按 generationId 精准投递到发起提问的源会话，若源会话断开则自动回退到该用户的其余活跃连接。
 */
@Component
public class ChatSessionRegistry {

    private static final Logger logger = LoggerFactory.getLogger(ChatSessionRegistry.class);

    private final ConcurrentHashMap<String, ConcurrentHashMap<String, WebSocketSession>> userSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> generationToSessionId = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;

    public ChatSessionRegistry(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public void registerSession(String userId, WebSocketSession session) {
        if (userId == null || session == null || session.getId() == null) {
            return;
        }
        userSessions.computeIfAbsent(userId, ignored -> new ConcurrentHashMap<>())
                .put(session.getId(), session);
    }

    public void unregisterSession(String userId, WebSocketSession session) {
        if (userId == null || session == null || session.getId() == null) {
            return;
        }
        ConcurrentHashMap<String, WebSocketSession> map = userSessions.get(userId);
        if (map != null) {
            map.remove(session.getId(), session);
            if (map.isEmpty()) {
                userSessions.remove(userId, map);
            }
        }
    }

    public void bindGenerationSession(String generationId, WebSocketSession session) {
        if (generationId != null && !generationId.isBlank() && session != null && session.getId() != null) {
            generationToSessionId.put(generationId, session.getId());
        }
    }

    public void unbindGenerationSession(String generationId) {
        if (generationId != null) {
            generationToSessionId.remove(generationId);
        }
    }

    public WebSocketSession getCurrentSession(String userId) {
        ConcurrentHashMap<String, WebSocketSession> map = userSessions.get(userId);
        if (map == null || map.isEmpty()) {
            return null;
        }
        for (WebSocketSession session : map.values()) {
            if (session != null && session.isOpen()) {
                return session;
            }
        }
        return null;
    }

    public int getActiveSessionCount(String userId) {
        ConcurrentHashMap<String, WebSocketSession> map = userSessions.get(userId);
        if (map == null || map.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (WebSocketSession session : map.values()) {
            if (session != null && session.isOpen()) {
                count++;
            }
        }
        return count;
    }

    public void sendJsonToUser(String userId, Map<String, ?> payload) {
        if (userId == null || payload == null) {
            return;
        }
        Object genIdObj = payload.get("generationId");
        String generationId = genIdObj instanceof String str && !str.isBlank() ? str : null;
        sendJsonToGeneration(userId, generationId, payload);
    }

    public void sendJsonToGeneration(String userId, String generationId, Map<String, ?> payload) {
        ConcurrentHashMap<String, WebSocketSession> map = userSessions.get(userId);
        if (map == null || map.isEmpty()) {
            logger.debug("用户 {} 当前没有可用的 WebSocket 会话，跳过发送", userId);
            return;
        }

        String serialized;
        try {
            serialized = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            logger.error("序列化 WebSocket 消息失败: userId={}, error={}", userId, e.getMessage(), e);
            return;
        }

        if (generationId != null) {
            String targetSessionId = generationToSessionId.get(generationId);
            if (targetSessionId != null) {
                WebSocketSession target = map.get(targetSessionId);
                if (target != null && target.isOpen()) {
                    if (deliverText(userId, target, serialized)) {
                        return;
                    }
                }
            }
        }

        List<Map.Entry<String, WebSocketSession>> snapshot = new ArrayList<>(map.entrySet());
        boolean delivered = false;
        for (Map.Entry<String, WebSocketSession> entry : snapshot) {
            WebSocketSession session = entry.getValue();
            if (session == null || !session.isOpen()) {
                map.remove(entry.getKey(), session);
                continue;
            }
            if (deliverText(userId, session, serialized)) {
                delivered = true;
            }
        }
        if (!delivered) {
            logger.debug("用户 {} 的所有 WebSocket 会话均不可写，跳过发送", userId);
        }
    }

    private boolean deliverText(String userId, WebSocketSession session, String jsonText) {
        try {
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(jsonText));
                    return true;
                }
            }
        } catch (Exception e) {
            logger.error("向用户 {} 会话 {} 发送 WebSocket 消息失败: {}", userId, session.getId(), e.getMessage(), e);
        }
        return false;
    }
}
