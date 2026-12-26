package com.memory.context.engine.domain.topic.service;

import com.memory.context.engine.domain.common.exception.InvalidMemoryStateException;
import com.memory.context.engine.domain.common.exception.ResourceNotFoundException;
import com.memory.context.engine.domain.memory.entity.Memory;
import com.memory.context.engine.domain.memory.repository.MemoryRepository;
import com.memory.context.engine.domain.topic.entity.Topic;
import com.memory.context.engine.domain.topic.repository.TopicRepository;
import com.memory.context.engine.infrastructure.cache.UserCacheEvictor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class TopicService {

    private static final int MAX_TAGS_PER_CALL = 25;

    private final TopicRepository topicRepository;
    private final MemoryRepository memoryRepository;
    private final JdbcTemplate jdbcTemplate;
    private final UserCacheEvictor userCacheEvictor;

    @Transactional
    public Topic createTopic(String name, String description) {
        String userId = getCurrentUser();
        String normalized = normalizeTopicName(name);
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Topic name must not be blank");
        }
        String safeDesc = description != null && description.length() > 500
                ? description.substring(0, 500)
                : description;

        jdbcTemplate.update(
                "INSERT INTO topics (user_id, name, description, created_at) VALUES (?, ?, ?, NOW()) " +
                        "ON CONFLICT (user_id, name) DO NOTHING",
                userId, normalized, safeDesc);

        return topicRepository.findByUserIdAndName(userId, normalized)
                .orElseThrow(() -> new IllegalStateException("Failed to create topic '" + normalized + "'"));
    }

    @Transactional(readOnly = true)
    public List<Topic> getTopics() {
        return topicRepository.findByUserId(getCurrentUser());
    }

    @Transactional
    public void tagMemory(Long memoryId, List<String> topicNames) {
        String userId = getCurrentUser();
        if (topicNames == null || topicNames.isEmpty()) {
            return;
        }
        if (topicNames.size() > MAX_TAGS_PER_CALL) {
            throw new IllegalArgumentException("Cannot add more than " + MAX_TAGS_PER_CALL + " topics at once");
        }

        Memory memory = memoryRepository.findById(memoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Memory not found"));

        if (!memory.getUserId().equals(userId)) {
            throw new ResourceNotFoundException("Memory not found"); // Security: hide existence
        }
        if (memory.isArchived()) {
            throw new InvalidMemoryStateException("Cannot tag an archived memory");
        }

        Set<Topic> topics = new LinkedHashSet<>();
        for (String name : topicNames) {
            String normalized = normalizeTopicName(name);
            if (normalized.isEmpty()) {
                continue;
            }
            topics.add(createTopic(normalized, null));
        }

        if (!topics.isEmpty()) {
            memory.getTopics().addAll(topics);
            memoryRepository.save(memory);
            userCacheEvictor.evictAllForUser(userId, memoryId);
        }
    }

    private String normalizeTopicName(String raw) {
        if (raw == null) return "";
        String normalized = raw.trim().toLowerCase(Locale.ROOT).replaceAll("^#+", "");
        return normalized.length() > 60 ? normalized.substring(0, 60) : normalized;
    }

    private String getCurrentUser() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }
}
