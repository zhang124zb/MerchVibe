alter table studio_model_revision
    drop constraint studio_model_revision_status_check,
    add constraint studio_model_revision_status_check
        check (status in ('DRAFT', 'PUBLISHED', 'SUSPENDED', 'DELETED'));
