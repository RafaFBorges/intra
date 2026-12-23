package com.intra.persistence;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

import com.intra.service.LogRequest;

public interface LogRequestPersistence extends JpaRepository<LogRequest, UUID> {

  // Os mais recentes primeiro; o teto evita devolver o histórico inteiro
  List<LogRequest> findTop100ByOrderByCreatedAtDesc();

  // Conclui o pedido só se ele ainda está pendente e não venceu: de dois envios ao mesmo tempo, só um conclui (devolve 1; o outro, 0).
  // O aviso de erro de leitura some: o pedido foi respondido de verdade
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query("update LogRequest r set r.status = com.intra.service.LogRequest.Status.COMPLETED, r.fileCount = :fileCount, r.completedAt = :now, "
      + "r.readErrorCode = null, r.readErrorAt = null where r.id = :id and r.status = com.intra.service.LogRequest.Status.PENDING and r.expiresAt > :now")
  int complete(UUID id, int fileCount, Instant now);

  // Guarda o último erro de leitura avisado pelo navegador, só enquanto o pedido está pendente e não venceu (devolve 0 se não está)
  @Transactional
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query("update LogRequest r set r.readErrorCode = :code, r.readErrorAt = :now "
      + "where r.id = :id and r.status = com.intra.service.LogRequest.Status.PENDING and r.expiresAt > :now")
  int reportReadError(UUID id, LogRequest.ReadError code, Instant now);

  // Já chegou algum arquivo a este banco? (os pedidos concluídos ficam no histórico depois da purga dos arquivos)
  boolean existsByStatusAndFileCountGreaterThan(LogRequest.Status status, int fileCount);

  // Pedidos que ninguém atendeu e já venceram antes de cutoff (não têm arquivos)
  @Transactional
  @Modifying
  @Query("delete from LogRequest r where r.status = com.intra.service.LogRequest.Status.PENDING and r.expiresAt < :cutoff")
  int deleteUnansweredExpiredBefore(Instant cutoff);

  // Pedidos concluídos aqui que a API ainda não confirmou, os mais antigos primeiro. Só os que a API ainda pode ter (expiresAt > cutoff:
  // depois disso ela já apagou o pedido dela) e que não estão adiados por uma recusa
  @Query("select r from LogRequest r where r.status = com.intra.service.LogRequest.Status.COMPLETED and r.apiNotifiedAt is null "
      + "and r.expiresAt > :cutoff and (r.apiNotifyAfter is null or r.apiNotifyAfter <= :now) order by r.completedAt asc")
  List<LogRequest> findUnconfirmed(Instant cutoff, Instant now, Pageable limit);

  // A API respondeu 5xx a este pedido: conta a falha sem adiar ainda
  @Transactional
  @Modifying
  @Query("update LogRequest r set r.apiNotifyFailures = r.apiNotifyFailures + 1 where r.id = :id and r.apiNotifiedAt is null")
  int recordNoticeFailure(UUID id);

  // A API recusou o aviso deste pedido: tenta de novo só depois de "after"
  @Transactional
  @Modifying
  @Query("update LogRequest r set r.apiNotifyAttempts = r.apiNotifyAttempts + 1, r.apiNotifyFailures = 0, r.apiNotifyAfter = :after "
      + "where r.id = :id and r.apiNotifiedAt is null")
  int postponeNotice(UUID id, Instant after);

  // Falhas seguidas sem que a API atendesse ninguém: pode ser a API e não o pedido, então espera curta e sem subir o contador de adiamentos
  @Transactional
  @Modifying
  @Query("update LogRequest r set r.apiNotifyFailures = 0, r.apiNotifyAfter = :after where r.id = :id and r.apiNotifiedAt is null")
  int pauseNotice(UUID id, Instant after);

  @Transactional
  @Modifying
  @Query("update LogRequest r set r.apiNotifiedAt = :now where r.id = :id and r.apiNotifiedAt is null")
  int markNotified(UUID id, Instant now);
}
