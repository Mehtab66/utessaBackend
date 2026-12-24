-- Every background job: when it runs next, which server runs it now, and how the last runs went.
CREATE TABLE scheduled_jobs (
    job_key          VARCHAR(60) PRIMARY KEY,
    next_run_at      TIMESTAMPTZ NOT NULL,
    -- The server that runs it renews locked_until; when that server dies the lock runs out by itself
    lock_token       UUID,
    locked_until     TIMESTAMPTZ,
    running_since    TIMESTAMPTZ,
    -- Somebody pressed "Run now"
    requested_by_name VARCHAR(255),
    paused_at        TIMESTAMPTZ,
    paused_by_name   VARCHAR(255),
    last_started_at  TIMESTAMPTZ,
    last_finished_at TIMESTAMPTZ,
    last_status      VARCHAR(12),
    last_items       INT NOT NULL DEFAULT 0,
    last_problems    INT NOT NULL DEFAULT 0,
    last_practices   INT NOT NULL DEFAULT 0,
    last_error       VARCHAR(500),
    last_ok_at       TIMESTAMPTZ,
    -- Failures in a row
    failures         INT NOT NULL DEFAULT 0,
    first_failed_at  TIMESTAMPTZ,
    -- Platform admins were emailed and have not been told that it works again
    alerted_at       TIMESTAMPTZ
);

-- Never holds patient details: the error is only its type and the place in the code.
CREATE TABLE scheduled_job_runs (
    id                BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    job_key           VARCHAR(60) NOT NULL,
    started_at        TIMESTAMPTZ NOT NULL,
    finished_at       TIMESTAMPTZ NOT NULL,
    -- OK, PROBLEMS (some items failed), FAILED, INTERRUPTED (the server stopped)
    status            VARCHAR(12) NOT NULL,
    items             INT NOT NULL DEFAULT 0,
    problems          INT NOT NULL DEFAULT 0,
    error             VARCHAR(500),
    requested_by_name VARCHAR(255)
);
CREATE INDEX idx_scheduled_job_runs_job ON scheduled_job_runs (job_key, started_at DESC);
CREATE INDEX idx_scheduled_job_runs_started ON scheduled_job_runs (started_at);
