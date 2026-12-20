-- Arquivos de log recebidos para um pedido. O conteúdo fica no armazenamento (FileStorage), na chave storage_key
-- ("<request_id>/<upload_id>/<name>": cada envio grava sob a sua própria chave, para que dois envios ao mesmo tempo não se atropelem)
create table request_files (
  id uuid primary key,
  request_id uuid not null references requests (id) on delete cascade,
  name varchar(32) not null,
  storage_key varchar(128) not null unique,
  size_bytes bigint not null,
  stored_at timestamp with time zone not null,
  constraint request_files_size_check check (size_bytes > 0),
  constraint request_files_unique_name unique (request_id, name)
);

-- Quando a API confirmou que o pedido foi concluído (POST /internal/log-requests/{id}/complete). Nulo = ainda falta avisar:
-- o aviso é reenviado por uma tarefa agendada até a API responder, para o pedido não ficar pendente lá depois de concluído aqui
alter table requests add column api_notified_at timestamp with time zone;
-- Quando a API recusa o aviso de um pedido (resposta 4xx), ele é adiado com espera crescente para não travar os que vêm depois
alter table requests add column api_notify_attempts integer not null default 0;
alter table requests add column api_notify_after timestamp with time zone;
-- Falhas 5xx seguidas sem que a API atendesse mais ninguém (não adiam o pedido de imediato; ao chegar no limite ele é adiado e o contador zera)
alter table requests add column api_notify_failures integer not null default 0;
