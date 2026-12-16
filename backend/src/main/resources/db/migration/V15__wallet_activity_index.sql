create index studio_wallet_ledger_activity on studio_wallet_ledger (account_id, created_at desc, id desc)
    where operation in ('GRANT', 'CAPTURE');
