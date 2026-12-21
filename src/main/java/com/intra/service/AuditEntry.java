package com.intra.service;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

// Quem pediu logs de quem e quando. Só se acrescenta: nada aqui é alterado nem apagado
@Entity
@Table(name = "audit")
public class AuditEntry {

  public enum Action {
    REQUEST_CREATED,
    FILES_RECEIVED,
    NO_LOGS,
    FILES_DOWNLOADED
  }

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Column(name = "occurred_at", nullable = false)
  private Instant occurredAt;

  @Column(name = "actor_id", nullable = false)
  private Long actorId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false)
  private Action action;

  @Column(name = "request_id", nullable = false)
  private UUID requestId;

  @Column(name = "target_user_id", nullable = false)
  private Long targetUserId;

  protected AuditEntry() {
  }

  public AuditEntry(Instant occurredAt, Long actorId, Action action, UUID requestId, Long targetUserId) {
    this.occurredAt = occurredAt;
    this.actorId = actorId;
    this.action = action;
    this.requestId = requestId;
    this.targetUserId = targetUserId;
  }

  public Long getId() {
    return id;
  }

  public Instant getOccurredAt() {
    return occurredAt;
  }

  public Long getActorId() {
    return actorId;
  }

  public Action getAction() {
    return action;
  }

  public UUID getRequestId() {
    return requestId;
  }

  public Long getTargetUserId() {
    return targetUserId;
  }
}
