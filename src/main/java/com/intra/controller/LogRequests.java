package com.intra.controller;

import java.util.List;
import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.intra.config.SecurityConfig;
import com.intra.dto.LogRequestCreateDTO;
import com.intra.dto.LogRequestResponseDTO;
import com.intra.dto.ReadErrorDTO;
import com.intra.persistence.LogRequestPersistence;
import com.intra.service.IncomingFile;
import com.intra.service.InvalidRequestException;
import com.intra.service.LogRequestService;
import com.intra.service.UploadService;

@RestController
@RequestMapping("/requests")
public class LogRequests {

  private final LogRequestPersistence requests;
  private final LogRequestService service;
  private final UploadService uploads;

  public LogRequests(LogRequestPersistence requests, LogRequestService service, UploadService uploads) {
    this.requests = requests;
    this.service = service;
    this.uploads = uploads;
  }

  // O navegador do usuário envia os arquivos de log (campo "files", um AAAA-MM-DD.log por dia) com o ticket que a API deu a ele.
  // O campo "files" é obrigatório: um cliente que erra o nome do campo recebe 400 e pode corrigir, em vez de concluir o pedido com
  // 0 arquivos (depois disso qualquer nova tentativa daria 409). Pelo menos um arquivo tem que ter conteúdo (400 se todos forem
  // vazios); quem não tem log nenhum usa POST /{id}/no-logs. Um pedido recebe uma única resposta
  @PostMapping(path = "/{id}/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public ResponseEntity<LogRequestResponseDTO> upload(@PathVariable UUID id,
      @RequestParam(name = "files") List<MultipartFile> files, JwtAuthenticationToken auth) {
    var token = auth.getToken();
    var incoming = files.stream()
        .map(f -> new IncomingFile(f.getOriginalFilename(), f.getSize(), f::getInputStream))
        .toList();

    var request = uploads.receive(id, UUID.fromString(token.getClaimAsString(SecurityConfig.CLAIM_REQUEST_ID)),
        Long.parseLong(token.getSubject()), incoming);

    return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(LogRequestResponseDTO.of(request));
  }

  // "Li os logs e não há nenhum no período": conclui o pedido com 0 arquivos. Não é um envio de arquivo vazio: um cliente que falhou
  // ao ler não deve chamar esta rota (o pedido concluído não aceita mais resposta)
  @PostMapping("/{id}/no-logs")
  public ResponseEntity<LogRequestResponseDTO> noLogs(@PathVariable UUID id, JwtAuthenticationToken auth) {
    var token = auth.getToken();
    var request = uploads.receiveNoLogs(id, UUID.fromString(token.getClaimAsString(SecurityConfig.CLAIM_REQUEST_ID)),
        Long.parseLong(token.getSubject()));

    return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(LogRequestResponseDTO.of(request));
  }

  // "Não consegui ler os logs" (navegador sem OPFS, falha de leitura): não conclui o pedido, só deixa o motivo (um código da lista fechada
  // ReadError) para o suporte ver. O pedido continua aceitando a resposta de verdade. 204 sem corpo; código ausente ou desconhecido é 400
  @PostMapping(path = "/{id}/read-error", consumes = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Void> readError(@PathVariable UUID id, @RequestBody ReadErrorDTO dto, JwtAuthenticationToken auth) {
    // Corpo ausente ou inválido já é 400 (HttpMessageNotReadable); aqui só o código ausente ({} ou null)
    if (dto.code() == null)
      throw new InvalidRequestException("Missing read error code");

    var token = auth.getToken();
    uploads.receiveReadError(id, UUID.fromString(token.getClaimAsString(SecurityConfig.CLAIM_REQUEST_ID)),
        Long.parseLong(token.getSubject()), dto.code());

    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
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
