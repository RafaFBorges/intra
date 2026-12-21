package com.intra.dto;

import java.time.Instant;
import java.util.UUID;

import com.intra.service.RequestFile;

// Um arquivo de log recebido. Nunca leva a chave de armazenamento: o caminho em disco não sai do intra
public record LogFileDTO(UUID id, String name, long sizeBytes, Instant storedAt) {

  public static LogFileDTO of(RequestFile file) {
    return new LogFileDTO(file.getId(), file.getName(), file.getSizeBytes(), file.getStoredAt());
  }
}
