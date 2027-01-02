-- 修复历史由 AiWorkflowOrchestrator 误写入中文状态名的 work_item_event(field='state_id') 记录，
-- 同时将新建项目/全局/执行节点的默认并发上限调整为合理并行值（不覆盖已存在的显式配置行）。

UPDATE work_item_event e
   SET old_value = ws.id::text
  FROM work_item wi,
       workflow_state ws
 WHERE e.item_id = wi.id
   AND ws.project_id = wi.project_id
   AND e.field = 'state_id'
   AND e.old_value IS NOT NULL
   AND e.old_value !~ '^[0-9]+$'
   AND ws.name = e.old_value;

UPDATE work_item_event e
   SET new_value = ws.id::text
  FROM work_item wi,
       workflow_state ws
 WHERE e.item_id = wi.id
   AND ws.project_id = wi.project_id
   AND e.field = 'state_id'
   AND e.new_value IS NOT NULL
   AND e.new_value !~ '^[0-9]+$'
   AND ws.name = e.new_value;

ALTER TABLE ai_global_config
    ALTER COLUMN max_concurrency SET DEFAULT 3;

ALTER TABLE ai_project_config
    ALTER COLUMN max_concurrency SET DEFAULT 3;

ALTER TABLE ai_executor_node
    ALTER COLUMN max_concurrency SET DEFAULT 2;
