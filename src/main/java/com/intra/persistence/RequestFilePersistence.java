package com.intra.persistence;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import com.intra.service.RequestFile;

public interface RequestFilePersistence extends JpaRepository<RequestFile, UUID> {

  List<RequestFile> findByRequestId(UUID requestId);

  boolean existsByStorageKey(String storageKey);

  // Das chaves dadas, as que têm linha no banco: uma consulta por lote em vez de uma por arquivo
  @Query("select f.storageKey from RequestFile f where f.storageKey in :keys")
  List<String> findStorageKeysIn(Collection<String> keys);

  // Arquivos de pedidos concluídos antes de cutoff (já passaram da retenção), por id a partir de afterId: quem falhou ao apagar não
  // trava a fila, a rodada segue para os ids seguintes
  @Query("select f from RequestFile f, LogRequest r where r.id = f.requestId and r.completedAt < :cutoff and f.id > :afterId order by f.id")
  List<RequestFile> findOlderThan(Instant cutoff, UUID afterId, Pageable limit);
}
