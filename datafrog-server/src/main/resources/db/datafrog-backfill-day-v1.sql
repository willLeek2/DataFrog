-- 回灌计划按日一行。暂态失败在重试用完之前不是终态。可重复执行。

CREATE TABLE IF NOT EXISTS datafrog_backfill_day (
    plan_id      TEXT NOT NULL,
    trade_date   TEXT NOT NULL,
    status       TEXT NOT NULL,
    retry_count  INTEGER NOT NULL DEFAULT 0,
    failure_class TEXT,
    generation_task_id TEXT,
    fetched_rows BIGINT NOT NULL DEFAULT 0,
    message      TEXT,
    updated_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (plan_id, trade_date)
);
