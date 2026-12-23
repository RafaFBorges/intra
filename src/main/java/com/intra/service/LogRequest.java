package com.intra.service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

// Pedido de logs. O id é o mesmo que a API principal guarda em log_requests
@Entity
@Table(name = "requests")
public class LogRequest {

  public enum Status {
    PENDING,
    COMPLETED
  }

  // Por que o navegador do usuário não conseguiu ler os logs. Lista fechada: o cliente não manda texto livre
  public enum ReadError {
    // O navegador não tem OPFS ou Web Locks
    UNSUPPORTED,
    // Qualquer falha ao listar ou ler os arquivos
    READ_FAILED
  }

  @Id
  private UUID id;

  @Column(name = "user_id", nullable = false)
  private Long userId;

  @Column(name = "requested_by", nullable = false)
  private Long requestedBy;

  @Column(name = "period_from", nullable = false)
  private LocalDate periodFrom;

  @Column(name = "period_to", nullable = false)
  private LocalDate periodTo;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private Status status;

  @Column(name = "file_count", nullable = false)
  private int fileCount;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  @Column(name = "expires_at", nullable = false)
  private Instant expiresAt;

  @Column(name = "completed_at")
  private Instant completedAt;

  @Enumerated(EnumType.STRING)
  @Column(name = "read_error_code")
  private ReadError readErrorCode;

  @Column(name = "read_error_at")
  private Instant readErrorAt;

  @Column(name = "api_notified_at")
  private Instant apiNotifiedAt;

  @Column(name = "api_notify_attempts", nullable = false)
  private int apiNotifyAttempts;

  @Column(name = "api_notify_after")
  private Instant apiNotifyAfter;

  @Column(name = "api_notify_failures", nullable = false)
  private int apiNotifyFailures;

  protected LogRequest() {
  }

  public LogRequest(UUID id, Long userId, Long requestedBy, LocalDate periodFrom, LocalDate periodTo, Instant createdAt,
      Instant expiresAt) {
    this.id = id;
    this.userId = userId;
    this.requestedBy = requestedBy;
    this.periodFrom = periodFrom;
    this.periodTo = periodTo;
    this.status = Status.PENDING;
    this.createdAt = createdAt;
    this.expiresAt = expiresAt;
  }

  public UUID getId() {
    return id;
  }

  public Long getUserId() {
    return userId;
  }

  public Long getRequestedBy() {
    return requestedBy;
  }

  public LocalDate getPeriodFrom() {
    return periodFrom;
  }

  public LocalDate getPeriodTo() {
    return periodTo;
  }

  public Status getStatus() {
    return status;
  }

  public int getFileCount() {
    return fileCount;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getExpiresAt() {
    return expiresAt;
  }

  public Instant getCompletedAt() {
    return completedAt;
  }

  public ReadError getReadErrorCode() {
    return readErrorCode;
  }

  public Instant getReadErrorAt() {
    return readErrorAt;
  }

  public Instant getApiNotifiedAt() {
    return apiNotifiedAt;
  }

  public int getApiNotifyAttempts() {
    return apiNotifyAttempts;
  }

  public int getApiNotifyFailures() {
    return apiNotifyFailures;
  }

  public Instant getApiNotifyAfter() {
    return apiNotifyAfter;
  }
}
