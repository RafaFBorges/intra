package com.intra.dto;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import com.intra.service.LogRequest;

public record LogRequestResponseDTO(UUID id, Long userId, Long requestedBy, LocalDate from, LocalDate to, String status,
    int fileCount, Instant createdAt, Instant expiresAt, Instant completedAt, String readError, Instant readErrorAt) {

  public static LogRequestResponseDTO of(LogRequest request) {
    return new LogRequestResponseDTO(request.getId(), request.getUserId(), request.getRequestedBy(), request.getPeriodFrom(),
        request.getPeriodTo(), request.getStatus().name(), request.getFileCount(), request.getCreatedAt(), request.getExpiresAt(),
        request.getCompletedAt(), request.getReadErrorCode() == null ? null : request.getReadErrorCode().name(), request.getReadErrorAt());
  }
}
