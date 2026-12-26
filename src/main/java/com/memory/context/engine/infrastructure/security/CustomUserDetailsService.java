package com.memory.context.engine.infrastructure.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.memory.context.engine.domain.user.entity.User;
import com.memory.context.engine.domain.user.repository.UserRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * Loads UserDetails by username OR email with a short-lived L1 Caffeine cache (60s).
 */
@Slf4j
@Service
public class CustomUserDetailsService implements UserDetailsService {

    private final UserRepository userRepository;
    private final Cache<String, User> userCache;

    public CustomUserDetailsService(UserRepository userRepository) {
        this.userRepository = userRepository;
        this.userCache = Caffeine.newBuilder()
                .maximumSize(2000)
                .expireAfterWrite(60, TimeUnit.SECONDS)
                .build();
    }

    @Override
    public UserDetails loadUserByUsername(String identifier) throws UsernameNotFoundException {
        String key = identifier.trim().toLowerCase();
        User cached = userCache.getIfPresent(key);
        if (cached != null) {
            return cached;
        }

        User user = userRepository.findByIdentifier(identifier.trim())
                .orElseThrow(() -> new UsernameNotFoundException("User not found: " + identifier));
        log.debug("Loaded user: username={}, enabled={}, role={}",
                user.getUsername(), user.isEnabled(), user.getRole());
        userCache.put(user.getUsername().toLowerCase(), user);
        if (user.getEmail() != null && !user.getEmail().isBlank()) {
            userCache.put(user.getEmail().toLowerCase(), user);
        }
        return user;
    }

    public void evict(String username) {
        if (username != null) {
            userCache.invalidate(username.trim().toLowerCase());
        }
    }

    public void evict(User user) {
        if (user == null) {
            return;
        }
        evict(user.getUsername());
        if (user.getEmail() != null) {
            evict(user.getEmail());
        }
    }
}
