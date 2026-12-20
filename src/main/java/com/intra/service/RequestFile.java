package com.intra.service;

import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.data.domain.Persistable;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;

// Um arquivo de log recebido. O conteúdo está no FileStorage, na chave "<requestId>/<uploadId>/<name>": cada envio tem a sua, então um
// envio que perde a corrida nunca apaga os arquivos do que ganhou
@Entity
@Table(name = "request_files")
public class RequestFile implements Persistable<UUID> {

  @Id
  private UUID id;

  @Column(name = "request_id", nullable = false)
  private UUID requestId;

  @Column(nullable = false)
  private String name;

  @Column(name = "storage_key", nullable = false, unique = true)
  private String storageKey;

  @Column(name = "size_bytes", nullable = false)
  private long sizeBytes;

  @Column(name = "stored_at", nullable = false)
  private Instant storedAt;

  // O id é criado pela aplicação: sem isto o saveAll faria um SELECT por arquivo antes de cada INSERT para descobrir se ele já existe
  @Transient
  private boolean isNew = true;

  protected RequestFile() {
  }

  public RequestFile(UUID requestId, UUID uploadId, String name, long sizeBytes, Instant storedAt) {
    this.id = UUID.randomUUID();
    this.requestId = requestId;
    this.name = name;
    this.storageKey = requestId + "/" + uploadId + "/" + name;
    this.sizeBytes = sizeBytes;
    this.storedAt = storedAt;
  }

  // Só o que o intra grava tem este formato: <pedido>/<envio>/AAAA-MM-DD.log. A varredura de órfãos nunca toca em outro caminho,
  // para o caso de STORAGE_DIR apontar para uma pasta que tem outros arquivos
  private static final Pattern OWN_KEY = Pattern.compile(
      "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/\\d{4}-\\d{2}-\\d{2}\\.log$");

  public static boolean isOwnKey(String key) {
    return key != null && OWN_KEY.matcher(key).matches();
  }

  public String key() {
    return storageKey;
  }

  @Override
  public UUID getId() {
    return id;
  }

  @Override
  public boolean isNew() {
    return isNew;
  }

  @PostLoad
  @PostPersist
  void markNotNew() {
    this.isNew = false;
  }

  public UUID getRequestId() {
    return requestId;
  }

  public String getName() {
    return name;
  }

  public long getSizeBytes() {
    return sizeBytes;
  }

  public Instant getStoredAt() {
    return storedAt;
  }
}
