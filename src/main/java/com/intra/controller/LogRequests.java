package com.intra.controller;

import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.intra.dto.LogRequestResponseDTO;
import com.intra.persistence.LogRequestPersistence;

@RestController
@RequestMapping("/requests")
public class LogRequests {

  private final LogRequestPersistence requests;

  public LogRequests(LogRequestPersistence requests) {
    this.requests = requests;
  }

  // Admin e Suporte veem todos os pedidos, não só os que fizeram (o acompanhamento é da equipe de suporte)
  @GetMapping
  public ResponseEntity<List<LogRequestResponseDTO>> list() {
    List<LogRequestResponseDTO> body = requests.findTop100ByOrderByCreatedAtDesc().stream().map(LogRequestResponseDTO::of).toList();

    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
