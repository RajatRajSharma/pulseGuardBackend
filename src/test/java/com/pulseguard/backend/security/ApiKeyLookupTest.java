package com.pulseguard.backend.security;

import com.pulseguard.backend.entity.ApiKey;
import com.pulseguard.backend.repository.ApiKeyRepository;
import com.pulseguard.backend.repository.TenantRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApiKeyLookupTest {

    private ApiKeyRepository repo;
    private ApiKeyLookup lookup;

    @BeforeEach
    void setUp() {
        repo = mock(ApiKeyRepository.class);
        TenantRepository tenants = mock(TenantRepository.class);
        when(tenants.findRatePerMinuteById(any())).thenReturn(Optional.of(6000));
        lookup = new ApiKeyLookup(repo, tenants);
    }

    private ApiKey row(String prefix) {
        ApiKey k = new ApiKey();
        k.setId(UUID.randomUUID());
        k.setTenantId(UUID.randomUUID());
        k.setPrefix(prefix);
        k.setKeyHash(new byte[]{1, 2, 3});
        return k;
    }

    @Test
    void secondLookupOfTheSamePrefixDoesNotTouchTheDatabase() {
        when(repo.findByPrefix("abc")).thenReturn(Optional.of(row("abc")));

        lookup.find("abc");
        lookup.find("abc");
        lookup.find("abc");

        verify(repo, times(1)).findByPrefix("abc");
    }

    @Test
    void unknownPrefixIsRememberedSoRandomKeysDoNotHammerTheDatabase() {
        when(repo.findByPrefix("nope")).thenReturn(Optional.empty());

        assertThat(lookup.find("nope")).isEmpty();
        assertThat(lookup.find("nope")).isEmpty();

        verify(repo, times(1)).findByPrefix("nope");
    }

    @Test
    void invalidateForcesAFreshReadSoARevokedKeyStopsWorking() {
        ApiKey active = row("abc");
        when(repo.findByPrefix("abc")).thenReturn(Optional.of(active));
        assertThat(lookup.find("abc").orElseThrow().active()).isTrue();

        ApiKey revoked = row("abc");
        revoked.setActive(false);
        when(repo.findByPrefix("abc")).thenReturn(Optional.of(revoked));
        lookup.invalidate("abc");

        assertThat(lookup.find("abc").orElseThrow().active()).isFalse();
    }

    @Test
    void lastUsedIsWrittenOnceNotOnEveryRequest() {
        when(repo.findByPrefix("abc")).thenReturn(Optional.of(row("abc")));
        ApiKeyLookup.CachedKey key = lookup.find("abc").orElseThrow();

        for (int i = 0; i < 50; i++) {
            lookup.recordUse(key);
        }

        verify(repo, times(1)).updateLastUsedAt(eq(key.id()), any());
    }
}
