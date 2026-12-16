create table studio_commerce_skill_pricing (
    singleton boolean primary key check (singleton),
    published_revision integer not null default 0 check (published_revision >= 0),
    published_prices jsonb,
    draft_revision integer,
    draft_prices jsonb,
    check ((published_revision = 0) = (published_prices is null)),
    check ((draft_revision is null) = (draft_prices is null)),
    check (draft_revision > published_revision),
    check (jsonb_typeof(published_prices) = 'object'),
    check (jsonb_typeof(draft_prices) = 'object')
);

insert into studio_commerce_skill_pricing (singleton) values (true);
