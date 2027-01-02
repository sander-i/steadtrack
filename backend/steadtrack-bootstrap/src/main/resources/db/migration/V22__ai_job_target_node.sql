-- STEADTRACK-42：ai_job 支持指定 Agent 执行器节点定向派发与领取。

ALTER TABLE ai_job
    ADD COLUMN target_node_name varchar(64);

COMMENT ON COLUMN ai_job.target_node_name IS '指定执行器节点名称；为空时保持所有在线节点竞争领取';

CREATE INDEX idx_ai_job_queued_target_node
    ON ai_job (target_node_name, created_at, id)
    WHERE status = 'QUEUED';
