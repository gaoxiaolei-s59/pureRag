-- MySQL 8。部署新版 rag-bootstrap 前在业务库执行。已有节点默认沿用工具的只读声明。
SET @confirm_column_exists = (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 't_intent_node' AND column_name = 'require_confirm'
);
SET @confirm_ddl = IF(@confirm_column_exists = 0,
    'ALTER TABLE t_intent_node ADD COLUMN require_confirm TINYINT NOT NULL DEFAULT 0 COMMENT ''执行前强制用户确认，1 开启，0 使用工具只读声明''',
    'SELECT 1');
PREPARE confirm_statement FROM @confirm_ddl;
EXECUTE confirm_statement;
DEALLOCATE PREPARE confirm_statement;

-- 验证
SHOW COLUMNS FROM t_intent_node LIKE 'require_confirm';
-- 回滚（仅在旧版本应用恢复后按需执行，会删除此开关的设置）
-- ALTER TABLE t_intent_node DROP COLUMN require_confirm;
