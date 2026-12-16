-- Historical generation quotes still reference these model revisions.
update studio_model_revision
set status = 'DELETED', version = version + 1
where image_local_edit and status <> 'DELETED';

alter table studio_model_revision add constraint studio_specialty_edit_models_retired
    check (not image_local_edit or status = 'DELETED');
