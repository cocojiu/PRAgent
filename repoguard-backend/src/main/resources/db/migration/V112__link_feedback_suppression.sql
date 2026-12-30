-- Existing and manually created proposals have no attributable source.
alter table review_repository_suppression
    add column source_finding_id bigint null,
    add index idx_suppression_feedback (tenant_id, source_finding_id, status),
    algorithm=inplace, lock=none;
