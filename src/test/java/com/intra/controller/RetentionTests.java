package com.intra.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
import com.intra.persistence.LogRequestPersistence;
import com.intra.persistence.RequestFilePersistence;
import com.intra.service.FileStorage;
import com.intra.service.LogRequest;
import com.intra.service.Retention;
import com.intra.service.RequestFile;

@SpringBootTest
class RetentionTests extends IntraTestBase {

  @Autowired
  private Retention retention;

  @Autowired
  private LogRequestPersistence requests;

  @Autowired
  private RequestFilePersistence files;

  @Autowired
  private FileStorage storage;

  @Autowired
  private JdbcTemplate jdbc;

  private final LocalDate today = LocalDate.now(ZoneOffset.UTC);

  // Um pedido que existe (o pedido é gravado antes dos arquivos): os órfãos destes testes pertencem a ele, como numa queda no meio do envio
  private UUID owner;

  @BeforeEach
  void clean() {
    files.deleteAll();
    requests.deleteAll();
    owner = UUID.randomUUID();
    requests.save(new LogRequest(owner, 3L, 99L, today.minusDays(5), today.minusDays(4), Instant.now().minus(1, ChronoUnit.DAYS),
        Instant.now().plus(29, ChronoUnit.DAYS)));
  }

  // Um pedido concluído há completedDaysAgo dias, com um arquivo gravado
  private UUID completed(double completedDaysAgo) throws IOException {
    UUID id = UUID.randomUUID();
    Instant created = Instant.now().minus(10, ChronoUnit.DAYS);
    requests.save(new LogRequest(id, 3L, 99L, today.minusDays(5), today.minusDays(4), created, created.plus(30, ChronoUnit.DAYS)));
    Instant at = Instant.now().minusSeconds((long) (completedDaysAgo * 86400));
    jdbc.update("update requests set status = 'COMPLETED', file_count = 1, completed_at = ? where id = ?",
        java.sql.Timestamp.from(at), id);

    RequestFile file = new RequestFile(id, UUID.randomUUID(), today.minusDays(4) + ".log", 1, at);
    storage.put(file.key(), new ByteArrayInputStream("x".getBytes()));
    files.save(file);

    return id;
  }

  private static Path path(UUID id) {
    return STORAGE.resolve(id.toString());
  }

  @Test
  void removesFilesPastTheRetentionAndKeepsTheRecentOnes() throws Exception {
    UUID old = completed(8);
    UUID recent = completed(6);

    retention.purge();

    assertEquals(0, files.findByRequestId(old).size());
    assertFalse(Files.exists(path(old)));
    // O registro do pedido fica (o histórico), só os arquivos saem
    assertTrue(requests.findById(old).isPresent());

    assertEquals(1, files.findByRequestId(recent).size());
    assertTrue(Files.exists(STORAGE.resolve(files.findByRequestId(recent).get(0).key())));
  }

  @Test
  void dropsUnansweredRequestsOnlyTwoDaysAfterTheyExpire() {
    Instant now = Instant.now();
    UUID longGone = requests.save(new LogRequest(UUID.randomUUID(), 3L, 99L, today, today, now.minus(5, ChronoUnit.DAYS),
        now.minus(3, ChronoUnit.DAYS))).getId();
    // Venceu há um dia e dez segundos: um arquivo gravado logo depois do vencimento ainda não é órfão, então o pedido tem que ficar
    UUID stillOwnsLateFile = requests.save(new LogRequest(UUID.randomUUID(), 3L, 99L, today, today, now.minus(3, ChronoUnit.DAYS),
        now.minus(1, ChronoUnit.DAYS).minusSeconds(10))).getId();
    UUID justExpired = requests.save(new LogRequest(UUID.randomUUID(), 3L, 99L, today, today, now.minus(2, ChronoUnit.DAYS),
        now.minus(1, ChronoUnit.HOURS))).getId();
    UUID waiting = requests.save(new LogRequest(UUID.randomUUID(), 3L, 99L, today, today, now, now.plus(1, ChronoUnit.DAYS))).getId();

    retention.purge();

    assertFalse(requests.existsById(longGone));
    assertTrue(requests.existsById(stillOwnsLateFile));
    assertTrue(requests.existsById(justExpired));
    assertTrue(requests.existsById(waiting));
  }

  @Test
  void anAlreadyMissingFileDoesNotStopTheCleanup() throws Exception {
    UUID id = completed(9);
    storage.delete(files.findByRequestId(id).get(0).key());

    retention.purge();

    assertEquals(0, files.findByRequestId(id).size());
  }

  @Test
  void removesStaleTemporaryFilesOnlyWhenOld() throws Exception {
    Path temp = STORAGE.resolve(".tmp");
    Path old = Files.createTempFile(temp, "upload-", ".tmp");
    Path fresh = Files.createTempFile(temp, "upload-", ".tmp");
    Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.from(Instant.now().minus(2, ChronoUnit.DAYS)));

    retention.purge();

    assertFalse(Files.exists(old));
    assertTrue(Files.exists(fresh));
    Files.deleteIfExists(fresh);
  }

  @Test
  void removesStoredFilesThatHaveNoRecordOnlyWhenOld() throws Exception {
    UUID known = completed(1);
    String knownKey = files.findByRequestId(known).get(0).key();
    String oldOrphan = owner + "/" + UUID.randomUUID() + "/" + today + ".log";
    String freshOrphan = owner + "/" + UUID.randomUUID() + "/" + today + ".log";
    storage.put(oldOrphan, new ByteArrayInputStream("x".getBytes()));
    storage.put(freshOrphan, new ByteArrayInputStream("x".getBytes()));
    Files.setLastModifiedTime(STORAGE.resolve(oldOrphan), java.nio.file.attribute.FileTime.from(Instant.now().minus(2, ChronoUnit.DAYS)));
    // O arquivo que tem linha também é antigo: não pode ser tocado
    Files.setLastModifiedTime(STORAGE.resolve(knownKey), java.nio.file.attribute.FileTime.from(Instant.now().minus(3, ChronoUnit.DAYS)));

    retention.purge();

    assertFalse(Files.exists(STORAGE.resolve(oldOrphan)));
    assertTrue(Files.exists(STORAGE.resolve(freshOrphan)));
    assertTrue(Files.exists(STORAGE.resolve(knownKey)));
    assertEquals(1, files.findByRequestId(known).size());
    storage.delete(freshOrphan);
  }

  @Test
  void orphanSweepReachesOrphansBehindManyHealthyOldFiles() throws IOException {
    // Mais arquivos antigos e saudáveis (com linha) do que cabem num lote, e um órfão no meio deles
    UUID id = UUID.randomUUID();
    Instant created = Instant.now().minus(10, ChronoUnit.DAYS);
    requests.save(new LogRequest(id, 3L, 99L, today.minusDays(5), today.minusDays(4), created, created.plus(30, ChronoUnit.DAYS)));
    java.util.List<RequestFile> rows = new java.util.ArrayList<>();
    for (int i = 0; i < 620; i++) {
      RequestFile row = new RequestFile(id, UUID.randomUUID(), LocalDate.parse("2020-01-01").plusDays(i) + ".log", 1, Instant.now());
      rows.add(row);
      storage.put(row.key(), new ByteArrayInputStream("x".getBytes()));
      Files.setLastModifiedTime(STORAGE.resolve(row.key()), java.nio.file.attribute.FileTime.from(Instant.now().minus(3, ChronoUnit.DAYS)));
    }
    files.saveAll(rows);
    java.util.List<String> orphans = new java.util.ArrayList<>();
    for (int i = 0; i < 3; i++) {
      String orphan = owner + "/" + UUID.randomUUID() + "/" + today + ".log";
      storage.put(orphan, new ByteArrayInputStream("x".getBytes()));
      Files.setLastModifiedTime(STORAGE.resolve(orphan), java.nio.file.attribute.FileTime.from(Instant.now().minus(3, ChronoUnit.DAYS)));
      orphans.add(orphan);
    }

    retention.purge();

    for (String orphan : orphans)
      assertFalse(Files.exists(STORAGE.resolve(orphan)));
    // Nenhum dos 620 com linha foi tocado
    for (RequestFile row : rows)
      assertTrue(Files.exists(STORAGE.resolve(row.key())));
    assertEquals(620, files.count());

    for (RequestFile row : rows)
      storage.delete(row.key());
  }

  @Test
  void orphanSweepNeverTouchesFilesThatAreNotFromIntra() throws IOException {
    // STORAGE_DIR compartilhada com outra coisa: só o formato <pedido>/<envio>/AAAA-MM-DD.log é nosso
    java.util.List<String> foreign = java.util.List.of("backups/db.dump", "x/y/notes.txt", UUID.randomUUID() + "/readme.log",
        UUID.randomUUID() + "/" + UUID.randomUUID() + "/2026-12-01.log.bak", "ABCDEF12-0000-0000-0000-000000000000/" + UUID.randomUUID() + "/2026-12-01.log");
    for (String key : foreign) {
      Path file = STORAGE.resolve(key);
      Files.createDirectories(file.getParent());
      Files.writeString(file, "do not touch");
      Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.from(Instant.now().minus(30, ChronoUnit.DAYS)));
    }
    // O banco tem ao menos um arquivo conhecido (senão a válvula de segurança não apaga nada)
    completed(1);
    String ours = owner + "/" + UUID.randomUUID() + "/" + today + ".log";
    storage.put(ours, new ByteArrayInputStream("x".getBytes()));
    Files.setLastModifiedTime(STORAGE.resolve(ours), java.nio.file.attribute.FileTime.from(Instant.now().minus(30, ChronoUnit.DAYS)));

    retention.purge();

    for (String key : foreign)
      assertTrue(Files.exists(STORAGE.resolve(key)), key);
    assertFalse(Files.exists(STORAGE.resolve(ours)));

    for (String key : foreign)
      deleteQuietly(STORAGE.resolve(key));
  }

  private static void deleteQuietly(Path file) throws IOException {
    Files.deleteIfExists(file);
    for (Path dir = file.getParent(); !dir.equals(STORAGE); dir = dir.getParent()) {
      try {
        Files.deleteIfExists(dir);
      } catch (java.nio.file.DirectoryNotEmptyException e) {
        return;
      }
    }
  }

  private java.util.List<String> oldOrphans(int count) throws IOException {
    java.util.List<String> keys = new java.util.ArrayList<>();
    for (int i = 0; i < count; i++) {
      String orphan = owner + "/" + UUID.randomUUID() + "/" + today + ".log";
      storage.put(orphan, new ByteArrayInputStream("x".getBytes()));
      Files.setLastModifiedTime(STORAGE.resolve(orphan), java.nio.file.attribute.FileTime.from(Instant.now().minus(3, ChronoUnit.DAYS)));
      keys.add(orphan);
    }

    return keys;
  }

  private long storedFileCount() throws IOException {
    try (var all = Files.walk(STORAGE)) {
      return all.filter(Files::isRegularFile).filter(f -> !f.startsWith(STORAGE.resolve(".tmp"))).count();
    }
  }

  @Test
  void orphanSweepDoesNothingWhenTheDatabaseKnowsNoFilesAtAll() throws IOException {
    // Banco vazio (ou restaurado de um backup antigo) com o armazenamento cheio: nada pode ser apagado
    oldOrphans(5);
    long before = storedFileCount();

    retention.purge();

    assertEquals(before, storedFileCount());
  }

  @Test
  void orphanSweepStillWorksAfterEveryFileWasPurged() throws IOException {
    // Todos os arquivos já foram purgados (o pedido concluído fica no histórico, com file_count > 0) e sobrou um órfão antigo
    UUID id = UUID.randomUUID();
    Instant created = Instant.now().minus(30, ChronoUnit.DAYS);
    requests.save(new LogRequest(id, 3L, 99L, today.minusDays(5), today.minusDays(4), created, created.plus(30, ChronoUnit.DAYS)));
    jdbc.update("update requests set status = 'COMPLETED', file_count = 2, completed_at = ? where id = ?",
        java.sql.Timestamp.from(Instant.now().minus(20, ChronoUnit.DAYS)), id);
    String orphan = oldOrphans(1).get(0);

    retention.purge();

    assertFalse(Files.exists(STORAGE.resolve(orphan)));
  }

  @Test
  void orphanSweepKeepsFilesOfRequestsTheDatabaseDoesNotKnow() throws IOException {
    // Restore parcial: o banco é de um backup antigo, os arquivos são de pedidos que ele nem conhece
    completed(1);
    String unknown = UUID.randomUUID() + "/" + UUID.randomUUID() + "/" + today + ".log";
    storage.put(unknown, new ByteArrayInputStream("x".getBytes()));
    Files.setLastModifiedTime(STORAGE.resolve(unknown), java.nio.file.attribute.FileTime.from(Instant.now().minus(3, ChronoUnit.DAYS)));
    String known = oldOrphans(1).get(0);

    retention.purge();

    assertTrue(Files.exists(STORAGE.resolve(unknown)));
    assertFalse(Files.exists(STORAGE.resolve(known)));
    storage.delete(unknown);
  }

  @Test
  void filesOfUnknownRequestsDoNotCountTowardTheOrphanLimit() throws IOException {
    // Mais arquivos de pedido desconhecido que o limite: eles ficam, mas não travam a limpeza dos órfãos legítimos
    completed(1);
    java.util.List<String> unknown = new java.util.ArrayList<>();
    for (int i = 0; i < 4; i++) {
      String key = UUID.randomUUID() + "/" + UUID.randomUUID() + "/" + today + ".log";
      storage.put(key, new ByteArrayInputStream("x".getBytes()));
      Files.setLastModifiedTime(STORAGE.resolve(key), java.nio.file.attribute.FileTime.from(Instant.now().minus(3, ChronoUnit.DAYS)));
      unknown.add(key);
    }
    java.util.List<String> legitimate = oldOrphans(2);

    new Retention(requests, files, storage, java.time.Clock.systemUTC(), 7, 3).purge();

    for (String key : legitimate)
      assertFalse(Files.exists(STORAGE.resolve(key)));
    for (String key : unknown) {
      assertTrue(Files.exists(STORAGE.resolve(key)));
      storage.delete(key);
    }
  }

  @Test
  void unansweredRequestsAreKeptWhileTheOrphanSweepCannotFinish() {
    UUID stale = UUID.randomUUID();
    requests.save(new LogRequest(stale, 3L, 99L, today.minusDays(5), today.minusDays(4), Instant.now().minus(10, ChronoUnit.DAYS),
        Instant.now().minus(3, ChronoUnit.DAYS)));
    FileStorage cannotList = new FileStorage() {
      @Override
      public void put(String key, java.io.InputStream data) {
      }

      @Override
      public java.io.InputStream open(String key) throws IOException {
        throw new java.nio.file.NoSuchFileException(key);
      }

      @Override
      public void delete(String key) {
      }

      @Override
      public void forEachKeyBatchOlderThan(Instant olderThan, int batchSize, java.util.function.Consumer<java.util.List<String>> visitor)
          throws IOException {
        throw new IOException("disk error");
      }
    };

    new Retention(requests, files, cannotList, java.time.Clock.systemUTC(), 7, 1000).purge();

    // Sem a varredura, apagar a linha deixaria os arquivos do pedido sem dono: o pedido fica para a próxima rodada
    assertTrue(requests.existsById(stale));

    retention.purge();
    assertFalse(requests.existsById(stale));
  }

  @Test
  void theOrphanLimitMustBePositive() {
    org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
        () -> new Retention(requests, files, storage, java.time.Clock.systemUTC(), 7, 0));
  }

  @Test
  void orphanSweepDoesNothingWhenThereAreMoreOrphansThanTheLimit() throws IOException {
    completed(1);
    oldOrphans(4);
    long before = storedFileCount();

    new Retention(requests, files, storage, java.time.Clock.systemUTC(), 7, 3).purge();
    assertEquals(before, storedFileCount());

    // Dentro do limite, apaga
    new Retention(requests, files, storage, java.time.Clock.systemUTC(), 7, 4).purge();
    assertEquals(before - 4, storedFileCount());
  }

  @Test
  void aFailingPhaseDoesNotSkipTheOthers() {
    // A fase dos arquivos vencidos falha (banco); os pedidos sem resposta vencidos há mais de 1 dia ainda têm que ser apagados
    UUID stale = UUID.randomUUID();
    Instant created = Instant.now().minus(10, ChronoUnit.DAYS);
    requests.save(new LogRequest(stale, 3L, 99L, today.minusDays(5), today.minusDays(4), created, Instant.now().minus(3, ChronoUnit.DAYS)));
    RequestFilePersistence broken = org.mockito.Mockito.mock(RequestFilePersistence.class);
    org.mockito.Mockito.when(broken.findOlderThan(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
        org.mockito.ArgumentMatchers.any())).thenThrow(new IllegalStateException("database timeout"));

    new Retention(requests, broken, storage, java.time.Clock.systemUTC(), 7, 1000).purge();

    assertFalse(requests.existsById(stale));
  }

  @Test
  void filesThatNeverDeleteDoNotBlockTheOnesAfterThem() {
    // Mais arquivos vencidos que falham do que cabem numa página, e um que apaga: ele tem que ser apagado mesmo assim
    UUID id = UUID.randomUUID();
    Instant created = Instant.now().minus(10, ChronoUnit.DAYS);
    requests.save(new LogRequest(id, 3L, 99L, today.minusDays(5), today.minusDays(4), created, created.plus(30, ChronoUnit.DAYS)));
    jdbc.update("update requests set status = 'COMPLETED', file_count = 1, completed_at = ? where id = ?",
        java.sql.Timestamp.from(Instant.now().minus(9, ChronoUnit.DAYS)), id);
    java.util.List<RequestFile> rows = new java.util.ArrayList<>();
    for (int i = 0; i < 520; i++)
      rows.add(new RequestFile(id, UUID.randomUUID(), LocalDate.parse("2020-01-01").plusDays(i) + ".log", 1, Instant.now()));
    files.saveAll(rows);
    RequestFile good = rows.stream().max(java.util.Comparator.comparing(RequestFile::getId)).orElseThrow();

    FileStorage failing = new FileStorage() {
      @Override
      public void put(String key, java.io.InputStream data) {
      }

      @Override
      public java.io.InputStream open(String key) throws IOException {
        throw new java.nio.file.NoSuchFileException(key);
      }

      @Override
      public void delete(String key) throws IOException {
        if (!key.equals(good.key()))
          throw new IOException("cannot delete");
      }
    };
    new Retention(requests, files, failing, java.time.Clock.systemUTC(), 7, 1000).purge();

    // Só o que apagou saiu; os 519 que falharam continuam, para a próxima rodada
    assertFalse(files.existsById(good.getId()));
    assertEquals(519, files.count());
  }
}
