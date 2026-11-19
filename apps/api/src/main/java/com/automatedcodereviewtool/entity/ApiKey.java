package com.automatedcodereviewtool.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.ToString;
import org.hibernate.annotations.CreationTimestamp;

import java.time.Instant;
import java.util.UUID;

/**
 * API key issued to a user for the VS Code extension
 * (or any other programmatic client).
 *
 * <p>We never store the full key in plaintext. Only the
 * <em>prefix</em> ({@code cl_live_} + first 16 hex chars; keys created
 * before V25 have 8) is kept in cleartext for fast O(1) lookup; the
 * remainder is bcrypt-hashed and verified on each request via
 * {@link com.automatedcodereviewtool.security.ApiKeyAuthFilter}.</p>
 */
@Entity
@Table(name = "api_keys")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ApiKey {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ToString.Exclude
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "label", nullable = false, length = 60)
    private String label;

    /** {@code cl_live_} + 16 hex chars (24 characters); 8 hex chars for keys created before V25. */
    @Column(name = "prefix", nullable = false, length = 24, unique = true)
    private String prefix;

    /** bcrypt hash of the full key. Never part of toString(). */
    @ToString.Exclude
    @Column(name = "key_hash", nullable = false, length = 80)
    private String keyHash;

    @CreationTimestamp
    @Column(name = "created_at", updatable = false)
    private Instant createdAt;

    @Column(name = "last_used_at")
    private Instant lastUsedAt;

    @Column(name = "revoked", nullable = false)
    private boolean revoked;
}
