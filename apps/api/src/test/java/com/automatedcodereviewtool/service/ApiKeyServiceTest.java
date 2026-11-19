package com.automatedcodereviewtool.service;

import com.automatedcodereviewtool.entity.ApiKey;
import com.automatedcodereviewtool.entity.User;
import com.automatedcodereviewtool.repository.ApiKeyRepository;
import com.automatedcodereviewtool.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** SEC-15: 64-bit lookup prefix, legacy 32-bit keys, and uniform-cost rejection. */
class ApiKeyServiceTest {

    private ApiKeyRepository apiKeyRepository;
    private PasswordEncoder passwordEncoder;
    private ApiKeyService service;
    private final User owner = User.builder().id(UUID.randomUUID()).githubUsername("alice").build();

    @BeforeEach
    void setUp() {
        apiKeyRepository = mock(ApiKeyRepository.class);
        UserRepository userRepository = mock(UserRepository.class);
        when(userRepository.findById(owner.getId())).thenReturn(Optional.of(owner));
        when(apiKeyRepository.save(any(ApiKey.class))).thenAnswer(inv -> inv.getArgument(0));
        when(apiKeyRepository.findByPrefix(anyString())).thenReturn(Optional.empty());
        passwordEncoder = spy(new BCryptPasswordEncoder(4));
        service = new ApiKeyService(apiKeyRepository, userRepository, passwordEncoder);
    }

    @Test
    void newKeysStoreA64BitLookupPrefixAndVerify() {
        ApiKeyService.CreatedApiKey created = service.createKey(owner, "vscode");

        String plaintext = created.plaintext();
        assertThat(plaintext).matches("cl_live_[0-9a-f]{32}");
        assertThat(created.apiKey().getPrefix()).isEqualTo(plaintext.substring(0, 24));

        when(apiKeyRepository.findByPrefix(created.apiKey().getPrefix())).thenReturn(Optional.of(created.apiKey()));
        ApiKey found = service.findByPresentedKey(plaintext);
        assertThat(found).isSameAs(created.apiKey());
        assertThat(service.verify(found, plaintext)).isTrue();
    }

    @Test
    void prefixCollisionIsRetriedWithAFreshKey() {
        when(apiKeyRepository.existsByPrefix(anyString())).thenReturn(true, false);

        ApiKeyService.CreatedApiKey created = service.createKey(owner, "ci");

        verify(apiKeyRepository, times(2)).existsByPrefix(anyString());
        assertThat(created.plaintext()).startsWith(created.apiKey().getPrefix());
    }

    @Test
    void keysCreatedBeforeV25AreFoundByTheirLegacyPrefix() {
        String plaintext = "cl_live_" + "1234abcd" + "f".repeat(24);
        ApiKey legacy = ApiKey.builder().user(owner).label("old").prefix("cl_live_1234abcd")
                .keyHash(passwordEncoder.encode(plaintext)).revoked(false).build();
        when(apiKeyRepository.findByPrefix("cl_live_1234abcd")).thenReturn(Optional.of(legacy));

        ApiKey found = service.findByPresentedKey(plaintext);

        assertThat(found).isSameAs(legacy);
        assertThat(service.verify(found, plaintext)).isTrue();
        verify(apiKeyRepository).findByPrefix("cl_live_1234abcdffffffff");
    }

    @Test
    void unknownRevokedAndWrongKeysAllCostOneBcryptComparison() {
        String plaintext = "cl_live_" + "a".repeat(32);
        ApiKey revoked = ApiKey.builder().user(owner).label("r").prefix(plaintext.substring(0, 24))
                .keyHash(passwordEncoder.encode(plaintext)).revoked(true).build();
        ApiKey active = ApiKey.builder().user(owner).label("a").prefix(plaintext.substring(0, 24))
                .keyHash(passwordEncoder.encode("cl_live_" + "b".repeat(32))).revoked(false).build();
        clearInvocations(passwordEncoder);

        assertThat(service.verify(null, plaintext)).isFalse();
        assertThat(service.verify(revoked, plaintext)).isFalse();
        assertThat(service.verify(active, plaintext)).isFalse();
        assertThat(service.verify(null, null)).isFalse();

        verify(passwordEncoder, times(4)).matches(any(), anyString());
        verify(passwordEncoder, times(3)).matches(eq(plaintext), anyString());
    }

    @Test
    void nonKeysAreNeverLookedUp() {
        assertThat(service.findByPresentedKey("cl_live_abc")).isNull();
        assertThat(service.findByPresentedKey("ghp_" + "a".repeat(36))).isNull();
        assertThat(service.findByPresentedKey(null)).isNull();
        verify(apiKeyRepository, times(0)).findByPrefix(anyString());
    }
}
