-- Quem pediu logs de quem e quando. Sem chave estrangeira para requests: os pedidos vencidos são apagados, o registro de auditoria fica
create table audit (
  id bigserial primary key,
  occurred_at timestamp with time zone not null,
  actor_id bigint not null,
  action varchar(32) not null,
  request_id uuid not null,
  target_user_id bigint not null
);

create index audit_request_id_idx on audit (request_id);
