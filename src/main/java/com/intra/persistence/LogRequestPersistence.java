package com.intra.persistence;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.intra.service.LogRequest;

public interface LogRequestPersistence extends JpaRepository<LogRequest, UUID> {

  // Os mais recentes primeiro; o teto evita devolver o histórico inteiro
  List<LogRequest> findTop100ByOrderByCreatedAtDesc();
}
