CREATE TABLE IF NOT EXISTS instance_state (
 id TEXT PRIMARY KEY, fingerprint TEXT NOT NULL, generation TEXT NOT NULL,
 mode TEXT NOT NULL, state TEXT NOT NULL, last_seen BIGINT NOT NULL, service TEXT NOT NULL,
 engine TEXT NOT NULL, size_bytes BIGINT NOT NULL, version TEXT NOT NULL, actions TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS blocked_cert (fingerprint TEXT PRIMARY KEY, revoked BIGINT NOT NULL);
CREATE TABLE IF NOT EXISTS management_job (
 id TEXT PRIMARY KEY, instance_id TEXT NOT NULL, generation TEXT NOT NULL, fingerprint TEXT NOT NULL,
 actor TEXT NOT NULL, action TEXT NOT NULL, status TEXT NOT NULL, created BIGINT NOT NULL,
 expires BIGINT NOT NULL, updated BIGINT NOT NULL, receipt TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS job_queue ON management_job(instance_id,status,created);
CREATE TABLE IF NOT EXISTS management_audit (
 event_id TEXT PRIMARY KEY, stamp BIGINT NOT NULL, actor TEXT NOT NULL,
 instance_id TEXT NOT NULL, event TEXT NOT NULL, job_id TEXT NOT NULL
);
