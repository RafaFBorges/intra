package com.intra.service;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.intra.persistence.LogRequestPersistence;
import com.intra.persistence.RequestFilePersistence;

// Limpeza periódica: apaga os arquivos que passaram da retenção e os pedidos que ninguém atendeu
@Component
public class Retention {

  static final int MAX_RETENTION_DAYS = 90;
  // A API apaga os pedidos dela um dia depois de vencidos. Aqui espera-se também o prazo de órfão: um envio iniciado antes do vencimento
  // pode gravar um arquivo depois dele e cair antes de concluir; esse arquivo só vira órfão (e só é apagado) um dia depois de gravado, e
  // o pedido tem que existir até lá, senão o arquivo ficaria sem dono para sempre
  static final Duration UNANSWERED_GRACE = Duration.ofDays(1);
  // Um envio dura segundos: um temporário com mais de um dia é resto de uma queda
  static final Duration STALE_TEMPORARY = Duration.ofDays(1);
  // Um arquivo gravado sem linha no banco há mais que isto é órfão: um envio leva segundos entre gravar e concluir
  static final Duration ORPHAN_AFTER = Duration.ofDays(1);
  private static final int BATCH = 500;
  // A purga de arquivos vencidos continua página a página até acabar ou até este tempo (a próxima rodada segue de onde parou, pois
  // ela recomeça pelo que ainda está vencido)
  static final Duration PURGE_BUDGET = Duration.ofMinutes(10);

  private static final Logger log = LoggerFactory.getLogger(Retention.class);

  private final LogRequestPersistence requests;
  private final RequestFilePersistence files;
  private final FileStorage storage;
  private final Clock clock;
  private final Duration retention;
  private final int maxOrphans;

  public Retention(LogRequestPersistence requests, RequestFilePersistence files, FileStorage storage, Clock clock,
      @Value("${intra.retention-days:7}") int retentionDays, @Value("${intra.max-orphans-per-run:1000}") int maxOrphans) {
    if (retentionDays < 1 || retentionDays > MAX_RETENTION_DAYS)
      throw new IllegalStateException("RETENTION_DAYS must be between 1 and " + MAX_RETENTION_DAYS);

    if (maxOrphans < 1)
      throw new IllegalStateException("MAX_ORPHANS_PER_RUN must be at least 1");

    this.requests = requests;
    this.files = files;
    this.storage = storage;
    this.clock = clock;
    this.retention = Duration.ofDays(retentionDays);
    this.maxOrphans = maxOrphans;
  }

  @Scheduled(initialDelayString = "PT1M", fixedDelayString = "PT1H")
  public void run() {
    try {
      purge();
    } catch (RuntimeException e) {
      // Uma falha não pode derrubar a agenda: a próxima rodada tenta de novo
      log.error("Retention cleanup failed", e);
    }
  }

  // Primeiro o conteúdo, depois a linha: se apagar do armazenamento falhar, a linha fica e a próxima rodada tenta de novo.
  // A lista é percorrida por id, em páginas: um arquivo que nunca apaga não trava os que vêm depois
  public void purge() {
    Instant now = clock.instant();

    // Cada fase é isolada: o erro de uma (banco fora do ar, disco com problema) não pode pular as outras
    int removed = phase("expired files", () -> removeExpiredFiles(now));

    boolean orphansClean = removeOrphans(now.minus(ORPHAN_AFTER));

    // Restos de gravações interrompidas (o processo caiu no meio de um envio)
    phase("stale temporary files", () -> {
      try {
        storage.removeStaleTemporaryFiles(now.minus(STALE_TEMPORARY));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      return 0;
    });

    // O pedido sem resposta só sai depois de a varredura de órfãos ter passado limpa: com a linha apagada, os arquivos que ele deixou não teriam
    // mais pedido e ficariam para sempre como "de um banco que o intra não conhece"
    int dropped = 0;
    if (orphansClean)
      dropped = phase("unanswered requests", () -> requests.deleteUnansweredExpiredBefore(now.minus(UNANSWERED_GRACE).minus(ORPHAN_AFTER)));
    else
      log.warn("Retention: unanswered requests are kept this round because the orphan sweep did not finish cleanly");
    if (removed > 0 || dropped > 0)
      log.info("Retention: removed {} files and {} unanswered requests", removed, dropped);
  }

  private int phase(String name, IntSupplier work) {
    try {
      return work.getAsInt();
    } catch (RuntimeException e) {
      log.error("Retention phase '{}' failed; the others still run", name, e);
      return 0;
    }
  }

  private int removeExpiredFiles(Instant now) {
    int removed = 0;
    int failed = 0;
    UUID after = new UUID(0, 0);
    long deadline = System.nanoTime() + PURGE_BUDGET.toNanos();
    while (System.nanoTime() < deadline) {
      List<RequestFile> expired = files.findOlderThan(now.minus(retention), after, PageRequest.of(0, BATCH));
      if (expired.isEmpty())
        break;

      for (RequestFile file : expired) {
        after = file.getId();
        try {
          storage.delete(file.key());
          files.deleteById(file.getId());
          removed++;
        } catch (IOException | RuntimeException e) {
          failed++;
          // Sem stack trace: um arquivo que nunca apaga repetiria o trace a cada hora (a causa completa fica em debug)
          log.warn("Could not remove file {} of request {}: {}", file.getName(), file.getRequestId(), e.toString());
          log.debug("Removal failure", e);
        }
      }
    }
    if (failed > 0)
      log.error("Retention: {} files past the retention could not be removed (they will be retried)", failed);

    return removed;
  }

  private static UUID requestIdOf(String key) {
    try {
      return UUID.fromString(key.substring(0, key.indexOf('/')));
    } catch (RuntimeException e) {
      return null;
    }
  }

  // Arquivos no armazenamento sem linha em request_files: o processo caiu entre gravar e concluir, ou apagar falhou depois de um envio
  // perdedor. Sem isto o conteúdo do usuário ficaria para sempre fora da retenção. O que tem linha nunca é tocado aqui.
  // A varredura passa por todos os arquivos antigos (a existência é checada por lote, numa consulta só) e apaga os órfãos depois
  // Devolve se a varredura terminou limpa: sem erro, sem a válvula de segurança e sem arquivo que não pôde ser apagado
  boolean removeOrphans(Instant olderThan) {
    try {
      // Órfão = chave do intra sem linha em request_files. A lista guarda só os de pedido conhecido e no máximo maxOrphans + 1 chaves: o
      // suficiente para apagar até o limite ou para saber que passou dele. Um storage com centenas de milhares de arquivos sem registro
      // (banco restaurado vazio) não cresce a memória
      List<String> orphans = new ArrayList<>();
      int[] counts = { 0, 0, 0 }; // examinados, órfãos de pedido conhecido, órfãos de pedido desconhecido
      storage.forEachKeyBatchOlderThan(olderThan, BATCH, batch -> {
        Set<String> known = new HashSet<>(files.findStorageKeysIn(batch));
        // Só o que tem o formato das chaves do intra: o resto da pasta (se STORAGE_DIR for compartilhada) não é nosso
        List<String> candidates = new ArrayList<>();
        for (String key : batch) {
          if (!RequestFile.isOwnKey(key))
            continue;
          counts[0]++;
          if (!known.contains(key))
            candidates.add(key);
        }
        if (candidates.isEmpty())
          return;

        // Um órfão cujo pedido nem existe no banco não é uma queda no meio de um envio (o pedido é gravado antes dos arquivos): é um banco
        // restaurado de um backup mais velho que o arquivo. Esses ficam e não entram na conta da válvula (poucos deles não podem travar a
        // limpeza dos órfãos legítimos). Uma consulta por lote, no máximo BATCH ids
        Set<UUID> knownRequests = new HashSet<>();
        requests.findAllById(candidates.stream().map(Retention::requestIdOf).filter(Objects::nonNull).distinct().toList())
            .forEach(r -> knownRequests.add(r.getId()));
        for (String key : candidates) {
          if (!knownRequests.contains(requestIdOf(key))) {
            counts[2]++;
            continue;
          }
          counts[1]++;
          if (orphans.size() <= maxOrphans)
            orphans.add(key);
        }
      });

      if (counts[2] > 0)
        log.error("Retention: {} old stored files belong to requests the database does not know; NOT removing them (a database restored "
            + "from an older backup?). Remove them by hand if they are really garbage", counts[2]);

      // Válvula de segurança: um banco restaurado de um backup antigo faria muitos arquivos parecerem órfãos. Muitos órfãos de uma vez, ou
      // órfãos num banco que nunca recebeu arquivo algum, são sinal disso e não de uma queda no meio de um envio: não apaga nada e avisa.
      // Um banco cujos arquivos já foram todos purgados NÃO é isso: os pedidos concluídos ficam no histórico, com file_count > 0
      boolean neverReceivedFiles = files.count() == 0 && !requests.existsByStatusAndFileCountGreaterThan(LogRequest.Status.COMPLETED, 0);
      if (counts[1] > 0 && (counts[1] > maxOrphans || neverReceivedFiles)) {
        log.error("Retention: {} of {} old stored files have no record in the database; NOT removing them (limit {} per run"
            + "{}). If the database was restored from a backup or recreated, keep them; otherwise raise MAX_ORPHANS_PER_RUN "
            + "or remove them by hand", counts[1], counts[0], maxOrphans,
            neverReceivedFiles ? ", and the database has no record of ever receiving a file" : "");
        return false;
      }

      int removed = 0;
      int failed = 0;
      for (String key : orphans) {
        try {
          storage.delete(key);
          removed++;
        } catch (IOException | RuntimeException e) {
          failed++;
          // Sem stack trace: até MAX_ORPHANS_PER_RUN traces por hora (a causa completa fica em debug)
          log.warn("Could not remove orphan file {}: {}", key, e.toString());
          log.debug("Orphan removal failure", e);
        }
      }
      if (removed > 0)
        log.warn("Retention: removed {} stored files that had no record", removed);

      return failed == 0;
    } catch (IOException | RuntimeException e) {
      log.warn("Could not sweep orphan files: {}", e.toString());
      log.debug("Orphan sweep failure", e);
      return false;
    }
  }
}
