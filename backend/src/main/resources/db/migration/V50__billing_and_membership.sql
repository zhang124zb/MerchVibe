create table studio_billing_order (
    id uuid primary key,
    account_id uuid not null references studio_wallet(account_id) on delete cascade,
    request_key uuid not null,
    kind text not null check (kind in ('RECHARGE', 'ENTERPRISE_OPEN', 'ENTERPRISE_REFILL')),
    amount_fen integer not null check (amount_fen > 0),
    base_points numeric(18,2) not null check (base_points > 0),
    gift_points numeric(18,2) not null check (gift_points >= 0),
    status text not null default 'PENDING' check (status in ('PENDING', 'PAID', 'CANCELED')),
    created_at timestamptz not null default now(),
    expires_at timestamptz not null default (now() + interval '30 minutes'),
    paid_at timestamptz,
    payment_ref text unique,
    unique (account_id, request_key),
    check ((status = 'PAID') = (paid_at is not null and payment_ref is not null)),
    check (base_points * 10 = amount_fen),
    check (kind = 'RECHARGE' or gift_points = 0),
    check (kind <> 'ENTERPRISE_OPEN' or amount_fen = 500000)
);

create unique index studio_billing_one_open_order on studio_billing_order(account_id)
    where kind = 'ENTERPRISE_OPEN' and status = 'PENDING';

create table studio_billing_enterprise (
    opening_order_id uuid primary key references studio_billing_order(id) on delete cascade,
    account_id uuid not null references studio_wallet(account_id) on delete cascade,
    started_at timestamptz not null,
    ends_at timestamptz not null check (ends_at > started_at),
    generation_plan text not null check (generation_plan in ('PRO','FLAGSHIP')),
    old_balance_settled boolean not null
);
create index studio_billing_enterprise_account on studio_billing_enterprise(account_id, ends_at);

create function studio_billing_plan(owner_id uuid, base_plan text) returns text
    language sql stable security definer set search_path = pg_catalog, public as $$
    select coalesce((select generation_plan from studio_billing_enterprise
        where account_id=owner_id and ends_at>now() order by ends_at desc limit 1),base_plan)
$$;
revoke all on function studio_billing_plan(uuid,text) from public;

create table studio_billing_lot (
    id bigint generated always as identity primary key,
    account_id uuid not null references studio_wallet(account_id) on delete cascade,
    purchase_id uuid unique references studio_billing_order(id) on delete cascade,
    upgrade_id uuid references studio_billing_order(id),
    origin text not null check (origin in ('LEGACY', 'SIGNUP', 'GRANT', 'PURCHASE')),
    issued numeric not null check (issued > 0),
    available numeric not null check (available >= 0),
    reserved numeric not null default 0 check (reserved >= 0),
    credited_at timestamptz not null,
    expires_at timestamptz not null,
    check (available + reserved <= issued),
    check ((origin = 'PURCHASE') = (purchase_id is not null)),
    check (upgrade_id is null or reserved = 0)
);
create index studio_billing_lot_spend on studio_billing_lot(account_id,expires_at,id)
    where available > 0 and upgrade_id is null;

create table studio_billing_hold (
    usage_id uuid not null,
    usage_kind text not null check (usage_kind in ('TASK','PROMPT')),
    lot_id bigint not null references studio_billing_lot(id) on delete cascade,
    points numeric not null check (points > 0),
    primary key (usage_id, usage_kind, lot_id)
);

create table studio_billing_refund (
    id uuid primary key,
    opening_order_id uuid not null references studio_billing_order(id) on delete cascade,
    lot_id bigint not null unique references studio_billing_lot(id) on delete cascade,
    points numeric not null check (points > 0),
    amount_fen integer not null check (amount_fen >= 0),
    status text not null default 'PENDING' check (status in ('PENDING','REFUNDED')),
    created_at timestamptz not null default now(),
    refunded_at timestamptz,
    provider_ref text unique
);

create table studio_billing_event (
    id bigint generated always as identity primary key,
    account_id uuid not null references studio_wallet(account_id) on delete cascade,
    lot_id bigint references studio_billing_lot(id) on delete cascade,
    kind text not null check (kind in ('RECHARGE','EXPIRE','UPGRADE_LOCK','UPGRADE_RELEASE','REFUND')),
    points numeric not null check (points > 0),
    occurred_at timestamptz not null default clock_timestamp()
);
create index studio_billing_event_account on studio_billing_event(account_id, id desc);

alter table studio_generation_quote
    add column billing_list_points numeric,
    add column billing_discount_generation boolean not null default false,
    add column billing_discount_addons boolean not null default false;

create function studio_billing_year(moment timestamptz) returns timestamptz
    language sql immutable set search_path = pg_catalog, public as $$
    select ((moment at time zone 'Asia/Shanghai') + interval '1 year') at time zone 'Asia/Shanghai'
$$;

insert into studio_billing_lot (account_id,origin,issued,available,reserved,credited_at,expires_at)
select account_id,'LEGACY',credits,credits-held,held,now(),studio_billing_year(now())
from studio_wallet where credits>0;

insert into studio_billing_hold(usage_id,usage_kind,lot_id,points)
select t.id,'TASK',l.id,q.points from studio_billing_lot l
join studio_generation_task t on t.account_id=l.account_id and t.status in ('QUEUED','RUNNING')
join studio_generation_quote q on q.id=t.quote_id where l.origin='LEGACY' and q.points>0
union all
select p.id,'PROMPT',l.id,p.points from studio_billing_lot l
join studio_prompt_usage p on p.account_id=l.account_id and p.status='HELD'
where l.origin='LEGACY' and p.points>0;

create function studio_billing_seed_wallet() returns trigger
    language plpgsql security definer set search_path = pg_catalog,public as $$
declare start_time timestamptz := clock_timestamp();
begin
    if new.credits > 0 then
        insert into studio_billing_lot(account_id,origin,issued,available,reserved,credited_at,expires_at)
        select new.account_id,
            case when registration_source='EMAIL' then 'SIGNUP' else 'LEGACY' end,
            new.credits,new.credits-new.held,new.held,start_time,studio_billing_year(start_time)
        from studio_account where id=new.account_id;
    end if;
    return new;
end
$$;
create trigger studio_billing_seed_wallet after insert on studio_wallet
    for each row execute function studio_billing_seed_wallet();

-- Existing task and prompt settlement stay in the same wallet transaction.
create function studio_billing_apply_ledger() returns trigger
    language plpgsql security definer set search_path = pg_catalog,public as $$
declare
    held_id uuid := coalesce(new.task_id,new.prompt_usage_id);
    held_kind text := case when new.task_id is null then 'PROMPT' else 'TASK' end;
    left_points numeric := new.amount;
    allocated numeric;
    expired numeric := 0;
    cutoff timestamptz := clock_timestamp();
    item record;
begin
    if new.operation='GRANT' then
        insert into studio_billing_lot(account_id,origin,issued,available,credited_at,expires_at)
        values(new.account_id,'GRANT',new.amount,new.amount,cutoff,studio_billing_year(cutoff));
    elsif new.operation='HOLD' then
        for item in select id,available from studio_billing_lot
            where account_id=new.account_id and upgrade_id is null and expires_at>cutoff and available>0
            order by expires_at,id for update loop
            allocated := least(item.available,left_points);
            update studio_billing_lot set available=available-allocated,reserved=reserved+allocated where id=item.id;
            insert into studio_billing_hold values(held_id,held_kind,item.id,allocated);
            left_points := left_points-allocated;
            exit when left_points=0;
        end loop;
        if left_points<>0 then raise exception 'Wallet hold exceeds spendable credit lots'; end if;
    elsif new.operation in ('CAPTURE','RELEASE') then
        for item in select h.lot_id,h.points,l.expires_at
            from studio_billing_hold h join studio_billing_lot l on l.id=h.lot_id
            where h.usage_id=held_id and h.usage_kind=held_kind and l.account_id=new.account_id
            order by l.expires_at,l.id for update of l loop
            update studio_billing_lot set reserved=reserved-item.points,
                available=available+case when new.operation='RELEASE' and item.expires_at>cutoff then item.points else 0 end
            where id=item.lot_id;
            if new.operation='RELEASE' and item.expires_at<=cutoff then
                expired := expired+item.points;
                insert into studio_billing_event(account_id,lot_id,kind,points)
                values(new.account_id,item.lot_id,'EXPIRE',item.points);
            end if;
            left_points := left_points-item.points;
        end loop;
        if left_points<>0 then raise exception 'Wallet settlement does not match credit lot holds'; end if;
        if expired>0 then
            update studio_wallet set credits=credits-expired where account_id=new.account_id;
        end if;
    end if;
    return new;
end
$$;
create trigger studio_billing_apply_ledger after insert on studio_wallet_ledger
    for each row execute function studio_billing_apply_ledger();

create function studio_billing_expire(owner_id uuid) returns integer
    language plpgsql security definer set search_path = pg_catalog,public as $$
declare
    cutoff timestamptz := clock_timestamp();
    expired numeric := 0;
    item record;
begin
    perform 1 from studio_wallet where account_id=owner_id for update;
    for item in select id,available from studio_billing_lot
        where account_id=owner_id and upgrade_id is null and expires_at<=cutoff and available>0
        order by expires_at,id for update loop
        update studio_billing_lot set available=0 where id=item.id;
        insert into studio_billing_event(account_id,lot_id,kind,points) values(owner_id,item.id,'EXPIRE',item.available);
        expired := expired+item.available;
    end loop;
    if expired>0 then
        update studio_wallet set credits=credits-expired where account_id=owner_id;
    end if;
    return 0;
end
$$;
revoke all on function studio_billing_seed_wallet() from public;
revoke all on function studio_billing_apply_ledger() from public;
revoke all on function studio_billing_expire(uuid) from public;

