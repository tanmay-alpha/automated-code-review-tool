package com.automatedcodereviewtool.security;

import com.automatedcodereviewtool.config.JwtConfig;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.JwtBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.UUID;

/**
 * Issues and verifies HS256 JWT access + refresh tokens.
 *
 * <p>Token shape:</p>
 * <ul>
 *   <li>{@code sub} = {@code userId} (UUID, stringified)</li>
 *   <li>{@code iss} = {@value #ISSUER}, {@code aud} = {@value #AUDIENCE};
 *       both are required on verification, so a token signed with the same
 *       key for another purpose is not accepted as a session token</li>
 *   <li>{@code type} = {@code "access"} or {@code "refresh"}</li>
 *   <li>{@code username} = GitHub login (access tokens only)</li>
 *   <li>{@code jti} = unique token ID, used to blacklist access tokens on logout</li>
 *   <li>{@code sid} = login session ID (refresh tokens only); stays the same
 *       across rotations so each device keeps its own refresh session</li>
 *   <li>{@code ver} = the user's {@code token_version} when issued; a token
 *       whose {@code ver} differs from the current value was revoked by
 *       "sign out everywhere"</li>
 * </ul>
 *
 * <p>Throws {@link JwtException} on any parse/verify failure (bad signature,
 * expired, malformed). Callers should catch this and return 401.</p>
 */
@Service
@EnableConfigurationProperties(JwtConfig.class)
public class JwtService {

    public static final String ISSUER = "automated-code-review-tool";
    public static final String AUDIENCE = "automated-code-review-tool-api";
    public static final String CLAIM_TYPE = "type";
    public static final String CLAIM_USERNAME = "username";
    public static final String CLAIM_JTI = "jti";
    public static final String CLAIM_VERSION = "ver";
    public static final String CLAIM_SESSION = "sid";
    public static final String TYPE_ACCESS = "access";
    public static final String TYPE_REFRESH = "refresh";

    private final JwtConfig config;
    private final SecretKey signingKey;

    public JwtService(JwtConfig config) {
        if (config.getSecret() == null || config.getSecret().isBlank()) {
            throw new IllegalStateException("app.jwt.secret must be configured");
        }
        this.config = config;
        this.signingKey = buildKey(config.getSecret());
    }

    /**
     * The HS256 key must be >= 256 bits = 32 bytes. We accept the secret
     * either as raw UTF-8 bytes (>= 32 chars) or as base64-encoded raw bytes.
     */
    private static SecretKey buildKey(String secret) {
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(secret);
        } catch (IllegalArgumentException notBase64) {
            raw = secret.getBytes(StandardCharsets.UTF_8);
        }
        if (raw.length < 32) {
            throw new IllegalStateException(
                    "app.jwt.secret must decode to >= 32 bytes for HS256");
        }
        return io.jsonwebtoken.security.Keys.hmacShaKeyFor(raw);
    }

    public String generateAccessToken(UUID userId, String githubUsername, int tokenVersion) {
        Instant now = Instant.now();
        return baseClaims(userId, now, config.getAccessTokenExpiry())
                .claim(CLAIM_TYPE, TYPE_ACCESS)
                .claim(CLAIM_USERNAME, githubUsername)
                .claim(CLAIM_VERSION, tokenVersion)
                .signWith(signingKey)
                .compact();
    }

    /**
     * Refresh token for login session {@code sessionId}. Login mints a new
     * session ID; rotation passes the presented token's ID so the session
     * (one per device) survives the rotation.
     */
    public String generateRefreshToken(UUID userId, int tokenVersion, String sessionId) {
        Instant now = Instant.now();
        return baseClaims(userId, now, config.getRefreshTokenExpiry())
                .claim(CLAIM_TYPE, TYPE_REFRESH)
                .claim(CLAIM_SESSION, sessionId)
                .claim(CLAIM_VERSION, tokenVersion)
                .signWith(signingKey)
                .compact();
    }

    private static JwtBuilder baseClaims(UUID userId, Instant now, long lifetimeSeconds) {
        return Jwts.builder()
                .issuer(ISSUER)
                .audience().add(AUDIENCE).and()
                .subject(userId.toString())
                .claim(CLAIM_JTI, UUID.randomUUID().toString())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(lifetimeSeconds)));
    }

    /**
     * Verifies signature, expiry, issuer and audience and returns the claims body.
     *
     * @throws JwtException if the token is invalid, expired, malformed, or
     *                      was not issued by this service for this API.
     */
    public Claims validateToken(String token) {
        Jws<Claims> jws = Jwts.parser()
                .verifyWith(signingKey)
                .requireIssuer(ISSUER)
                .requireAudience(AUDIENCE)
                .build()
                .parseSignedClaims(token);
        return jws.getPayload();
    }

    /** The refresh token's login session ID, or {@code null} when absent or blank. */
    public static String sessionId(Claims claims) {
        String sid = claims.get(CLAIM_SESSION, String.class);
        return sid == null || sid.isBlank() ? null : sid;
    }

    /**
     * True when the token's {@code ver} claim equals the user's current
     * {@code tokenVersion}. Tokens issued before the claim existed carry no
     * {@code ver} and count as version 0.
     */
    public static boolean isCurrentVersion(Claims claims, int currentVersion) {
        Object ver = claims.get(CLAIM_VERSION);
        if (ver == null) {
            return currentVersion == 0;
        }
        return ver instanceof Number n && n.intValue() == currentVersion;
    }

    /**
     * Extract the JTI (JWT ID) claim from a token.
     *
     * @throws JwtException if the token is invalid or malformed
     */
    public String extractJTI(String token) {
        Claims claims = validateToken(token);
        return claims.get(CLAIM_JTI, String.class);
    }
}
