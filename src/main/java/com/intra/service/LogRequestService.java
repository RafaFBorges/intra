package com.intra.service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.intra.persistence.AuditPersistence;
import com.intra.persistence.LogRequestPersistence;

@Service
public class LogRequestService {

  static final int MAX_REQUEST_DAYS = 30;

  private static final Logger log = LoggerFactory.getLogger(LogRequestService.class);

  private final LogRequestPersistence requests;
  private final AuditPersistence audit;
  private final ApiClient api;
  private final Clock clock;
  private final Duration requestLifetime;

  public LogRequestService(LogRequestPersistence requests, AuditPersistence audit, ApiClient api, Clock clock,
      @Value("${intra.request-days:30}") int requestDays) {
    if (requestDays < 1 || requestDays > MAX_REQUEST_DAYS)
      throw new IllegalStateException("REQUEST_DAYS must be between 1 and " + MAX_REQUEST_DAYS);

    this.requests = requests;
    this.audit = audit;
    this.api = api;
    this.clock = clock;
    this.requestLifetime = Duration.ofDays(requestDays);
  }

  // De propósito sem @Transactional: o pedido é gravado, a API é chamada e só então a auditoria entra, cada passo na sua transação.
  // Uma transação aberta durante a chamada de rede seguraria uma conexão do banco enquanto a API responde.
  // O pedido é gravado antes de a API saber dele: assim, quando o cliente for enviar os logs, o pedido já existe aqui
  public LogRequest create(long actorId, Long userId, LocalDate from, LocalDate to) {
    if (userId == null || userId <= 0)
      throw new InvalidRequestException("userId is required");
    Period.validate(from, to, LocalDate.now(clock.withZone(ZoneOffset.UTC)));

    // A API guarda milissegundos: o mesmo valor dos dois lados deixa o registro repetível
    var now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    LogRequest request = new LogRequest(UUID.randomUUID(), userId, actorId, from, to, now, now.plus(requestLifetime));
    requests.save(request);

    ApiClient.Outcome outcome;
    try {
      outcome = api.register(request);
    } catch (RuntimeException e) {
      outcome = ApiClient.Outcome.FAILED;
    }

    if (outcome == ApiClient.Outcome.REGISTERED) {
      audit.save(new AuditEntry(now, actorId, AuditEntry.Action.REQUEST_CREATED, request.getId(), userId));
      return request;
    }

    discard(request);
    if (outcome == ApiClient.Outcome.USER_NOT_FOUND)
      throw new UserNotFoundException();
    throw new ApiUnavailableException();
  }

  // O pedido não pode ficar aqui sem a API saber dele, nem lá sem o intra saber. Se a resposta da API se perdeu, ela pode ter
  // registrado mesmo assim: por isso o pedido também é encerrado lá (melhor esforço, é idempotente)
  private void discard(LogRequest request) {
    try {
      requests.deleteById(request.getId());
    } catch (RuntimeException e) {
      log.warn("Could not remove request {} after a failed registration", request.getId(), e);
    }
    api.complete(request.getId());
  }
}
