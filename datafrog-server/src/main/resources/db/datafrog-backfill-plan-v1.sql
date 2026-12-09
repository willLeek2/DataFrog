-- 批量回灌计划。可重复执行。部署时在进程启动前执行；启动时表不存在即失败。

CREATE TABLE IF NOT EXISTS datafrog_backfill_plan (
    plan_id                 TEXT PRIMARY KEY,
    user_id                 TEXT NOT NULL,
    data_type               TEXT NOT NULL,
    asset                   TEXT NOT NULL,
    date_start              TEXT NOT NULL,
    date_end                TEXT NOT NULL,
    channel                 TEXT NOT NULL,
    max_concurrency         INTEGER NOT NULL,
    submit_interval_ms      INTEGER NOT NULL,
    max_transient_retries   INTEGER NOT NULL,
    status                  TEXT NOT NULL,
    truncation_warning      BOOLEAN NOT NULL DEFAULT FALSE,
    success_days            INTEGER NOT NULL DEFAULT 0,
    failed_days             INTEGER NOT NULL DEFAULT 0,
    empty_days              INTEGER NOT NULL DEFAULT 0,
    written_rows            BIGINT NOT NULL DEFAULT 0,
    transient_failures      INTEGER NOT NULL DEFAULT 0,
    hard_limit_failures     INTEGER NOT NULL DEFAULT 0,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT now()
);
