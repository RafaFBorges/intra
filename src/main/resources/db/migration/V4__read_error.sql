-- Aviso do navegador do usuário de que NÃO conseguiu ler os logs para responder ao pedido. Não conclui o pedido (ele continua pendente e
-- aceita a resposta de verdade numa próxima tentativa). Só um código curto e a hora do último aviso: nada de texto livre vindo do cliente
alter table requests add column read_error_code varchar(32);
alter table requests add column read_error_at timestamp with time zone;
