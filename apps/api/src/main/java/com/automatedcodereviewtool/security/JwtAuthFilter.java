package com.automatedcodereviewtool.security;

import com.automatedcodereviewtool.config.AppConfig;
import com.automatedcodereviewtool.entity.User;
import com.automatedcodereviewtool.repository.UserRepository;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Authenticates dashboard requests from the {@code accessToken} cookie
 * (see {@link AuthCookies} for its wire name) or an
 * {@code Authorization: Bearer <jwt>} header. Only access tokens that are not
 * blacklisted (logged out), whose user still exists and whose {@code ver}
 * claim matches the user's token version (not revoked by "sign out
 * everywhere") are accepted; anything else leaves the request anonymous. If the blacklist
 * cannot be checked (Redis down) the request gets 503, except a read of
 * {@code GET /api/diagnostics}: that endpoint is how an operator sees that
 * Redis is down, it changes nothing and exposes only dependency status and
 * the caller's own queue counts, so it is served on the remaining checks
 * (signature, expiry, user exists, token version).
 */
@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthFilter.class);

    private final JwtService jwtService;
    private final JwtBlacklistService jwtBlacklistService;
    private final UserRepository userRepository;
    private final AuthCookies authCookies;

    public JwtAuthFilter(JwtService jwtService,
                         JwtBlacklistService jwtBlacklistService,
                         UserRepository userRepository,
                         AppConfig appConfig) {
        this.jwtService = jwtService;
        this.jwtBlacklistService = jwtBlacklistService;
        this.userRepository = userRepository;
        this.authCookies = appConfig == null ? null : new AuthCookies(appConfig);
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain chain)
            throws ServletException, IOException {

        String token = authCookies.read(request, AuthCookies.ACCESS_TOKEN);
        if (token == null) {
            String bearerToken = request.getHeader("Authorization");
            if (bearerToken != null && bearerToken.startsWith("Bearer ")) {
                token = bearerToken.substring(7);
            }
        }
        if (token != null && SecurityContextHolder.getContext().getAuthentication() == null) {
            try {
                Claims claims = jwtService.validateToken(token);
                // Only accept access tokens here; refresh tokens are for /api/auth/refresh.
                if (!JwtService.TYPE_ACCESS.equals(claims.get(JwtService.CLAIM_TYPE))) {
                    chain.doFilter(request, response);
                    return;
                }

                // A token we cannot check against the logout blacklist is not
                // trusted (see JwtBlacklistService for the Redis-outage policy).
                String jti = claims.get(JwtService.CLAIM_JTI, String.class);
                boolean revoked;
                try {
                    revoked = jwtBlacklistService.isBlacklisted(jti);
                } catch (DataAccessException redisDown) {
                    if (!isDiagnosticsRead(request)) {
                        log.warn("Token revocation check unavailable: {}", redisDown.getMessage());
                        writeServiceUnavailable(response);
                        return;
                    }
                    log.warn("Token revocation check unavailable; serving diagnostics without it: {}",
                            redisDown.getMessage());
                    revoked = false;
                }
                if (revoked) {
                    SecurityContextHolder.clearContext();
                    chain.doFilter(request, response);
                    return;
                }

                UUID userId = UUID.fromString(claims.getSubject());

                // Look up the full User entity so controllers using
                // @AuthenticationPrincipal User receive a fully-loaded
                // entity, not a raw UUID (the same shape ApiKeyAuthFilter
                // uses). If the user vanished (account deleted, DB reset),
                // fall through as anonymous — SecurityConfig will reject.
                User user = userRepository.findById(userId).orElse(null);
                if (user == null || !JwtService.isCurrentVersion(claims, user.getTokenVersion())) {
                    SecurityContextHolder.clearContext();
                } else {
                    // Pass the JPA User as principal so controllers can use
                    // @AuthenticationPrincipal User directly. Use the
                    // github username for the UserDetails carried in
                    // setDetails() — defensive wrapper for any controller
                    // that opts into @AuthenticationPrincipal UserDetails.
                    UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                            user, null, List.of(new SimpleGrantedAuthority("ROLE_USER")));
                    auth.setDetails(buildDetails(user));
                    SecurityContextHolder.getContext().setAuthentication(auth);
                }
            } catch (JwtException | IllegalArgumentException ex) {
                // Invalid token: leave context anonymous; SecurityFilterChain will reject.
                SecurityContextHolder.clearContext();
            }
        }

        chain.doFilter(request, response);
    }

    static final String DIAGNOSTICS_PATH = "/api/diagnostics";

    private static boolean isDiagnosticsRead(HttpServletRequest request) {
        return "GET".equals(request.getMethod()) && DIAGNOSTICS_PATH.equals(request.getRequestURI());
    }

    /** Same JSON shape as {@code GlobalExceptionHandler}. */
    private static void writeServiceUnavailable(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"AUTH_UNAVAILABLE\","
                + "\"message\":\"Session store unavailable; try again shortly\","
                + "\"status\":503,\"timestamp\":\"" + Instant.now() + "\"}");
    }

    /** Wrap the User in a UserDetails so controllers can do
     *  {@code @AuthenticationPrincipal UserDetails caller}.getUsername()
     *  to check ownership against {@link User#getGithubUsername()}. */
    private static org.springframework.security.core.userdetails.UserDetails buildDetails(User u) {
        return org.springframework.security.core.userdetails.User
                .withUsername(u.getGithubUsername())
                .password("")
                .authorities("ROLE_USER")
                .build();
    }
}
