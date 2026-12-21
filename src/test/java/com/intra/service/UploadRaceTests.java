package com.intra.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import com.intra.IntraTestBase;
import com.intra.persistence.AuditPersistence;
import com.intra.persistence.LogRequestPersistence;
import com.intra.persistence.RequestFilePersistence;

// Dois envios do mesmo pedido ao mesmo tempo (duplo clique, rede instável): o que ganha tem que ficar inteiro
@SpringBootTest
class UploadRaceTests extends IntraTestBase {

  @FunctionalInterface
  private interface Hook {
    void run() throws IOException;
  }

  // Armazenamento em memória; o gancho roda dentro do primeiro put, quando o outro envio chega
  private static final class MemoryStorage implements FileStorage {
    final Map<String, String> content = new ConcurrentHashMap<>();
    Hook onFirstPut;

    @Override
    public void put(String key, InputStream data) throws IOException {
      Hook hook = onFirstPut;
      onFirstPut = null;
      if (hook != null)
        hook.run();
      content.put(key, new String(data.readAllBytes(), StandardCharsets.UTF_8));
    }

    @Override
    public InputStream open(String key) throws IOException {
      String text = content.get(key);
      if (text == null)
        throw new java.nio.file.NoSuchFileException(key);

      return new java.io.ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void delete(String key) {
      content.remove(key);
    }
  }

  @Autowired
  private LogRequestPersistence requests;

  @Autowired
  private RequestFilePersistence files;

  @Autowired
  private AuditPersistence audit;

  @Autowired
  private TransactionTemplate tx;

  private final LocalDate today = LocalDate.now(ZoneOffset.UTC);
  private LogRequest request;

  @BeforeEach
  void setUp() {
    files.deleteAll();
    requests.deleteAll();
    audit.deleteAll();
    resetFakeApi();
    request = requests.save(new LogRequest(UUID.randomUUID(), 3L, 99L, today.minusDays(3), today.minusDays(1), Instant.now(),
        Instant.now().plusSeconds(3600)));
  }

  private static IncomingFile file(String name, String content) {
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);

    return new IncomingFile(name, bytes.length, () -> new java.io.ByteArrayInputStream(bytes));
  }

  @Test
  void theLosingUploadNeverDeletesTheFilesOfTheWinner() {
    MemoryStorage storage = new MemoryStorage();
    UploadService service = new UploadService(requests, files, audit, storage, Clock.systemUTC(), tx);
    String name = today.minusDays(2) + ".log";

    // O envio A está gravando quando o B chega, grava o mesmo arquivo e conclui antes
    storage.onFirstPut = () -> service.receive(request.getId(), request.getId(), 3L, List.of(file(name, "do envio B")));

    RequestRefusedException refused = assertThrows(RequestRefusedException.class,
        () -> service.receive(request.getId(), request.getId(), 3L, List.of(file(name, "do envio A"))));

    assertEquals(409, refused.status().value());
    // O pedido ficou com o envio B, e o conteúdo dele continua no armazenamento
    var rows = files.findByRequestId(request.getId());
    assertEquals(1, rows.size());
    assertEquals("do envio B", storage.content.get(rows.get(0).key()));
    // O que o A gravou foi apagado; sobrou só o do B
    assertEquals(1, storage.content.size());
    assertFalse(storage.content.isEmpty());
  }

  @Test
  void theLosingUploadRemovesWhatItStored() {
    MemoryStorage storage = new MemoryStorage();
    UploadService service = new UploadService(requests, files, audit, storage, Clock.systemUTC(), tx);

    // O B responde "sem logs" e conclui antes; o A tinha gravado dois arquivos e tem que apagar os dois
    storage.onFirstPut = () -> service.receiveNoLogs(request.getId(), request.getId(), 3L);

    assertThrows(RequestRefusedException.class, () -> service.receive(request.getId(), request.getId(), 3L,
        List.of(file(today.minusDays(2) + ".log", "a"), file(today.minusDays(1) + ".log", "b"))));

    assertTrue(storage.content.isEmpty());
    assertEquals(0, files.count());
    assertEquals(0, requests.findById(request.getId()).orElseThrow().getFileCount());
  }

  private static final class MovableClock extends Clock {
    volatile Instant now = Instant.now();

    @Override
    public java.time.ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  @Test
  void aRequestThatExpiresWhileTheFilesAreBeingStoredIsRefusedAsExpired() {
    MemoryStorage storage = new MemoryStorage();
    MovableClock clock = new MovableClock();
    UploadService service = new UploadService(requests, files, audit, storage, clock, tx);
    // O pedido vence (daqui a 1 hora) enquanto o arquivo ainda está sendo gravado
    storage.onFirstPut = () -> clock.now = clock.now.plusSeconds(2 * 3600);

    RequestRefusedException refused = assertThrows(RequestRefusedException.class,
        () -> service.receive(request.getId(), request.getId(), 3L, List.of(file(today.minusDays(2) + ".log", "a"))));

    // 410 (venceu), não 409 (outro envio concluiu), e nada ficou gravado
    assertEquals(410, refused.status().value());
    assertTrue(storage.content.isEmpty());
    assertEquals(LogRequest.Status.PENDING, requests.findById(request.getId()).orElseThrow().getStatus());
  }

  // Executa a transação de verdade e depois falha: o commit aconteceu, só a confirmação se perdeu
  private TransactionTemplate commitThenLoseTheAck() {
    return new TransactionTemplate(tx.getTransactionManager()) {
      @Override
      public <T> T execute(org.springframework.transaction.support.TransactionCallback<T> action) {
        super.execute(action);
        throw new IllegalStateException("connection lost after commit");
      }
    };
  }

  @Test
  void aCommitWhoseAckWasLostDoesNotDeleteTheStoredFiles() {
    MemoryStorage storage = new MemoryStorage();
    UploadService service = new UploadService(requests, files, audit, storage, Clock.systemUTC(), commitThenLoseTheAck());

    // Para o cliente o envio deu certo: o commit aconteceu e a conclusão não pode ficar sem o conteúdo
    LogRequest result = service.receive(request.getId(), request.getId(), 3L, List.of(file(today.minusDays(2) + ".log", "a")));

    assertEquals(LogRequest.Status.COMPLETED, result.getStatus());
    var rows = files.findByRequestId(request.getId());
    assertEquals(1, rows.size());
    assertEquals("a", storage.content.get(rows.get(0).key()));
  }

  @Test
  void aNoLogsAnswerWhoseCommitAckWasLostIsStillASuccess() {
    UploadService service = new UploadService(requests, files, audit, new MemoryStorage(), Clock.systemUTC(), commitThenLoseTheAck());

    LogRequest result = service.receiveNoLogs(request.getId(), request.getId(), 3L);

    assertEquals(LogRequest.Status.COMPLETED, result.getStatus());
    assertEquals(0, result.getFileCount());
  }

  @Test
  void aTransactionThatNeverCommittedStillRemovesTheStoredFiles() {
    MemoryStorage storage = new MemoryStorage();
    TransactionTemplate failing = new TransactionTemplate(tx.getTransactionManager()) {
      @Override
      public <T> T execute(org.springframework.transaction.support.TransactionCallback<T> action) {
        throw new IllegalStateException("could not open the transaction");
      }
    };
    UploadService service = new UploadService(requests, files, audit, storage, Clock.systemUTC(), failing);

    assertThrows(IllegalStateException.class,
        () -> service.receive(request.getId(), request.getId(), 3L, List.of(file(today.minusDays(2) + ".log", "a"))));

    assertTrue(storage.content.isEmpty());
    assertEquals(0, files.count());
  }
}
