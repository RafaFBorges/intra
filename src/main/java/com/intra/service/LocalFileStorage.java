package com.intra.service;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

// Guarda os arquivos numa pasta do disco (STORAGE_DIR). Em hospedagem com disco efêmero (Render sem disco persistente) eles somem
// no deploy: para produção, use um disco persistente ou outra implementação de FileStorage
@Component
public class LocalFileStorage implements FileStorage {

  // Pasta dos arquivos temporários, dentro da pasta de armazenamento (mesmo disco, então o move é atômico). Nunca é apagada, então
  // uma limpeza concorrente não a tira de baixo de uma gravação, e os restos de uma queda ficam todos num lugar só
  static final String TEMP_DIR = ".tmp";
  private static final int MOVE_ATTEMPTS = 5;

  private final Path root;
  private final Path temp;

  public LocalFileStorage(@Value("${intra.storage-dir:./storage}") String dir) throws IOException {
    this.root = Path.of(dir).toAbsolutePath().normalize();
    this.temp = root.resolve(TEMP_DIR);
    Files.createDirectories(temp);
  }

  // Grava num arquivo temporário e só então move: quem lê nunca vê um arquivo pela metade
  @Override
  public void put(String key, InputStream data) throws IOException {
    Path target = resolve(key);

    // Recria a pasta dos temporários se alguém a apagou (o disco foi restaurado, limpeza manual): não pode derrubar o envio
    Files.createDirectories(temp);
    Path file = Files.createTempFile(temp, "upload-", ".tmp");
    try {
      Files.copy(data, file, StandardCopyOption.REPLACE_EXISTING);
      move(file, target);
    } catch (IOException | RuntimeException e) {
      // O move cria as pastas do pedido e do envio antes de mover: se falhou, não deixa pastas vazias para trás
      pruneEmptyFolders(target.getParent());
      throw e;
    } finally {
      Files.deleteIfExists(file);
    }
  }

  @Override
  public InputStream open(String key) throws IOException {
    return Files.newInputStream(resolve(key));
  }

  // Uma limpeza concorrente pode apagar a pasta do pedido (vazia) entre criá-la e mover o arquivo para ela, e dois envios do mesmo
  // pedido ao mesmo tempo podem fazer isso um ao outro mais de uma vez: tenta algumas vezes. O que não é essa corrida falha de vez
  private static void move(Path file, Path target) throws IOException {
    for (int attempt = 1;; attempt++) {
      try {
        Files.createDirectories(target.getParent());
        Files.move(file, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return;
      } catch (NoSuchFileException e) {
        // Se o que sumiu foi o próprio temporário, não há o que tentar de novo
        if (!Files.exists(file) || attempt >= MOVE_ATTEMPTS)
          throw e;
      }
    }
  }

  @Override
  public void delete(String key) throws IOException {
    Path target = resolve(key);
    Files.deleteIfExists(target);

    // As pastas do envio e do pedido somem junto com o último arquivo
    pruneEmptyFolders(target.getParent());
  }

  private void pruneEmptyFolders(Path from) {
    for (Path folder = from; folder != null && !folder.equals(root) && folder.startsWith(root); folder = folder.getParent()) {
      try {
        Files.deleteIfExists(folder);
      } catch (IOException e) {
        // não está vazia (ou não dá para apagar agora): para aqui
        return;
      }
    }
  }

  @Override
  public void removeStaleTemporaryFiles(Instant olderThan) throws IOException {
    // Se alguém apagou a pasta, não há o que limpar (e ela volta no próximo put)
    if (!Files.isDirectory(temp))
      return;

    try (DirectoryStream<Path> files = Files.newDirectoryStream(temp)) {
      for (Path file : files) {
        // Um erro num arquivo (um envio que acabou de apagar o próprio temporário) não pode pular os outros
        try {
          if (Files.isRegularFile(file) && Files.getLastModifiedTime(file).toInstant().isBefore(olderThan))
            Files.deleteIfExists(file);
        } catch (IOException e) {
          // o arquivo sumiu ou não pôde ser apagado agora; a próxima rodada vê de novo
        }
      }
    }
  }

  @Override
  public void forEachKeyBatchOlderThan(Instant olderThan, int batchSize, Consumer<List<String>> visitor) throws IOException {
    List<String> batch = new ArrayList<>();
    Files.walkFileTree(root, new SimpleFileVisitor<>() {
      @Override
      public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
        // Os temporários têm a limpeza própria
        return dir.equals(temp) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
        if (attrs.isRegularFile() && attrs.lastModifiedTime().toInstant().isBefore(olderThan)) {
          batch.add(root.relativize(file).toString().replace(File.separatorChar, '/'));
          if (batch.size() >= batchSize) {
            visitor.accept(List.copyOf(batch));
            batch.clear();
          }
        }

        return FileVisitResult.CONTINUE;
      }

      @Override
      public FileVisitResult visitFileFailed(Path file, IOException e) {
        return FileVisitResult.CONTINUE;
      }
    });

    if (!batch.isEmpty())
      visitor.accept(List.copyOf(batch));
  }

  // Defesa extra: as chaves já são montadas pelo intra, mas nenhuma pode sair da pasta de armazenamento nem cair na dos temporários
  Path resolve(String key) {
    Path path = root.resolve(key).normalize();
    if (key.isBlank() || !path.startsWith(root) || path.equals(root) || path.startsWith(temp) || path.getParent().equals(root))
      throw new IllegalArgumentException("Invalid storage key");

    return path;
  }
}
