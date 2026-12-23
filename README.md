# intra

Coletor de logs do minhasContas. É um serviço Java separado da API principal (`minhasContas-db`): recebe pedidos de logs
feitos por Admin ou Suporte e guarda os arquivos de log que o navegador do usuário envia em resposta.

> Estado: em construção. Valida o token de Admin/Suporte (JWKS da API), registra pedidos (`POST /requests`), os lista (`GET /requests`) e recebe os arquivos do cliente (`POST /requests/{id}/files`). Falta a leitura/download dos arquivos pelo Admin.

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
Período válido sem logs no cliente conclui o pedido com 0 arquivos (rota `no-logs`); período inválido responde só "pedido inválido".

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
| `STORAGE_DIR` | não | Pasta onde os arquivos recebidos ficam (padrão `./storage`). Em hospedagem de disco efêmero eles somem no deploy: use disco persistente |
| `MAX_ORPHANS_PER_RUN` | não | Teto de arquivos sem registro que a limpeza apaga numa rodada (padrão 1000). Acima disso, ou com o banco sem nenhum arquivo, ela não apaga nada e registra um erro (banco restaurado de backup antigo) |
| `RETENTION_DAYS` | não | Dias que os arquivos ficam guardados depois da conclusão do pedido, de 1 a 90 (padrão 7) |
| `CORS_ALLOWED_ORIGINS` | não | Origens do Web que podem enviar arquivos (ex.: `https://app.exemplo.com`, várias separadas por vírgula). Em branco, nenhuma; `*` é recusado |
| `PORT` | não | Porta (padrão 8081) |
| `SHOW_SQL` | não | `true` mostra o SQL no log (só local) |

## Rotas

- `POST /requests` `{ "userId": 3, "from": "2026-12-01", "to": "2026-12-10" }` (Admin ou Suporte): pede os logs de um usuário.
  O período segue as regras abaixo (datas em UTC, inclusivas); fora delas a resposta é `400 {"message":"pedido inválido"}`, sem dizer qual regra falhou.
  Grava o pedido, o registra na API (`POST /internal/log-requests`, com uma nova tentativa se a API não responder ou der 5xx) e anota a auditoria.
  Respostas: `201` com o pedido; `404` se a API não conhece o usuário; `502` se a API não registrou (o pedido é descartado aqui e encerrado lá).
  Quem pede vem do `sub` do token, nunca do corpo.
- `POST /requests/{id}/files` (o navegador do usuário, com `Authorization: Bearer <ticket>` que a API deu a ele): `multipart/form-data`, campo `files`
  repetido, um arquivo `AAAA-MM-DD.log` por dia (até 5 MB cada, no máximo 31, até 160 MB no total). O ticket tem audiência `intra-upload`, precisa trazer `exp` (no máximo 1 hora à frente, o teto da API) e ser
  deste pedido (`request_id`) e deste usuário (`sub`). A data do arquivo tem que estar no período do pedido, com 1 dia de folga (o cliente usa a data local).
  O envio é tudo ou nada: um arquivo recusado recusa o envio todo. O campo `files` é obrigatório (sem ele, ou com outro nome, `400` e o pedido continua pendente). Um arquivo vazio no meio dos outros é aceito mas não é gravado (nem conta em `fileCount`); se TODOS forem vazios, `400` e o pedido continua pendente (um cliente que falhou ao ler os logs não pode fechar o pedido): quem não tem log nenhum usa a rota abaixo.
  Cada envio grava sob uma chave própria (`<pedido>/<envio>/<arquivo>`), então dois envios ao mesmo tempo não se atropelam: o que perde apaga só o que gravou. Um pedido recebe uma única resposta.
  Respostas: `201` com o pedido concluído; `400` arquivo inválido; `401` ticket inválido; `403` ticket de outro pedido ou usuário; `404` pedido desconhecido;
  `409` já respondido (não chama a API: quem repete o aviso perdido é a tarefa abaixo); `410` vencido; `413` arquivo grande demais.
- `POST /requests/{id}/no-logs` (o navegador do usuário, mesmo ticket do envio, sem corpo): "li os logs e não há nenhum no período". Conclui o pedido com 0 arquivos (auditoria `NO_LOGS`). Só vale quando a leitura funcionou: se o cliente falhou ao ler, não deve chamar esta rota nem enviar arquivos vazios, e sim tentar de novo depois, pois um pedido concluído não aceita mais resposta. Mesmas respostas do envio: `201` com o pedido concluído; `401` ticket inválido; `403` ticket de outro pedido ou usuário; `404` pedido desconhecido; `409` já respondido; `410` vencido. Também sem CORS fora de `CORS_ALLOWED_ORIGINS`.
  O envio e o `no-logs` não chamam a API: o pedido concluído fica com `api_notified_at` nulo e uma tarefa (a cada minuto) avisa a API (`POST /internal/log-requests/{id}/complete`) e repete até ela confirmar. Por isso a API pode continuar listando o pedido como pendente por até cerca de 1 minuto: o cliente trata `409` (já respondido) como "enviado". Regras da tarefa: sem resposta ou problema do conjunto (401/403 chave de serviço errada, 404/405 rota ausente, 408, 429) a rodada para na primeira chamada e nada é adiado; um 4xx sobre o pedido (400, 409, 410, 413, 422...) adia só ele (5 min, 10, 20... até 6 h); um 5xx faz a rodada sondar mais alguns pedidos, mas ela para depois de 3 5xx seguidos (um 204 ou um 4xx zera a contagem): os que deram 5xx antes de a API atender outro pedido são adiados na hora (o defeito é deles); os da sequência em que a rodada parou só contam uma falha (coluna `api_notify_failures`, separada da espera) e são pausados por 5 minutos na 5ª seguida, sem subir o contador de adiamentos (`api_notify_attempts`), então nem uma queda curta nem uma longa da API empurra os pedidos mais antigos para esperas de horas; a espera crescente é só dos adiamentos em que a API atendeu outro pedido. Qualquer 2xx conta como confirmação. CORS só nestas rotas de resposta (`files`, `no-logs` e `read-error`), só para `CORS_ALLOWED_ORIGINS`.
- `POST /requests/{id}/read-error` (o navegador do usuário, mesmo ticket, corpo JSON `{"code": "READ_FAILED"}`): "não consegui ler os logs". **Não conclui** o pedido: ele continua pendente e aceita a resposta de verdade numa próxima tentativa. Guarda só o código (lista fechada: `UNSUPPORTED` = navegador sem OPFS/Web Locks, `READ_FAILED` = qualquer falha ao listar ou ler) e a hora do último aviso, sobrescrevendo o anterior; texto livre do cliente nunca é guardado (código ausente, desconhecido ou corpo inválido dão `400`). Sem auditoria (o cliente pode repetir o aviso a cada checagem). `204` sem corpo; `401` ticket inválido; `403` ticket de outro pedido ou usuário; `404` pedido desconhecido; `409` já respondido; `410` vencido. O aviso some quando o pedido é respondido. `GET /requests` traz `readError` e `readErrorAt` (nulos quando não há aviso). Também sem CORS fora de `CORS_ALLOWED_ORIGINS`.
- `GET /requests/{id}/files`, `GET /requests/{id}/files/{fileId}` e `GET /requests/{id}/download` (Admin e Suporte, com `Authorization: Bearer <token da API>`; o ticket do usuário não vale aqui): ler o que o usuário enviou. A primeira lista os arquivos do pedido (`id`, `name`, `sizeBytes`, `storedAt`, do dia mais antigo ao mais novo; nunca a chave de armazenamento), a segunda baixa um arquivo e a terceira baixa todos num zip (`logs-<pedido>.zip`, montado aos poucos, sem carregar tudo na memória). O conteúdo é o que o navegador do usuário escreveu, então sai sempre como download (`attachment`, `application/octet-stream`/`application/zip`, `nosniff`, `no-store`). Cada download (arquivo ou zip) entra na auditoria como `FILES_DOWNLOADED`, com quem baixou e de quem eram os logs; listar não. O arquivo tem que ser do pedido da rota (`404` se for de outro). `404` também para pedido desconhecido, pedido sem arquivos (zip) e arquivo que a retenção já apagou. Num zip, um arquivo que sumiu do disco fica de fora e vai para o log (se todos sumirem depois de a resposta começar, o zip sai vazio). Um erro de disco que não é "arquivo inexistente" (permissão, I/O) vira `500`, não `404`.
- `GET /requests`: lista os 100 pedidos mais recentes (todos, não só os do chamador). Exige `Authorization: Bearer <token da API>` de Admin ou Suporte
  (assinado com RS256, emissor `minhascontas-db`, audiência `minhascontas-api`). Qualquer outra rota ou método é negado.

**Ticket vencido em upload grande:** o servidor responde 401 sem ler o corpo e fecha a conexão (o Tomcat só descarta até 2 MB). O navegador pode mostrar isso como falha de rede em vez de 401; o cliente deve tratar falha de rede como "tentar de novo com um ticket novo".

## Retenção

Uma limpeza roda a cada hora: apaga os arquivos de pedidos concluídos há mais de `RETENTION_DAYS` (o registro do pedido fica) e os pedidos que ninguém
atendeu, dois dias depois de vencidos (um dia de espera, igual ao da API, mais o prazo de órfão, para um arquivo gravado logo depois do vencimento não ficar sem dono; e só se a varredura de órfãos terminou limpa, para os arquivos que um pedido deixou não ficarem sem dono), além dos arquivos temporários de gravações interrompidas (mais de 1 dia) e dos arquivos gravados sem linha no banco há mais de 1 dia (órfãos: o processo caiu antes de concluir; se forem mais que `MAX_ORPHANS_PER_RUN` (mínimo 1; só contam os órfãos de pedido que existe no banco), ou se o banco nunca recebeu um arquivo (nenhuma linha em `request_files` e nenhum pedido concluído com arquivos), nada é apagado e sai um erro no log, pois isso indica banco restaurado e não uma queda; só entra na conta o que tem o formato `<pedido>/<envio>/AAAA-MM-DD.log`, então uma `STORAGE_DIR` compartilhada com outros arquivos não é tocada; um órfão cujo pedido nem existe no banco (banco restaurado de um backup mais velho) nunca é apagado, só avisado no log, e não conta no limite; a varredura passa por todos os arquivos antigos, em lotes, e confere no banco uma consulta por lote). Um arquivo que não consegue ser apagado fica para a próxima rodada e não trava os outros.

## Testes

`mvn test` precisa do Docker (Postgres via Testcontainers); a API é simulada por um servidor que serve o JWKS.

## Projetos relacionados

- `minhasContas-db`: a API principal (login, JWKS, rotas `/internal` e `/log-requests`; veja o README dela).
- `minhasContas-Web`: o cliente, que faz o envio dos logs.
- `intra-web`: a tela de Admin e Suporte para pedir e acompanhar logs.
- `minhasContas` (scripts): `./dev` sobe tudo junto.
