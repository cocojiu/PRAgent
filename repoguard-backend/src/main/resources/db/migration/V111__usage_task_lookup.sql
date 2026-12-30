-- Keep the monthly budget index. Task-first access also covers personal installations.
ALTER TABLE llm_usage_call
    ADD INDEX idx_llm_usage_task_month (task_id, tenant_id, usage_month, status),
    ALGORITHM=INPLACE, LOCK=NONE;
