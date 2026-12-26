package com.memory.context.engine.domain.brain.repository;

import com.memory.context.engine.domain.brain.entity.PersonalBrainModel;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface PersonalBrainModelRepository extends JpaRepository<PersonalBrainModel, Long> {

    Optional<PersonalBrainModel> findFirstByUserIdAndScopeKeyAndCurrentTrueOrderByVersionDesc(
            String userId, String scopeKey);

    Optional<PersonalBrainModel> findByUserIdAndScopeKeyAndVersion(
            String userId, String scopeKey, int version);

    @Query("SELECT m.version AS version, m.scopeKey AS scopeKey, m.deltaSummary AS deltaSummary, " +
            "m.sourceMemoryCount AS sourceMemoryCount, m.keyVersion AS keyVersion, m.current AS current, " +
            "m.createdAt AS createdAt FROM PersonalBrainModel m " +
            "WHERE m.userId = :userId AND m.scopeKey = :scopeKey ORDER BY m.version DESC")
    List<VersionSummaryView> findVersionSummaries(
            @Param("userId") String userId,
            @Param("scopeKey") String scopeKey);

    @Modifying
    @Query("UPDATE PersonalBrainModel m SET m.current = false WHERE m.userId = :userId AND m.scopeKey = :scopeKey AND m.current = true")
    void clearCurrentFlag(@Param("userId") String userId, @Param("scopeKey") String scopeKey);

    @Modifying
    void deleteByUserId(String userId);

    interface VersionSummaryView {
        int getVersion();
        String getScopeKey();
        String getDeltaSummary();
        int getSourceMemoryCount();
        int getKeyVersion();
        boolean isCurrent();
        java.time.Instant getCreatedAt();
    }
}
