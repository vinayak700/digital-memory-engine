package com.memory.context.engine.infrastructure.cache;

import com.memory.context.engine.domain.cognition.BrainDigestService;
import com.memory.context.engine.domain.cognition.BrainXRayService;
import com.memory.context.engine.domain.intelligence.cache.SemanticCacheService;
import com.memory.context.engine.domain.search.service.SearchService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Multi-replica Redis Pub/Sub L1 cache invalidator.
 * Whenever any backend node mutates a user's memories, graph, or outcome scores,
 * it publishes "<nodeId>|<scope>|<userId>" to channel "dme:cache:evict".
 * Every peer replica immediately drops that user's local L1 Caffeine entries
 * (Search, Brain X-Ray, Brain Digest, Semantic Answer Cache). Strictly fail-open.
 */
@Slf4j
@Configuration
public class CacheInvalidationPubSubConfig {

    public static final String CHANNEL = "dme:cache:evict";
    public static final String NODE_ID = UUID.randomUUID().toString().substring(0, 8);

    @Bean
    public RedisMessageListenerContainer cacheInvalidationListenerContainer(
            RedisConnectionFactory connectionFactory,
            ObjectProvider<SearchService> searchProvider,
            ObjectProvider<BrainXRayService> xrayProvider,
            ObjectProvider<BrainDigestService> digestProvider,
            ObjectProvider<SemanticCacheService> semanticProvider) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.setErrorHandler(err ->
                log.debug("Fail-open Redis Pub/Sub listener notice: {}", err.getMessage()));

        MessageListener listener = (Message message, byte[] pattern) -> {
            try {
                String payload = new String(message.getBody(), StandardCharsets.UTF_8);
                String[] parts = payload.split("\\|", 3);
                if (parts.length != 3) return;
                String originNode = parts[0];
                String scope = parts[1];
                String userId = parts[2];
                if (NODE_ID.equals(originNode) || userId.isBlank()) {
                    return; // Already evicted locally on origin node
                }

                if ("GRAPH".equals(scope)) {
                    BrainXRayService xray = xrayProvider.getIfAvailable();
                    if (xray != null) xray.evictL1ForUser(userId);
                    BrainDigestService digest = digestProvider.getIfAvailable();
                    if (digest != null) digest.evict(userId);
                } else {
                    SearchService search = searchProvider.getIfAvailable();
                    if (search != null) search.evictL1ForUser(userId);
                    BrainXRayService xray = xrayProvider.getIfAvailable();
                    if (xray != null) xray.evictL1ForUser(userId);
                    BrainDigestService digest = digestProvider.getIfAvailable();
                    if (digest != null) digest.evict(userId);
                    SemanticCacheService semantic = semanticProvider.getIfAvailable();
                    if (semantic != null) semantic.clearUserNamespacesByPrefixL1Only(UserCacheEvictor.ANSWERS_CACHE, userId);
                }
            } catch (Exception e) {
                log.debug("Fail-open Pub/Sub L1 eviction skipped: {}", e.getMessage());
            }
        };

        container.addMessageListener(listener, new ChannelTopic(CHANNEL));
        container.setAutoStartup(false);
        return container;
    }

    @Bean
    public org.springframework.context.ApplicationListener<org.springframework.boot.context.event.ApplicationReadyEvent>
            cacheInvalidationStarter(
                    RedisMessageListenerContainer container,
                    @org.springframework.beans.factory.annotation.Qualifier("taskExecutor") java.util.concurrent.Executor taskExecutor) {
        return event -> taskExecutor.execute(() -> {
            try {
                if (!container.isRunning()) {
                    container.start();
                }
            } catch (Exception e) {
                log.warn("Fail-open Redis Pub/Sub listener did not start (L1 cache still active locally): {}", e.getMessage());
            }
        });
    }

    public static void publish(StringRedisTemplate template, String scope, String userId) {
        if (template == null || userId == null || userId.isBlank()) return;
        try {
            template.convertAndSend(CHANNEL, NODE_ID + "|" + scope + "|" + userId);
        } catch (Exception e) {
            log.debug("Fail-open Pub/Sub eviction publish skipped: {}", e.getMessage());
        }
    }
}
