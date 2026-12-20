package com.intra.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.intra.persistence.LogRequestPersistence;

// Reenvia à API o aviso de "pedido concluído" que não foi confirmado. Sem isto, se a API estivesse fora do ar logo depois do envio,
// o cliente já teria recebido o 201 e não tentaria de novo: o pedido ficaria concluído aqui e pendente lá até vencer
@Component
public class CompletionNotifier {

  // A API apaga o pedido dela um dia depois de vencido: depois disso não há mais o que avisar
  static final Duration API_KEEPS_REQUEST_AFTER_EXPIRY = Duration.ofDays(1);

  static final Duration FIRST_BACKOFF = Duration.ofMinutes(5);
  static final Duration MAX_BACKOFF = Duration.ofHours(6);
  private static final int BATCH = 50;
  static final int PROBES_AFTER_SERVER_ERROR = 3;
  static final int FAILURES_BEFORE_POSTPONING = 5;

  private static final Logger log = LoggerFactory.getLogger(CompletionNotifier.class);

  private final LogRequestPersistence requests;
  private final ApiClient api;
  private final Clock clock;

  public CompletionNotifier(LogRequestPersistence requests, ApiClient api, Clock clock) {
    this.requests = requests;
    this.api = api;
    this.clock = clock;
  }

  @Scheduled(initialDelayString = "PT30S", fixedDelayString = "PT1M")
  public void run() {
    try {
      notifyPending();
    } catch (RuntimeException e) {
      // Uma falha não pode derrubar a agenda: a próxima rodada tenta de novo
      log.error("Completion notifier failed", e);
    }
  }

  // Sem resposta, ou um problema do conjunto (401/403, 404/405, 408, 429): a rodada para na primeira chamada, pois tentar os outros 49 só
  // seguraria a thread por mais 49 timeouts. Com a API recusando ESTE pedido (4xx), ele é adiado com espera crescente e a rodada segue.
  // Um 5xx pode ser a API instável ou um defeito num pedido só. A rodada sonda os próximos, mas para depois de PROBES_AFTER_SERVER_ERROR
  // 5xx seguidos (um 204 ou um 4xx zera a contagem). Os que deram 5xx ANTES de a API atender outro pedido são adiados na hora (o defeito
  // é deles). Os da sequência em que a rodada parou, sem que a API atendesse ninguém depois deles, só contam uma falha e são adiados na
  // FAILURES_BEFORE_POSTPONING-ésima seguida: poucos pedidos defeituosos não prendem a fila para sempre, e uma queda curta da API não adia ninguém
  public int notifyPending() {
    Instant start = clock.instant().truncatedTo(ChronoUnit.MILLIS);
    var pending = requests.findUnconfirmed(start.minus(API_KEEPS_REQUEST_AFTER_EXPIRY), start, PageRequest.of(0, BATCH));

    int notified = 0;
    List<LogRequest> failing = new ArrayList<>();
    for (LogRequest request : pending) {
      var outcome = api.complete(request.getId());
      // Cada chamada pode levar o tempo do timeout: a espera conta a partir de agora, não do começo da rodada
      Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
      switch (outcome) {
        case DONE, REFUSED -> {
          if (outcome == ApiClient.Completion.DONE) {
            requests.markNotified(request.getId(), now);
            notified++;
          } else {
            requests.postponeNotice(request.getId(), now.plus(backoff(request.getApiNotifyAttempts())));
          }
          // A API atendeu: os 5xx de antes eram defeito dos pedidos, não dela
          postponeNow(failing, now);
        }
        case SERVER_ERROR -> {
          failing.add(request);
          if (failing.size() >= PROBES_AFTER_SERVER_ERROR) {
            log.warn("API is failing to confirm completed requests; will retry");
            countFailures(failing, now);
            return notified;
          }
        }
        case UNAVAILABLE -> {
          log.warn("API is not confirming completed requests; will retry");
          // Os que já deram 5xx nesta rodada contam a falha deles: sem isto, um pedido defeituoso na frente de uma API instável nunca chega
          // ao limite e custa um timeout no começo da fila a cada rodada
          countFailures(failing, now);
          return notified;
        }
      }
    }
    countFailures(failing, clock.instant().truncatedTo(ChronoUnit.MILLIS));

    return notified;
  }

  private void postponeNow(List<LogRequest> failing, Instant now) {
    for (LogRequest request : failing)
      requests.postponeNotice(request.getId(), now.plus(backoff(request.getApiNotifyAttempts())));
    failing.clear();
  }

  // Ninguém foi atendido depois destes: conta uma falha em cada e só pausa ao chegar no limite. A pausa é sempre de FIRST_BACKOFF e não sobe o
  // contador de adiamentos: pode ser a API fora do ar e não o pedido, e uma queda longa não pode empurrar os mais antigos para horas de espera.
  // O backoff crescente (5 min, 10, 20... até 6 horas) é só dos adiamentos em que a API atendeu outro pedido (o defeito é do pedido)
  private void countFailures(List<LogRequest> failing, Instant now) {
    for (LogRequest request : failing) {
      if (request.getApiNotifyFailures() + 1 >= FAILURES_BEFORE_POSTPONING)
        requests.pauseNotice(request.getId(), now.plus(FIRST_BACKOFF));
      else
        requests.recordNoticeFailure(request.getId());
    }
    failing.clear();
  }

  // 5 min, 10, 20... até 6 horas
  static Duration backoff(int attempts) {
    Duration wait = FIRST_BACKOFF.multipliedBy(1L << Math.min(Math.max(attempts, 0), 16));
    return wait.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : wait;
  }
}
