package com.automatedcodereviewtool.service;

import com.automatedcodereviewtool.entity.ApiKey;
import com.automatedcodereviewtool.entity.User;
import com.automatedcodereviewtool.exception.InvalidRequestException;
import com.automatedcodereviewtool.repository.ApiKeyRepository;
import com.automatedcodereviewtool.repository.UserRepository;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * Mints, lists, and revokes API keys.
 *
 * <p>Format: {@code cl_live_} + 32 lowercase hex chars (128 bits of
 * entropy). The prefix {@code cl_live_} + first 16 hex chars (64 bits) is
 * stored in plaintext for lookup in
 * {@link com.automatedcodereviewtool.security.ApiKeyAuthFilter}; the full
 * key is bcrypt-hashed and never returned after creation. Keys created
 * before V25 have an 8-hex-char prefix and are still found by
 * {@link #findByPresentedKey}.</p>
 *
 * <p>Lookup does not leak whether a prefix exists: {@link #verify} runs one
 * bcrypt comparison whether or not a key was found, so unknown, revoked and
 * wrong keys take the same time to reject.</p>
 */
@Service
public class ApiKeyService {

    public static final String KEY_PREFIX_LITERAL = "cl_live_";
    private static final int HEX_BYTES = 16;              // 32 hex chars after the literal
    private static final int PREFIX_HEX_CHARS = 16;       // 64-bit lookup prefix
    private static final int LEGACY_PREFIX_HEX_CHARS = 8; // keys created before V25
    private static final int MAX_PREFIX_ATTEMPTS = 3;

    private final ApiKeyRepository apiKeyRepository;
    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final SecureRandom secureRandom = new SecureRandom();
    /** Compared against when no usable key was found, so rejection costs one bcrypt either way. */
    private final String timingEqualizerHash;

    public ApiKeyService(ApiKeyRepository apiKeyRepository,
                         UserRepository userRepository,
                         PasswordEncoder passwordEncoder) {
        this.apiKeyRepository = apiKeyRepository;
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.timingEqualizerHash = passwordEncoder.encode(KEY_PREFIX_LITERAL + "0".repeat(HEX_BYTES * 2));
    }

    @Transactional
    public CreatedApiKey createKey(User caller, String label) {
        if (label == null || label.isBlank()) {
            throw new InvalidRequestException("label: is required");
        }
        User user = userRepository.findById(caller.getId())
                .orElseThrow(() -> new IllegalStateException("User " + caller.getId() + " not found"));

        String keyValue = null;
        String prefix = null;
        for (int attempt = 0; attempt < MAX_PREFIX_ATTEMPTS && prefix == null; attempt++) {
            byte[] raw = new byte[HEX_BYTES];
            secureRandom.nextBytes(raw);
            String candidate = KEY_PREFIX_LITERAL + HexFormat.of().formatHex(raw);
            String candidatePrefix = lookupPrefix(candidate, PREFIX_HEX_CHARS);
            if (!apiKeyRepository.existsByPrefix(candidatePrefix)) {
                keyValue = candidate;
                prefix = candidatePrefix;
            }
        }
        if (prefix == null) {
            throw new IllegalStateException("Could not mint an API key with a unique prefix");
        }

        ApiKey apiKey = ApiKey.builder()
                .user(user)
                .label(label)
                .prefix(prefix)
                .keyHash(passwordEncoder.encode(keyValue))
                .revoked(false)
                .build();
        ApiKey saved = apiKeyRepository.save(apiKey);
        return new CreatedApiKey(saved, keyValue);
    }

    /** Active (non-revoked) keys, newest first. */
    @Transactional(readOnly = true)
    public List<ApiKey> listKeys(User caller) {
        return apiKeyRepository.findAllByUserIdAndRevokedFalseOrderByCreatedAtDesc(caller.getId());
    }

    @Transactional
    public void revokeKey(User caller, UUID keyId) {
        ApiKey key = apiKeyRepository.findById(keyId)
                .orElseThrow(() -> new jakarta.persistence.EntityNotFoundException("Key " + keyId + " not found"));
        if (!key.getUser().getId().equals(caller.getId())) {
            throw new jakarta.persistence.EntityNotFoundException("Key " + keyId + " not found");
        }
        key.setRevoked(true);
        apiKeyRepository.save(key);
    }

    /**
     * The stored key the presented plaintext key claims to be, by its 64-bit
     * prefix or, for keys created before V25, its 32-bit prefix;
     * {@code null} when none matches. The match still has to pass
     * {@link #verify}.
     */
    public ApiKey findByPresentedKey(String presented) {
        if (presented == null || !presented.startsWith(KEY_PREFIX_LITERAL)) {
            return null;
        }
        if (presented.length() >= KEY_PREFIX_LITERAL.length() + PREFIX_HEX_CHARS) {
            ApiKey current = apiKeyRepository.findByPrefix(lookupPrefix(presented, PREFIX_HEX_CHARS)).orElse(null);
            if (current != null) {
                return current;
            }
        }
        if (presented.length() >= KEY_PREFIX_LITERAL.length() + LEGACY_PREFIX_HEX_CHARS) {
            return apiKeyRepository.findByPrefix(lookupPrefix(presented, LEGACY_PREFIX_HEX_CHARS)).orElse(null);
        }
        return null;
    }

    private static String lookupPrefix(String key, int hexChars) {
        return key.substring(0, KEY_PREFIX_LITERAL.length() + hexChars);
    }

    /**
     * True only when the key exists, is not revoked, starts with its stored
     * prefix, and the bcrypt hash matches. Always performs exactly one
     * bcrypt comparison, so the response time does not reveal which of
     * those checks failed.
     */
    public boolean verify(ApiKey key, String candidate) {
        boolean usable = key != null && !key.isRevoked()
                && candidate != null && candidate.startsWith(key.getPrefix());
        boolean hashMatches = passwordEncoder.matches(
                candidate == null ? "" : candidate,
                usable ? key.getKeyHash() : timingEqualizerHash);
        return usable && hashMatches;
    }

    /** Stamp the key as used-now. Called after a successful request. */
    public void markUsed(ApiKey key) {
        key.setLastUsedAt(Instant.now());
        apiKeyRepository.save(key);
    }

    public record CreatedApiKey(ApiKey apiKey, String plaintext) {
    }
}