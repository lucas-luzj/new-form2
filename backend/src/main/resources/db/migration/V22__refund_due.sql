alter table nf_posting add column refund_due numeric(18,2)
    check (refund_due is null or (refund_due >= 0 and reverses is null));
