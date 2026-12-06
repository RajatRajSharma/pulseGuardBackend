package com.pulseguard.backend.service;

import com.pulseguard.backend.entity.Endpoint;
import com.pulseguard.backend.entity.EndpointState;
import com.pulseguard.backend.repository.EndpointRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EndpointMatcherTest {

    private final UUID tenant = UUID.randomUUID();
    private EndpointRepository repo;
    private EndpointMatcher matcher;

    @BeforeEach
    void setUp() {
        repo = mock(EndpointRepository.class);
        matcher = new EndpointMatcher(repo);
    }

    private Endpoint endpoint(String... eventTypes) {
        Endpoint e = new Endpoint();
        e.setId(UUID.randomUUID());
        e.setTenantId(tenant);
        e.setEventTypes(List.of(eventTypes));
        return e;
    }

    @Test
    void returnsOnlyEndpointsSubscribedToTheEventType() {
        Endpoint payments = endpoint("payment.succeeded", "payment.failed");
        Endpoint refunds = endpoint("refund.created");
        when(repo.findAllByTenantIdAndStateIn(tenant, EndpointState.ACCEPTING_EVENTS)).thenReturn(List.of(payments, refunds));

        assertThat(matcher.matching(tenant, "payment.succeeded")).containsExactly(payments.getId());
        assertThat(matcher.matching(tenant, "refund.created")).containsExactly(refunds.getId());
        assertThat(matcher.matching(tenant, "unknown.type")).isEmpty();
    }

    @Test
    void anEndpointPausedByTheBreakerStillGetsNewEventsButADisabledOneDoesNot() {
        // If paused endpoints were left out here, every event during an outage would be dropped at ingest.
        assertThat(EndpointState.ACCEPTING_EVENTS).containsExactly(EndpointState.ACTIVE, EndpointState.PAUSED_BY_BREAKER);
        assertThat(EndpointState.ACCEPTING_EVENTS).doesNotContain(EndpointState.DISABLED);
    }

    @Test
    void matchingIsExactNotAPrefix() {
        when(repo.findAllByTenantIdAndStateIn(tenant, EndpointState.ACCEPTING_EVENTS)).thenReturn(List.of(endpoint("payment")));

        assertThat(matcher.matching(tenant, "payment.succeeded")).isEmpty();
    }

    @Test
    void theDatabaseIsReadOncePerTenantNotOncePerEvent() {
        when(repo.findAllByTenantIdAndStateIn(tenant, EndpointState.ACCEPTING_EVENTS)).thenReturn(List.of(endpoint("a")));

        matcher.matching(tenant, "a");
        matcher.matching(tenant, "a");
        matcher.matching(tenant, "b");

        verify(repo, times(1)).findAllByTenantIdAndStateIn(tenant, EndpointState.ACCEPTING_EVENTS);
    }

    @Test
    void anEmptyAnswerIsCachedToo() {
        when(repo.findAllByTenantIdAndStateIn(tenant, EndpointState.ACCEPTING_EVENTS)).thenReturn(List.of());

        matcher.matching(tenant, "a");
        matcher.matching(tenant, "a");

        verify(repo, times(1)).findAllByTenantIdAndStateIn(tenant, EndpointState.ACCEPTING_EVENTS);
    }

    @Test
    void invalidateMakesTheNextCallReadTheDatabaseAgain() {
        Endpoint created = endpoint("a");
        when(repo.findAllByTenantIdAndStateIn(tenant, EndpointState.ACCEPTING_EVENTS)).thenReturn(List.of(), List.of(created));
        assertThat(matcher.matching(tenant, "a")).isEmpty();

        matcher.invalidate(tenant);

        assertThat(matcher.matching(tenant, "a")).containsExactly(created.getId());
    }

    @Test
    void tenantsAreCachedSeparately() {
        UUID other = UUID.randomUUID();
        Endpoint mine = endpoint("a");
        when(repo.findAllByTenantIdAndStateIn(tenant, EndpointState.ACCEPTING_EVENTS)).thenReturn(List.of(mine));
        when(repo.findAllByTenantIdAndStateIn(other, EndpointState.ACCEPTING_EVENTS)).thenReturn(List.of());

        assertThat(matcher.matching(tenant, "a")).containsExactly(mine.getId());
        assertThat(matcher.matching(other, "a")).isEmpty();
    }
}
