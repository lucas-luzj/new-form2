create table nf_membership (
    user_id uuid not null references nf_user,
    department varchar(40) not null,
    role_name varchar(40) not null,
    primary key (user_id, department, role_name)
);

create view nf_identity as
    select id,department,role_name from nf_user
    union all
    select user_id,department,role_name from nf_membership;

create table nf_claim (
    app_id uuid not null references nf_app,
    module_id text not null,
    record_id uuid not null,
    holder uuid not null references nf_user,
    claimed_at timestamptz not null default current_timestamp,
    primary key (app_id, module_id, record_id)
);
create index nf_claim_quota on nf_claim(app_id, module_id, holder);
