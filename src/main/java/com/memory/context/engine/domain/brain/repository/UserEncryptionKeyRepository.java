package com.memory.context.engine.domain.brain.repository;

import com.memory.context.engine.domain.brain.entity.UserEncryptionKey;
import org.springframework.data.jpa.repository.JpaRepository;

public interface UserEncryptionKeyRepository extends JpaRepository<UserEncryptionKey, String> {
}
