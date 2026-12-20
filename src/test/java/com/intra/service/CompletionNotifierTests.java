package com.intra.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import com.intra.IntraTestBase;
import com.intra.persistence.AuditPersistence;
import com.intra.persistence.LogRequestPersistence;
import com.intra.persistence.RequestFilePersistence;

@SpringBootTest
class CompletionNotifierTests extends IntraTestBase {

  @Autowired
  private CompletionNotifier notifier;

  @Autowired
  private LogRequestPersistence requests;

  @Autowired
  private RequestFilePersistence files;

  @Autowired
  private AuditPersistence audit;

  @Autowired
  private JdbcTemplate jdbc;

  private final LocalDate today = LocalDate.now(ZoneOffset.UTC);

  @BeforeEach
  void clean() {
    files.deleteAll();
    requests.deleteAll();
    audit.deleteAll();
    resetFakeApi();
  }

  // Pedido concluído há 5 minutos que a API ainda não confirmou (a menos que notified seja true), vencendo daqui a expiresInHours
  private UUID completed(long expiresInHours, boolean notified) {
    UUID id = UUID.randomUUID();
    Instant now = Instant.now();
    requests.save(new LogRequest(id, 3L, 99L, today, today, now.minus(1, ChronoUnit.HOURS), now.plus(expiresInHours, ChronoUnit.HOURS)));
    jdbc.update("update requests set status = 'COMPLETED', completed_at = ?, api_notified_at = ? where id = ?",
        Timestamp.from(now.minusSeconds(300)), notified ? Timestamp.from(now) : null, id);

    return id;
  }

  @Test
  void notifiesTheCompletedRequestsTheApiNeverConfirmed() {
    UUID first = completed(24, false);
    UUID second = completed(24, false);

    assertEquals(2, notifier.notifyPending());

    assertNotNull(requests.findById(first).orElseThrow().getApiNotifiedAt());
    assertNotNull(requests.findById(second).orElseThrow().getApiNotifiedAt());
    var calls = fakeApiCompletions();
    assertEquals(2, calls.size());
    assertEquals(SERVICE_KEY, calls.get(0).serviceKey());

    // Já confirmados: a próxima rodada não chama a API
    resetFakeApi();
    assertEquals(0, notifier.notifyPending());
    assertEquals(0, fakeApiCalls().size());
  }

  @Test
  void stopsAtTheFirstFailureAndTriesAgainNextTime() {
    UUID first = completed(24, false);
    UUID second = completed(24, false);
    fakeApiCompleteStatus(503);

    assertEquals(0, notifier.notifyPending());

    // Com a API fora do ar, só as chamadas de sondagem (aqui, os dois pedidos), nunca uma rodada inteira
    assertEquals(2, fakeApiCompletions().size());
    assertNull(requests.findById(first).orElseThrow().getApiNotifiedAt());
    assertNull(requests.findById(second).orElseThrow().getApiNotifiedAt());

    resetFakeApi();
    assertEquals(2, notifier.notifyPending());
  }

  @Test
  void aRequestTheApiRefusesDoesNotBlockTheOnesAfterIt() {
    UUID refused = completed(24, false);
    UUID fine = completed(24, false);
    // O recusado é o mais antigo: antes, a rodada parava nele para sempre
    jdbc.update("update requests set completed_at = ? where id = ?", Timestamp.from(Instant.now().minusSeconds(900)), refused);
    fakeApiCompleteStatusFor(refused, 400);

    assertEquals(1, notifier.notifyPending());

    assertNull(requests.findById(refused).orElseThrow().getApiNotifiedAt());
    assertNotNull(requests.findById(fine).orElseThrow().getApiNotifiedAt());
    LogRequest postponed = requests.findById(refused).orElseThrow();
    assertEquals(1, postponed.getApiNotifyAttempts());
    assertNotNull(postponed.getApiNotifyAfter());

    // Adiado: a rodada seguinte nem chama a API para ele
    resetFakeApi();
    fakeApiCompleteStatusFor(refused, 400);
    assertEquals(0, notifier.notifyPending());
    assertEquals(0, fakeApiCalls().size());

    // Passada a espera, tenta de novo; com a API aceitando, conclui
    jdbc.update("update requests set api_notify_after = ? where id = ?", Timestamp.from(Instant.now().minusSeconds(1)), refused);
    resetFakeApi();
    assertEquals(1, notifier.notifyPending());
    assertNotNull(requests.findById(refused).orElseThrow().getApiNotifiedAt());
  }

  @Test
  void aWrongServiceKeyStopsTheRoundWithoutPostponingAnyRequest() {
    UUID first = completed(24, false);
    UUID second = completed(24, false);
    fakeApiCompleteStatus(401);

    assertEquals(0, notifier.notifyPending());

    // Uma chamada só, e nenhum pedido ficou adiado: corrigida a chave, a rodada seguinte já os notifica
    assertEquals(1, fakeApiCompletions().size());
    assertEquals(0, requests.findById(first).orElseThrow().getApiNotifyAttempts());
    assertNull(requests.findById(first).orElseThrow().getApiNotifyAfter());
    assertNull(requests.findById(second).orElseThrow().getApiNotifyAfter());

    resetFakeApi();
    assertEquals(2, notifier.notifyPending());
  }

  @Test
  void onlyPerRequestStatusesPostponeARequest() {
    for (int status : new int[] { 400, 409, 410, 413, 422 })
      assertTrue(ApiClient.refusesThisRequest(status), "" + status);
    for (int status : new int[] { 401, 403, 404, 405, 408, 429, 500, 503, -1 })
      assertFalse(ApiClient.refusesThisRequest(status), "" + status);
  }

  @Test
  void theScheduledTasksHaveMoreThanOneThread(@Autowired org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler scheduler) {
    assertTrue(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize() >= 2);
  }

  @Test
  void aRequestTheApiAnswersWithAServerErrorIsPostponedWhenOthersGetThrough() {
    UUID broken = completed(24, false);
    UUID fine = completed(24, false);
    jdbc.update("update requests set completed_at = ? where id = ?", Timestamp.from(Instant.now().minusSeconds(900)), broken);
    fakeApiCompleteStatusFor(broken, 500);

    // A API responde ao segundo pedido: o defeito é do primeiro, que sai da frente
    assertEquals(1, notifier.notifyPending());

    assertNotNull(requests.findById(fine).orElseThrow().getApiNotifiedAt());
    LogRequest postponed = requests.findById(broken).orElseThrow();
    assertNull(postponed.getApiNotifiedAt());
    assertTrue(postponed.getApiNotifyAfter().isAfter(Instant.now()));
  }

  @Test
  void aShortServerErrorOnEveryRequestIsTheApiAndNobodyIsPostponed() {
    UUID[] ids = { completed(24, false), completed(24, false), completed(24, false), completed(24, false) };
    fakeApiCompleteStatus(500);

    assertEquals(0, notifier.notifyPending());

    // Sonda só alguns pedidos e para; os sondados contam uma falha, mas ninguém é adiado ainda
    assertEquals(CompletionNotifier.PROBES_AFTER_SERVER_ERROR, fakeApiCompletions().size());
    for (UUID id : ids)
      assertNull(requests.findById(id).orElseThrow().getApiNotifyAfter());
    assertEquals(1, requests.findById(ids[0]).orElseThrow().getApiNotifyFailures());
    assertEquals(0, requests.findById(ids[3]).orElseThrow().getApiNotifyFailures());
    assertEquals(0, requests.findById(ids[0]).orElseThrow().getApiNotifyAttempts());
  }

  @Test
  void aShortOutageAfterASuccessInTheSameRoundPostponesNobody() {
    // O primeiro é atendido; a API cai (503) durante o resto da rodada: ninguém pode ser adiado por isso
    UUID first = completed(24, false);
    jdbc.update("update requests set completed_at = ? where id = ?", Timestamp.from(Instant.now().minusSeconds(900)), first);
    UUID[] others = { completed(24, false), completed(24, false), completed(24, false), completed(24, false), completed(24, false) };
    for (UUID id : others)
      fakeApiCompleteStatusFor(id, 503);

    assertEquals(1, notifier.notifyPending());

    // Parou depois de 3 sondagens seguidas (1 + 3 chamadas), e os 3 só contam uma falha
    assertEquals(1 + CompletionNotifier.PROBES_AFTER_SERVER_ERROR, fakeApiCompletions().size());
    for (UUID id : others) {
      assertNull(requests.findById(id).orElseThrow().getApiNotifyAfter());
      assertEquals(0, requests.findById(id).orElseThrow().getApiNotifyAttempts());
    }
    assertEquals(1, requests.findById(others[0]).orElseThrow().getApiNotifyFailures());
  }

  @Test
  void aRoundThatEndsWithoutAnAnswerStillCountsTheServerErrorsItAlreadyCollected() {
    // A e B dão 503; C não é atendido (401: um problema do conjunto, a rodada para). A tem 4 falhas e chega ao limite
    UUID a = completed(24, false);
    UUID b = completed(24, false);
    UUID c = completed(24, false);
    jdbc.update("update requests set completed_at = ? where id = ?", Timestamp.from(Instant.now().minusSeconds(900)), a);
    jdbc.update("update requests set completed_at = ? where id = ?", Timestamp.from(Instant.now().minusSeconds(800)), b);
    jdbc.update("update requests set api_notify_failures = ? where id = ?", CompletionNotifier.FAILURES_BEFORE_POSTPONING - 1, a);
    fakeApiCompleteStatusFor(a, 503);
    fakeApiCompleteStatusFor(b, 503);
    fakeApiCompleteStatusFor(c, 401);

    assertEquals(0, notifier.notifyPending());

    LogRequest first = requests.findById(a).orElseThrow();
    assertNotNull(first.getApiNotifyAfter());
    assertTrue(first.getApiNotifyAfter().isBefore(Instant.now().plus(java.time.Duration.ofMinutes(6))));
    // Sem a API atender ninguém não é defeito do pedido: o contador de adiamentos (que faz a espera crescer) não sobe
    assertEquals(0, first.getApiNotifyAttempts());
    assertEquals(0, first.getApiNotifyFailures());
    LogRequest second = requests.findById(b).orElseThrow();
    assertNull(second.getApiNotifyAfter());
    assertEquals(1, second.getApiNotifyFailures());
    // O que não foi atendido (C) não conta nada
    assertEquals(0, requests.findById(c).orElseThrow().getApiNotifyFailures());
  }

  @Test
  void manyRequestsThatAlwaysFailDoNotBlockTheOnesAfterThem() {
    // Os três mais antigos têm um defeito (500 sempre); o quarto está bom
    UUID[] broken = { completed(24, false), completed(24, false), completed(24, false) };
    for (int i = 0; i < broken.length; i++)
      jdbc.update("update requests set completed_at = ? where id = ?", Timestamp.from(Instant.now().minusSeconds(900 - i)), broken[i]);
    UUID fine = completed(24, false);
    for (UUID id : broken)
      fakeApiCompleteStatusFor(id, 500);

    // Nas primeiras rodadas a API parece fora do ar (ninguém é atendido) e eles só contam falhas
    for (int round = 1; round < CompletionNotifier.FAILURES_BEFORE_POSTPONING; round++) {
      assertEquals(0, notifier.notifyPending());
      assertNull(requests.findById(fine).orElseThrow().getApiNotifiedAt());
    }

    // Na falha de número N eles saem da frente, e a rodada seguinte chega ao quarto
    assertEquals(0, notifier.notifyPending());
    for (UUID id : broken)
      assertTrue(requests.findById(id).orElseThrow().getApiNotifyAfter().isAfter(Instant.now()));
    assertEquals(1, notifier.notifyPending());
    assertNotNull(requests.findById(fine).orElseThrow().getApiNotifiedAt());
    // A pausa é a de 5 minutos, e uma queda longa da API não faz a espera crescer
    LogRequest postponed = requests.findById(broken[0]).orElseThrow();
    assertEquals(0, postponed.getApiNotifyAttempts());
    assertEquals(0, postponed.getApiNotifyFailures());
    assertTrue(postponed.getApiNotifyAfter().isBefore(Instant.now().plus(java.time.Duration.ofMinutes(6))));
  }

  @Test
  void anySuccessStatusCountsAsConfirmed() {
    UUID id = completed(24, false);
    fakeApiCompleteStatus(200);

    assertEquals(1, notifier.notifyPending());
    assertNotNull(requests.findById(id).orElseThrow().getApiNotifiedAt());
  }

  @Test
  void backoffGrowsAndIsCapped() {
    assertEquals(java.time.Duration.ofMinutes(5), CompletionNotifier.backoff(0));
    assertEquals(java.time.Duration.ofMinutes(10), CompletionNotifier.backoff(1));
    assertEquals(java.time.Duration.ofMinutes(40), CompletionNotifier.backoff(3));
    assertEquals(CompletionNotifier.MAX_BACKOFF, CompletionNotifier.backoff(50));
    assertEquals(java.time.Duration.ofMinutes(5), CompletionNotifier.backoff(-1));
  }

  @Test
  void ignoresPendingRequestsAlreadyNotifiedAndOnesTheApiAlreadyDropped() {
    UUID pending = requests.save(new LogRequest(UUID.randomUUID(), 3L, 99L, today, today, Instant.now(), Instant.now().plusSeconds(3600)))
        .getId();
    UUID notified = completed(24, true);
    // Venceu há mais de um dia: a API já apagou o pedido dela
    UUID dropped = completed(-30, false);

    assertEquals(0, notifier.notifyPending());

    assertEquals(0, fakeApiCalls().size());
    assertNull(requests.findById(pending).orElseThrow().getApiNotifiedAt());
    assertNull(requests.findById(dropped).orElseThrow().getApiNotifiedAt());
    assertNotNull(requests.findById(notified).orElseThrow().getApiNotifiedAt());
  }
}
