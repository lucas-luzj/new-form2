-- 表达式中的当前时间；演练环境用虚拟时钟覆盖。
create function app_now() returns timestamptz language sql stable as 'select current_timestamp';

-- 动作效果流水：撤销过账和记录历史的依据。
create table nf_effect (
    id bigint generated always as identity primary key,
    app_id uuid not null,
    release integer not null,
    source_module text not null,
    source_id uuid not null,
    source_revision integer not null,
    source_label text not null,
    action text not null,
    target_module text not null,
    target_id uuid not null,
    target_revision integer not null,
    line_no integer not null,
    kind text not null check (kind in ('SET', 'ADD', 'CREATE', 'CUSTOM')),
    field_id text,
    delta numeric(24, 6),
    previous text,
    value text,
    checked boolean not null default false,
    reverses bigint unique references nf_effect,
    actor uuid not null references nf_user,
    occurred_at timestamptz not null default current_timestamp
);
create index nf_effect_source on nf_effect(app_id, source_module, source_id);
create index nf_effect_target on nf_effect(app_id, target_module, target_id);
