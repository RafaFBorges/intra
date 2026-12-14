package com.intra.controller;

import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.intra.dto.LogRequestCreateDTO;
import com.intra.dto.LogRequestResponseDTO;
import com.intra.persistence.LogRequestPersistence;
import com.intra.service.LogRequestService;

@RestController
@RequestMapping("/requests")
public class LogRequests {

  private final LogRequestPersistence requests;
  private final LogRequestService service;

  public LogRequests(LogRequestPersistence requests, LogRequestService service) {
    this.requests = requests;
    this.service = service;
  }

  // Admin e Suporte pedem os logs de um usuário num período. Quem pede vem do token (sub), nunca do corpo
  @PostMapping
  public ResponseEntity<LogRequestResponseDTO> create(@RequestBody LogRequestCreateDTO dto, JwtAuthenticationToken auth) {
    var request = service.create(Long.parseLong(auth.getName()), dto.userId(), dto.from(), dto.to());

    return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(LogRequestResponseDTO.of(request));
  }

  // Admin e Suporte veem todos os pedidos, não só os que fizeram (o acompanhamento é da equipe de suporte)
  @GetMapping
  public ResponseEntity<List<LogRequestResponseDTO>> list() {
    List<LogRequestResponseDTO> body = requests.findTop100ByOrderByCreatedAtDesc().stream().map(LogRequestResponseDTO::of).toList();

    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }
}
