-- Pedido de logs feito por um Admin ou Suporte. O id é o mesmo que a API principal guarda em log_requests
create table requests (
  id uuid primary key,
  user_id bigint not null,
  requested_by bigint not null,
  period_from date not null,
  period_to date not null,
  status varchar(16) not null,
  file_count integer not null default 0,
  created_at timestamp with time zone not null,
  expires_at timestamp with time zone not null,
  completed_at timestamp with time zone,
  constraint requests_status_check check (status in ('PENDING', 'COMPLETED')),
  constraint requests_period_check check (period_from <= period_to),
  constraint requests_file_count_check check (file_count >= 0)
);

create index requests_created_at_idx on requests (created_at desc);
