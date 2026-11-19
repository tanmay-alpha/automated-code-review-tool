-- H2 mirror of db/migration/V25: 64-bit API key lookup prefix.
ALTER TABLE api_keys
    ALTER COLUMN prefix SET DATA TYPE VARCHAR(24);
