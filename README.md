# intra

Coletor de logs do minhasContas. É um serviço Java separado da API principal (`minhasContas-db`): recebe pedidos de logs
feitos por Admin ou Suporte e guarda os arquivos de log que o navegador do usuário envia em resposta.

> Estado: em construção. Já valida o token de Admin/Suporte (JWKS da API), registra pedidos (`POST /requests`) e os lista (`GET /requests`). Falta receber os arquivos e guardá-los.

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

## Variáveis de ambiente

| Variável | Obrigatória | Para quê |
| --- | --- | --- |
| `DATASOURCE_URL`, `DATASOURCE_USERNAME`, `DATASOURCE_PASSWORD` | sim | Postgres do `intra` (pedidos e auditoria) |
| `API_URL` | sim | Endereço da API principal; de lá vem a chave pública (`/.well-known/jwks.json`). https, ou http só para localhost |
| `INTRA_SERVICE_KEY` | sim | Chave de serviço, igual à `INTRA_SERVICE_KEY` da API (mínimo 32 bytes; `openssl rand -base64 48`). Vai no cabeçalho `X-Service-Key` das chamadas `/internal` |
| `REQUEST_DAYS` | não | Quanto um pedido espera os logs do cliente, de 1 a 30 dias (padrão 30; a API recusa mais de 30) |
| `PORT` | não | Porta (padrão 8081) |
| `SHOW_SQL` | não | `true` mostra o SQL no log (só local) |

## Rotas

- `POST /requests` `{ "userId": 3, "from": "2026-12-01", "to": "2026-12-10" }` (Admin ou Suporte): pede os logs de um usuário.
  O período segue as regras abaixo (datas em UTC, inclusivas); fora delas a resposta é `400 {"message":"pedido inválido"}`, sem dizer qual regra falhou.
  Grava o pedido, o registra na API (`POST /internal/log-requests`, com uma nova tentativa se a API não responder ou der 5xx) e anota a auditoria.
  Respostas: `201` com o pedido; `404` se a API não conhece o usuário; `502` se a API não registrou (o pedido é descartado aqui e encerrado lá).
  Quem pede vem do `sub` do token, nunca do corpo.
- `GET /requests`: lista os 100 pedidos mais recentes (todos, não só os do chamador). Exige `Authorization: Bearer <token da API>` de Admin ou Suporte
  (assinado com RS256, emissor `minhascontas-db`, audiência `minhascontas-api`). Qualquer outra rota ou método é negado.

## Testes

`mvn test` precisa do Docker (Postgres via Testcontainers); a API é simulada por um servidor que serve o JWKS.

## Projetos relacionados

- `minhasContas-db`: a API principal (login, JWKS, rotas `/internal` e `/log-requests`; veja o README dela).
- `minhasContas-Web`: o cliente, que faz o envio dos logs.
- `intra-web`: a tela de Admin e Suporte para pedir e acompanhar logs.
- `minhasContas` (scripts): `./dev` sobe tudo junto.
