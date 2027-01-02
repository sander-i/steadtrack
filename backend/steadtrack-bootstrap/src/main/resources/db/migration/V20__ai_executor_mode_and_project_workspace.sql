-- STEADTRACK-38：全局执行器模式配置 + 项目工作区（代码仓库 / GitLab / 默认分支 / 预览模板）。

ALTER TABLE ai_global_config
    ADD COLUMN executor_mode varchar(32);

ALTER TABLE ai_global_config
    ADD CONSTRAINT ck_ai_global_executor_mode
        CHECK (executor_mode IS NULL OR executor_mode IN ('REMOTE_AGENT', 'LOCAL_MOCK'));

COMMENT ON COLUMN ai_global_config.executor_mode IS
    '全局执行器模式覆盖：REMOTE_AGENT / LOCAL_MOCK；NULL 表示回退到服务端环境变量默认值';

CREATE TABLE project_workspace (
    id bigserial PRIMARY KEY,
    project_id bigint NOT NULL UNIQUE REFERENCES project (id) ON DELETE CASCADE,
    name varchar(200) NOT NULL DEFAULT '',
    workspace_path varchar(500) NOT NULL DEFAULT '',
    repository_url varchar(500) NOT NULL DEFAULT '',
    gitlab_project_id varchar(500) NOT NULL DEFAULT '',
    default_branch varchar(200) NOT NULL DEFAULT '',
    preview_url_template varchar(500) NOT NULL DEFAULT '',
    version bigint NOT NULL DEFAULT 0,
    updated_by bigint REFERENCES app_user (id),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

COMMENT ON TABLE project_workspace IS '项目工作区配置：代码工作目录、GitLab 仓库映射、默认分支与预览地址模板';
COMMENT ON COLUMN project_workspace.project_id IS '所属项目，一对一（ON DELETE CASCADE）';
COMMENT ON COLUMN project_workspace.name IS '工作区名称，未配置时回退为项目名称';
COMMENT ON COLUMN project_workspace.workspace_path IS '执行器工作目录绝对/相对路径';
COMMENT ON COLUMN project_workspace.repository_url IS 'Git 仓库地址（http://、https:// 或 git@ 开头）';
COMMENT ON COLUMN project_workspace.gitlab_project_id IS 'GitLab 项目数字 ID（executor as_int 需要纯数字）';
COMMENT ON COLUMN project_workspace.default_branch IS '默认基础分支，未配置时回退为 main';
COMMENT ON COLUMN project_workspace.preview_url_template IS '预览地址模板，支持 {projectKey}/{itemKey} 占位符';
COMMENT ON COLUMN project_workspace.version IS '乐观锁版本号';
COMMENT ON COLUMN project_workspace.updated_by IS '最后更新人';

CREATE INDEX idx_project_workspace_updated_by ON project_workspace (updated_by);
