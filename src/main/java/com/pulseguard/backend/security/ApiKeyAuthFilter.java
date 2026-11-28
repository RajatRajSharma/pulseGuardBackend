package com.pulseguard.backend.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class ApiKeyAuthFilter extends OncePerRequestFilter {

    private static final String BEARER_PREFIX = "Bearer ";
    private static final Pattern KEY_FORMAT = Pattern.compile("^pg_live_([0-9a-f]{12})_[0-9a-f]{64}$");
    private static final byte[] DUMMY_HASH = ApiKeyHasher.hash("pg_live_no_such_key");

    private final ApiKeyLookup apiKeyLookup;

    public ApiKeyAuthFilter(ApiKeyLookup apiKeyLookup) {
        this.apiKeyLookup = apiKeyLookup;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.startsWith(BEARER_PREFIX)) {          // 1. parse the header
            authenticate(header.substring(BEARER_PREFIX.length()).trim());
        }
        chain.doFilter(request, response);   // no login set = Spring Security answers 401 for protected URLs
    }

    private void authenticate(String rawKey) {
        Matcher matcher = KEY_FORMAT.matcher(rawKey);                      // wrong shape? stop before any DB call
        if (!matcher.matches()) {
            return;
        }

        Optional<ApiKeyLookup.CachedKey> found = apiKeyLookup.find(matcher.group(1));   // 2. prefix lookup (cache first, then DB)

        // 3. hash compare. Always compare, even if the prefix is unknown, so "no such key"
        //    and "wrong secret" take the same time. A cache hit or miss only changes how fast we
        //    FETCH the row; the compare below runs the same way on every path.
        byte[] expectedHash = found.map(ApiKeyLookup.CachedKey::keyHash).orElse(DUMMY_HASH);
        boolean hashMatches = ApiKeyHasher.matches(rawKey, expectedHash);

        if (found.isEmpty() || !hashMatches || !found.get().active()) {
            return;
        }

        ApiKeyLookup.CachedKey apiKey = found.get();
        apiKeyLookup.recordUse(apiKey);

        // 4. AuthContext = "who is calling": the tenant that owns this key
        AuthContext context = new AuthContext(apiKey.tenantId(), apiKey.id(), apiKey.ratePerMinute());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                context, null, List.of(new SimpleGrantedAuthority("ROLE_API_CLIENT"))));
    }
}
