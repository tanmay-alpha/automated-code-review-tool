-- ============================================
-- V25: 64-bit API key lookup prefix
-- ============================================
-- New keys store "cl_live_" + the first 16 hex chars (64 bits) of the key as
-- their lookup prefix instead of 8 hex chars (32 bits), so prefix collisions
-- stay negligible at any realistic key count. Existing rows keep their
-- 16-character prefix and are still found by the legacy lookup, so no key
-- is invalidated.
ALTER TABLE api_keys
    ALTER COLUMN prefix SET DATA TYPE VARCHAR(24);
