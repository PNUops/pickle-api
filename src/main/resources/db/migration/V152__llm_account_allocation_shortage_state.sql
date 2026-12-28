-- Preserve the last confirmed allocation state and notification episode per account.
create table llm_account_allocation_shortage_state (
    account_id bigint primary key references openrouter_accounts(id) on delete cascade,
    shortage boolean not null,
    episode bigint not null check (episode >= 0)
);
