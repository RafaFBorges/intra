# intra

Coletor de logs do minhasContas. É um serviço Java separado da API principal (`minhasContas-db`): recebe pedidos de logs
feitos por Admin ou Suporte e guarda os arquivos de log que o navegador do usuário envia em resposta.

> Estado: esqueleto. O código entra nos próximos commits.

## Como funciona

1. Um Admin ou Suporte (logado na API principal) pede os logs de um usuário num período (data inicial e final).
2. O `intra` valida o token do pedido com a chave pública da API (`GET /.well-known/jwks.json`), confere o papel e registra o
   pedido; depois avisa a API (`POST /internal/log-requests`, cabeçalho `X-Service-Key`).
3. O navegador do usuário, quando está com a sessão aberta, pergunta à API se há pedido pendente (`GET /log-requests/pending`).
   A API devolve o endereço do `intra` e um ticket curto (JWT, `aud` `intra-upload`).
4. O navegador envia os arquivos de log direto ao `intra` (`POST /requests/{id}/files`, `Authorization: Bearer <ticket>`).
5. O `intra` guarda os arquivos (retenção de 7 dias) e avisa a API que o pedido foi concluído
   (`POST /internal/log-requests/{id}/complete`).

Regras do período: data inicial menor ou igual à final, sem datas futuras e dentro dos 30 dias que o cliente mantém de log.
Período válido sem arquivos conclui o pedido com 0 arquivos; período inválido responde só "pedido inválido".

## Tecnologias

Java 17, Spring Boot 3.5, PostgreSQL 15 (pedidos e auditoria), armazenamento de arquivos atrás de uma interface (pasta local
no desenvolvimento).

## Projetos relacionados

- `minhasContas-db`: a API principal (login, JWKS, rotas `/internal` e `/log-requests`; veja o README dela).
- `minhasContas-Web`: o cliente, que faz o envio dos logs.
- `intra-web`: a tela de Admin e Suporte para pedir e acompanhar logs.
- `minhasContas` (scripts): `./dev` sobe tudo junto.
