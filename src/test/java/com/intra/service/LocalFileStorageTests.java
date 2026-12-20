package com.intra.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalFileStorageTests {

  @TempDir
  Path dir;

  private static InputStream of(String text) {
    return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  void putsAndDeletesAndRemovesTheEmptyFolders() throws IOException {
    LocalFileStorage storage = new LocalFileStorage(dir.toString());

    storage.put("abc/up1/2026-12-01.log", of("hello"));
    storage.put("abc/up1/2026-12-02.log", of("world"));
    storage.put("abc/up2/2026-12-01.log", of("other upload"));
    assertEquals("hello", Files.readString(dir.resolve("abc/up1/2026-12-01.log")));

    storage.delete("abc/up1/2026-12-01.log");
    assertTrue(Files.exists(dir.resolve("abc/up1")));
    storage.delete("abc/up1/2026-12-02.log");
    // A pasta do envio some, a do pedido fica enquanto houver outro envio
    assertFalse(Files.exists(dir.resolve("abc/up1")));
    assertEquals("other upload", Files.readString(dir.resolve("abc/up2/2026-12-01.log")));

    storage.delete("abc/up2/2026-12-01.log");
    assertFalse(Files.exists(dir.resolve("abc")));
    // A pasta de armazenamento e a dos temporários nunca são apagadas
    assertTrue(Files.exists(dir.resolve(".tmp")));

    // Apagar o que não existe não é erro
    storage.delete("abc/up2/2026-12-01.log");
  }

  @Test
  void putReplacesAndLeavesNoTemporaryFile() throws IOException {
    LocalFileStorage storage = new LocalFileStorage(dir.toString());

    storage.put("abc/up/2026-12-01.log", of("one"));
    storage.put("abc/up/2026-12-01.log", of("two"));

    assertEquals("two", Files.readString(dir.resolve("abc/up/2026-12-01.log")));
    try (Stream<Path> children = Files.list(dir.resolve("abc/up"))) {
      assertEquals(1, children.count());
    }
    try (Stream<Path> children = Files.list(dir.resolve(".tmp"))) {
      assertEquals(0, children.count());
    }
  }

  @Test
  void aFailedWriteLeavesNothingBehind() throws IOException {
    LocalFileStorage storage = new LocalFileStorage(dir.toString());
    InputStream broken = new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("boom");
      }
    };

    assertThrows(IOException.class, () -> storage.put("abc/up/2026-12-01.log", broken));

    assertFalse(Files.exists(dir.resolve("abc")));
    try (Stream<Path> children = Files.list(dir.resolve(".tmp"))) {
      assertEquals(0, children.count());
    }
  }

  @Test
  void refusesKeysThatEscapeTheStorageFolder() throws IOException {
    LocalFileStorage storage = new LocalFileStorage(dir.resolve("root").toString());

    for (String key : new String[] { "../outside.log", "abc/../../outside.log", "/etc/passwd", "", " ", "file-in-root.log", ".", "..", ".tmp/upload-x.tmp", ".tmp/../.tmp/x" }) {
      assertThrows(IllegalArgumentException.class, () -> storage.put(key, of("x")), key);
      assertThrows(IllegalArgumentException.class, () -> storage.delete(key), key);
    }
    assertFalse(Files.exists(dir.resolve("outside.log")));
  }

  @Test
  void putWorksWhenTheRequestFolderIsRemovedConcurrently() throws Exception {
    LocalFileStorage storage = new LocalFileStorage(dir.toString());
    java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
    // Outra thread apaga e recria a pasta do pedido sem parar, como a limpeza de um envio perdedor faria
    Thread deleter = new Thread(() -> {
      while (!stop.get()) {
        try {
          storage.put("abc/other/2026-12-01.log", of("x"));
          storage.delete("abc/other/2026-12-01.log");
        } catch (IOException e) {
          // a corrida que este teste provoca pode falhar aqui; o que importa é o put da outra thread
        }
      }
    });
    deleter.start();
    try {
      for (int i = 0; i < 200; i++) {
        storage.put("abc/up" + i + "/2026-12-01.log", of("content"));
        assertEquals("content", Files.readString(dir.resolve("abc/up" + i + "/2026-12-01.log")));
      }
    } finally {
      stop.set(true);
      deleter.join();
    }
  }

  @Test
  void removesOnlyTheStaleTemporaryFiles() throws Exception {
    LocalFileStorage storage = new LocalFileStorage(dir.toString());
    Path old = Files.createTempFile(dir.resolve(".tmp"), "upload-", ".tmp");
    Path fresh = Files.createTempFile(dir.resolve(".tmp"), "upload-", ".tmp");
    Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(3 * 86400)));

    storage.removeStaleTemporaryFiles(java.time.Instant.now().minusSeconds(86400));

    assertFalse(Files.exists(old));
    assertTrue(Files.exists(fresh));
  }

  @Test
  void listsOnlyOldStoredFilesAndNotTheTemporaryOnes() throws Exception {
    LocalFileStorage storage = new LocalFileStorage(dir.toString());
    storage.put("abc/up/2026-12-01.log", of("old"));
    storage.put("abc/up/2026-12-02.log", of("new"));
    Files.setLastModifiedTime(dir.resolve("abc/up/2026-12-01.log"),
        java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(3 * 86400)));
    Path temp = Files.createTempFile(dir.resolve(".tmp"), "upload-", ".tmp");
    Files.setLastModifiedTime(temp, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(3 * 86400)));

    assertEquals(java.util.List.of("abc/up/2026-12-01.log"), keysOlderThan(storage, 86400, 100));
    assertEquals(0, keysOlderThan(storage, 10 * 86400, 100).size());
  }

  private static java.util.List<String> keysOlderThan(LocalFileStorage storage, long secondsAgo, int batch) throws Exception {
    java.util.List<String> keys = new java.util.ArrayList<>();
    storage.forEachKeyBatchOlderThan(java.time.Instant.now().minusSeconds(secondsAgo), batch, keys::addAll);

    return keys;
  }

  @Test
  void cleaningTemporaryFilesWithoutTheTemporaryFolderDoesNotFail() throws Exception {
    LocalFileStorage storage = new LocalFileStorage(dir.toString());
    Files.delete(dir.resolve(".tmp"));

    storage.removeStaleTemporaryFiles(java.time.Instant.now());
  }

  @Test
  void deliversEveryOldFileInBatchesWithoutALimit() throws Exception {
    LocalFileStorage storage = new LocalFileStorage(dir.toString());
    for (int i = 0; i < 5; i++) {
      storage.put("abc/up/2026-12-0" + (i + 1) + ".log", of("x"));
      Files.setLastModifiedTime(dir.resolve("abc/up/2026-12-0" + (i + 1) + ".log"),
          java.nio.file.attribute.FileTime.from(java.time.Instant.now().minusSeconds(3 * 86400)));
    }

    java.util.List<Integer> sizes = new java.util.ArrayList<>();
    storage.forEachKeyBatchOlderThan(java.time.Instant.now().minusSeconds(86400), 2, batch -> sizes.add(batch.size()));

    // Os 5 chegam, em lotes de 2, 2 e 1: nenhum fica de fora
    assertEquals(java.util.List.of(2, 2, 1), sizes);
  }
}
