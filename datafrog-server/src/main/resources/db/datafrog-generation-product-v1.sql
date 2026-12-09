-- 生成任务批准前的分片路径表。可重复执行。部署时在进程启动前执行；启动时表不存在即失败。
-- 字节在配置 datafrog.generation.product-root 下，路径为 {task_id}/{shard_id}。不写入 spec_json。

CREATE TABLE IF NOT EXISTS datafrog_generation_product (
    task_id    TEXT NOT NULL,
    shard_id   TEXT NOT NULL,
    path       TEXT NOT NULL,
    validated  BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (task_id, shard_id)
);
