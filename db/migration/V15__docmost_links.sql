-- STEADTRACK-33：扩展 external_link 枚举约束，支持 Docmost 自动文档外链。
-- 仅放宽 CHECK 约束，不改列结构；已有数据均满足旧约束。
ALTER TABLE external_link DROP CONSTRAINT ck_external_link_system;
ALTER TABLE external_link ADD CONSTRAINT ck_external_link_system
    CHECK (system IN ('git', 'github', 'gitlab', 'ci', 'im', 'other', 'docmost'));

ALTER TABLE external_link DROP CONSTRAINT ck_external_link_type;
ALTER TABLE external_link ADD CONSTRAINT ck_external_link_type
    CHECK (link_type IN ('commit', 'branch', 'pull_request', 'merge_request',
                         'pipeline', 'issue', 'message', 'other', 'document'));
