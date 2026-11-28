package com.pulseguard.backend.security;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.pulseguard.backend.entity.ApiKey;
import com.pulseguard.backend.repository.ApiKeyRepository;
import com.pulseguard.backend.repository.TenantRepository;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * "Find the API key row for this prefix", with an in-memory cache in front of the database.
 * Without it, every request would run SELECT ... WHERE prefix = ?.
 */
@Component
public class ApiKeyLookup {

    static final Duration KEY_TTL = Duration.ofSeconds(60);       // how long a known key is remembered
    static final Duration UNKNOWN_TTL = Duration.ofSeconds(5);    // how long "no such prefix" is remembered
    private static final int MAX_ENTRIES = 10_000;                // hard cap: random prefixes can never fill the memory

    /** Immutable copy of the fields the filter needs. We never cache the JPA entity (it is mutable and detached). */
    public static final class CachedKey {
        private final UUID id;
        private final UUID tenantId;
        private final byte[] keyHash;
        private final boolean active;
        private final int ratePerMinute;   // the tenant's limit, cached together with the key
        // when we last wrote last_used_at; shared by all requests that hit this cache entry
        private final AtomicReference<Instant> lastUsedAt;

        private CachedKey(ApiKey row, int ratePerMinute) {
            this.id = row.getId();
            this.tenantId = row.getTenantId();
            this.keyHash = row.getKeyHash();
            this.active = row.isActive();
            this.ratePerMinute = ratePerMinute;
            this.lastUsedAt = new AtomicReference<>(row.getLastUsedAt());
        }

        public UUID id() { return id; }
        public UUID tenantId() { return tenantId; }
        public byte[] keyHash() { return keyHash; }
        public boolean active() { return active; }
        public int ratePerMinute() { return ratePerMinute; }
    }

    private final ApiKeyRepository apiKeyRepository;
    private final TenantRepository tenantRepository;

    private final Cache<String, CachedKey> keys = Caffeine.newBuilder()
            .expireAfterWrite(KEY_TTL)
            .maximumSize(MAX_ENTRIES)
            .build();

    // negative cache: a flood of made-up prefixes hits the DB once per prefix per 5 s, not once per request
    private final Cache<String, Boolean> unknownPrefixes = Caffeine.newBuilder()
            .expireAfterWrite(UNKNOWN_TTL)
            .maximumSize(MAX_ENTRIES)
            .build();

    public ApiKeyLookup(ApiKeyRepository apiKeyRepository, TenantRepository tenantRepository) {
        this.apiKeyRepository = apiKeyRepository;
        this.tenantRepository = tenantRepository;
    }

    public Optional<CachedKey> find(String prefix) {
        if (unknownPrefixes.getIfPresent(prefix) != null) {
            return Optional.empty();
        }
        // on a miss Caffeine runs the loader once, even if many threads ask at the same time; null is not cached
        CachedKey key = keys.get(prefix, p -> apiKeyRepository.findByPrefix(p).map(this::toCached).orElse(null));
        if (key == null) {
            unknownPrefixes.put(prefix, Boolean.TRUE);
            return Optional.empty();
        }
        return Optional.of(key);
    }

    // runs only on a cache miss: the key row plus the tenant's rate limit
    private CachedKey toCached(ApiKey row) {
        int ratePerMinute = tenantRepository.findRatePerMinuteById(row.getTenantId())
                .orElseThrow(() -> new IllegalStateException("API key has no tenant: " + row.getId()));
        return new CachedKey(row, ratePerMinute);
    }

    /** Forget this prefix now. Called when a key is revoked so it stops working immediately (on this instance). */
    public void invalidate(String prefix) {
        keys.invalidate(prefix);
        unknownPrefixes.invalidate(prefix);
    }

    /** At most one DB write per key per minute, never one per request. */
    public void recordUse(CachedKey key) {
        Instant now = Instant.now();
        Instant last = key.lastUsedAt.get();
        boolean stale = last == null || last.isBefore(now.minus(1, ChronoUnit.MINUTES));
        // compareAndSet: if 50 requests arrive together, exactly one wins and writes
        if (stale && key.lastUsedAt.compareAndSet(last, now)) {
            apiKeyRepository.updateLastUsedAt(key.id, now);
        }
    }
}
