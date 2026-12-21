create table nf_user (
    id uuid primary key,
    login varchar(40) unique not null,
    password_hash text not null,
    department varchar(40) not null,
    role_name varchar(40) not null,
    administrator boolean not null default false
);

create table nf_app (
    id uuid primary key,
    draft jsonb not null,
    revision integer not null,
    active integer not null default 0
);

create table nf_release (
    app_id uuid references nf_app,
    version integer not null,
    definition jsonb not null,
    publisher uuid not null references nf_user,
    published_at timestamptz not null default current_timestamp,
    primary key (app_id, version)
);

create table nf_history (
    actor uuid references nf_user,
    request_id uuid not null,
    app_id uuid not null,
    release integer not null,
    module_id text not null,
    record_id uuid not null,
    revision integer not null,
    operation text not null,
    payload jsonb not null,
    result jsonb not null,
    occurred_at timestamptz not null default current_timestamp,
    primary key (actor, request_id),
    foreign key (app_id, release) references nf_release,
    unique (app_id, module_id, record_id, revision)
);
