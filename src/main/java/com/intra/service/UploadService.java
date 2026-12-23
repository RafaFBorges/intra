package com.intra.service;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.intra.persistence.AuditPersistence;
import com.intra.persistence.LogRequestPersistence;
import com.intra.persistence.RequestFilePersistence;

// Recebe os arquivos de log que o navegador do usuário envia em resposta a um pedido
@Service
public class UploadService {

  // O cliente guarda 30 dias de log, um arquivo AAAA-MM-DD.log por dia: no máximo 31 arquivos
  static final int MAX_FILES = Period.CLIENT_LOG_DAYS + 1;
  // O cliente grava o arquivo do dia na data local dele e o período do pedido é em UTC: a data do arquivo pode estar um dia fora
  static final int DATE_TOLERANCE_DAYS = 1;
  // Mesmo limite do cliente (LOG_MAX_FILE_BYTES). O multipart já recusa antes; isto vale para qualquer entrada do serviço
  static final long MAX_FILE_BYTES = 5L * 1024 * 1024;

  // Só o nome que o cliente gera. Nada de caminho, extensão livre ou nome que o usuário escolha: o nome vira parte da chave de gravação
  private static final Pattern FILE_NAME = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}\\.log$");

  private static final Logger log = LoggerFactory.getLogger(UploadService.class);

  private final LogRequestPersistence requests;
  private final RequestFilePersistence files;
  private final AuditPersistence audit;
  private final FileStorage storage;
  private final Clock clock;
  private final TransactionTemplate tx;

  public UploadService(LogRequestPersistence requests, RequestFilePersistence files, AuditPersistence audit, FileStorage storage,
      Clock clock, TransactionTemplate tx) {
    this.requests = requests;
    this.files = files;
    this.audit = audit;
    this.storage = storage;
    this.clock = clock;
    this.tx = tx;
  }

  // O ticket já foi validado (assinatura, validade, audiência): aqui se confere que ele é deste pedido e deste usuário.
  // Os arquivos são gravados antes de o pedido ser concluído, e a conclusão é uma atualização condicional: de dois envios ao mesmo
  // tempo só um conclui, o outro apaga o que gravou. Não há @Transactional de propósito: a gravação em disco não pode segurar o
  // banco. Pelo menos um arquivo tem que ter conteúdo: quem não tem logs usa receiveNoLogs, uma resposta explícita (um envio só de
  // arquivos vazios seria um erro de leitura do cliente tratado como "sem logs", e o pedido concluído nunca mais aceitaria os logs de
  // verdade)
  public LogRequest receive(UUID routeRequestId, UUID ticketRequestId, long ticketUserId, List<IncomingFile> incoming) {
    Instant now = clock.instant();
    LogRequest request = openRequest(routeRequestId, ticketRequestId, ticketUserId, now);

    validate(request, incoming);

    // Um arquivo vazio no meio dos outros é aceito (um dia sem log não pode derrubar o envio dos outros) e não é gravado
    List<IncomingFile> withContent = incoming.stream().filter(f -> f.size() > 0).toList();
    if (withContent.isEmpty())
      throw new InvalidRequestException("No file has content; answer with no-logs if there are no logs");

    List<RequestFile> stored = store(request, withContent, now.truncatedTo(ChronoUnit.MILLIS));

    return conclude(request, stored, AuditEntry.Action.FILES_RECEIVED);
  }

  // "Li os logs e não há nenhum no período": conclui o pedido com 0 arquivos. Mesmas regras de ticket, vencimento e corrida do envio
  public LogRequest receiveNoLogs(UUID routeRequestId, UUID ticketRequestId, long ticketUserId) {
    LogRequest request = openRequest(routeRequestId, ticketRequestId, ticketUserId, clock.instant());

    return conclude(request, List.of(), AuditEntry.Action.NO_LOGS);
  }

  // "Não consegui ler os logs": NÃO responde ao pedido (ele continua pendente e aceita a resposta de verdade depois). Guarda só o código e
  // a hora, sobrescrevendo o aviso anterior, para o suporte saber por que o pedido não anda. Sem auditoria: o cliente pode repetir o aviso
  // a cada checagem e isso encheria a tabela; o último estado fica no próprio pedido. Mesmas regras de ticket, vencimento e resposta única
  public void receiveReadError(UUID routeRequestId, UUID ticketRequestId, long ticketUserId, LogRequest.ReadError code) {
    Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    LogRequest request = openRequest(routeRequestId, ticketRequestId, ticketUserId, now);

    // 0 linhas: o pedido foi respondido entre a leitura e a gravação. O vencimento não entra: leitura e gravação usam o mesmo "now" e
    // expiresAt não muda (diferente do conclude, onde o "now" é recalculado depois de gravar os arquivos)
    if (requests.reportReadError(request.getId(), code, now) == 0)
      throw new RequestRefusedException(HttpStatus.CONFLICT, "The request was concluded by another upload");
  }

  // O pedido que o ticket autoriza a responder agora: do ticket, do usuário certo, ainda sem resposta e não vencido
  private LogRequest openRequest(UUID routeRequestId, UUID ticketRequestId, long ticketUserId, Instant now) {
    // Ticket de outro pedido: nem diz se este existe
    if (!routeRequestId.equals(ticketRequestId))
      throw new RequestRefusedException(HttpStatus.FORBIDDEN, "The ticket is for another request");

    LogRequest request = requests.findById(routeRequestId)
        .orElseThrow(() -> new RequestRefusedException(HttpStatus.NOT_FOUND, "Unknown request"));
    if (request.getUserId() != ticketUserId)
      throw new RequestRefusedException(HttpStatus.FORBIDDEN, "The ticket is for another user");

    if (request.getStatus() == LogRequest.Status.COMPLETED) {
      // Se o aviso à API ainda não foi confirmado, quem repete é o CompletionNotifier: chamar a API aqui seguraria uma thread do
      // Tomcat pelo timeout dela a cada repetição de um ticket válido
      throw new RequestRefusedException(HttpStatus.CONFLICT, "The request already has its files");
    }
    if (!request.getExpiresAt().isAfter(now))
      throw new RequestRefusedException(HttpStatus.GONE, "The request has expired");

    return request;
  }

  // Conclui o pedido com o que foi gravado (nada, no caso de "sem logs"). Gravar até 155 MB leva segundos: a conclusão usa a hora de
  // agora, não a do começo. Um pedido que venceu durante o envio não conclui
  private LogRequest conclude(LogRequest request, List<RequestFile> stored, AuditEntry.Action action) {
    Instant concludedAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    boolean concluded;
    try {
      concluded = Boolean.TRUE.equals(tx.execute(status -> conclude(request, stored, concludedAt, action)));
    } catch (RuntimeException e) {
      // Pode ter dado commit e só a confirmação se perdeu: apagar agora destruiria arquivos de um pedido concluído, e o cliente que
      // repetisse receberia 409. Só apaga se o banco confirma que não há linha deles; se nem isso dá para saber, deixa:
      // a varredura de órfãos apaga depois (um dia) o que nunca ganhou linha
      Boolean committed = commitState(request.getId(), stored);
      if (!Boolean.TRUE.equals(committed)) {
        if (Boolean.FALSE.equals(committed))
          removeFromStorage(stored);
        throw e;
      }
      concluded = true;
    }
    if (!concluded) {
      removeFromStorage(stored);
      // Perdeu para outro envio (409) ou o pedido venceu durante este (410)
      LogRequest current = requests.findById(request.getId()).orElse(null);
      if (current != null && current.getStatus() != LogRequest.Status.COMPLETED && !current.getExpiresAt().isAfter(clock.instant()))
        throw new RequestRefusedException(HttpStatus.GONE, "The request has expired");
      throw new RequestRefusedException(HttpStatus.CONFLICT, "The request was concluded by another upload");
    }

    // A API é avisada pelo CompletionNotifier (em até 1 minuto): chamá-la aqui seguraria uma thread do Tomcat pelo timeout dela a cada
    // envio, e vários clientes terminando juntos com a API fora do ar esgotariam as threads. O pedido já está com api_notified_at nulo

    return requests.findById(request.getId()).orElseThrow();
  }

  // Depois de uma exceção na transação: o banco tem as linhas destes arquivos? Sim = o commit aconteceu; não = não aconteceu;
  // null = não deu para saber (a consulta também falhou)
  private Boolean commitState(UUID requestId, List<RequestFile> stored) {
    try {
      // "Sem logs" não tem linha de arquivo para procurar: o que diz se o commit aconteceu é o pedido estar concluído. Se foi OUTRA
      // resposta que concluiu (um envio com arquivos, por exemplo), esta recebe 201 sem ter concluído nada, e o corpo traz o pedido como
      // ele ficou (fileCount > 0). É inofensivo: esta resposta não tinha dados a perder. Comparar o instante de conclusão com o desta
      // resposta evitaria isso, mas depende da precisão de microssegundos do banco
      if (stored.isEmpty())
        return requests.findById(requestId).map(r -> r.getStatus() == LogRequest.Status.COMPLETED).orElse(false);

      return files.existsByStorageKey(stored.get(0).key());
    } catch (RuntimeException e) {
      return null;
    }
  }

  private boolean conclude(LogRequest request, List<RequestFile> stored, Instant now, AuditEntry.Action action) {
    if (requests.complete(request.getId(), stored.size(), now) == 0)
      return false;

    files.saveAll(stored);
    audit.save(new AuditEntry(now, request.getUserId(), action, request.getId(), request.getUserId()));
    return true;
  }

  // Tudo ou nada: um arquivo recusado recusa o envio inteiro, antes de gravar qualquer coisa
  static void validate(LogRequest request, List<IncomingFile> incoming) {
    if (incoming.size() > MAX_FILES)
      throw new InvalidRequestException("Too many files");

    LocalDate earliest = request.getPeriodFrom().minusDays(DATE_TOLERANCE_DAYS);
    LocalDate latest = request.getPeriodTo().plusDays(DATE_TOLERANCE_DAYS);
    Set<String> names = new HashSet<>();
    for (IncomingFile file : incoming) {
      String name = file.name();
      if (name == null || !FILE_NAME.matcher(name).matches())
        throw new InvalidRequestException("Invalid file name");

      LocalDate day;
      try {
        day = LocalDate.parse(name.substring(0, 10));
      } catch (DateTimeParseException e) {
        throw new InvalidRequestException("Invalid file date");
      }
      if (day.isBefore(earliest) || day.isAfter(latest))
        throw new InvalidRequestException("File outside the requested period");
      if (!names.add(name))
        throw new InvalidRequestException("Duplicate file");
      if (file.size() < 0 || file.size() > MAX_FILE_BYTES)
        throw new InvalidRequestException("Invalid file size");
    }
  }

  // Cada envio grava sob um id próprio: dois envios do mesmo pedido ao mesmo tempo nunca usam a mesma chave, e o que perder a
  // corrida só apaga o que ele mesmo gravou
  private List<RequestFile> store(LogRequest request, List<IncomingFile> incoming, Instant now) {
    UUID uploadId = UUID.randomUUID();
    List<RequestFile> stored = new ArrayList<>();
    try {
      for (IncomingFile file : incoming) {
        RequestFile entry = new RequestFile(request.getId(), uploadId, file.name(), file.size(), now);
        try (InputStream in = file.opener().open()) {
          storage.put(entry.key(), in);
        }
        stored.add(entry);
      }
    } catch (IOException | RuntimeException e) {
      removeFromStorage(stored);
      throw e instanceof IOException io ? new UncheckedIOException(io) : (RuntimeException) e;
    }

    return stored;
  }

  private void removeFromStorage(List<RequestFile> stored) {
    for (RequestFile file : stored) {
      try {
        storage.delete(file.key());
      } catch (IOException | RuntimeException e) {
        log.warn("Could not remove file {} of request {} after a refused upload", file.getName(), file.getRequestId(), e);
      }
    }
  }
}
