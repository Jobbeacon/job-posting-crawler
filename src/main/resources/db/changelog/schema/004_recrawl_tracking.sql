-- What a recrawl compares against: the posting's own content fingerprint, and how many times in a row it could not
-- be found, before JOB_REMOVED is reported (so one transient site error does not look like a removal).
ALTER TABLE crawled_url ADD COLUMN IF NOT EXISTS content_hash VARCHAR(64);
ALTER TABLE crawled_url ADD COLUMN IF NOT EXISTS consecutive_miss_count INTEGER NOT NULL DEFAULT 0;
