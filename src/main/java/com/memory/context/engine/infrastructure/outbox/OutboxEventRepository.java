package com.memory.context.engine.infrastructure.outbox;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface OutboxEventRepository extends JpaRepository<OutboxEvent, Long> {

    @Query(value = """
            SELECT * FROM outbox_events
            WHERE status = 'PENDING'
               OR (status = 'FAILED'
                   AND retry_count < (CASE WHEN event_type = 'LINK_MEMORY' THEN :linkMaxRetries ELSE :maxRetries END)
                   AND (next_retry_at IS NULL OR next_retry_at <= NOW()))
               OR (status = 'PROCESSING' AND locked_at < NOW() - INTERVAL '5 minutes')
            ORDER BY created_at ASC
            LIMIT :batchSize
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<OutboxEvent> claimNextBatch(
            @Param("batchSize") int batchSize,
            @Param("maxRetries") int maxRetries,
            @Param("linkMaxRetries") int linkMaxRetries);
}
