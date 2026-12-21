package com.intra.service;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

// Onde os arquivos de log ficam. Hoje é uma pasta local (LocalFileStorage); trocar por outro armazenamento é implementar isto.
// A chave é sempre montada pelo intra (id do pedido + nome já validado), nunca vem do cliente
public interface FileStorage {

  // Grava ou substitui. Ou o arquivo inteiro fica gravado ou nenhum
  void put(String key, InputStream data) throws IOException;

  // Abre o conteúdo para leitura (quem chama fecha). Arquivo que não existe é NoSuchFileException
  InputStream open(String key) throws IOException;

  // Apaga se existir; apagar o que já não existe não é erro
  void delete(String key) throws IOException;

  // Apaga restos de gravações interrompidas (o processo caiu no meio de um put) mais antigos que o limite. Quem não usa arquivos
  // temporários não precisa fazer nada
  default void removeStaleTemporaryFiles(Instant olderThan) throws IOException {
  }

  // Entrega, em lotes de até batchSize, as chaves de TODOS os arquivos gravados antes de olderThan. Serve para achar órfãos (arquivo sem
  // linha no banco: o processo caiu entre gravar e concluir, ou apagar falhou). Percorre tudo, sem teto: um teto traria sempre os mesmos
  // primeiros arquivos e os órfãos depois deles nunca seriam vistos. Quem não consegue listar não entrega nada.
  // O visitante não deve apagar durante a varredura
  default void forEachKeyBatchOlderThan(Instant olderThan, int batchSize, Consumer<List<String>> visitor) throws IOException {
  }
}
