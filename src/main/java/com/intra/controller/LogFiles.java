package com.intra.controller;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.intra.dto.LogFileDTO;
import com.intra.service.LogFileService;

import jakarta.servlet.http.HttpServletResponse;

// Admin e Suporte leem o que o usuário enviou: listar, baixar um arquivo ou baixar tudo num zip. O token é o da API (não o ticket)
@RestController
@RequestMapping("/requests")
public class LogFiles {

  private final LogFileService service;

  public LogFiles(LogFileService service) {
    this.service = service;
  }

  @GetMapping("/{id}/files")
  public ResponseEntity<List<LogFileDTO>> list(@PathVariable UUID id) {
    List<LogFileDTO> body = service.list(id).stream().map(LogFileDTO::of).toList();

    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  // O conteúdo é o que o navegador do usuário escreveu: nunca é entregue como algo que o navegador interprete (sempre como download, tipo
  // genérico, sem adivinhar o tipo). O nome vem do banco e só tem o formato AAAA-MM-DD.log
  @GetMapping("/{id}/files/{fileId}")
  public void download(@PathVariable UUID id, @PathVariable UUID fileId, JwtAuthenticationToken auth, HttpServletResponse response)
      throws IOException {
    var found = service.open(Long.parseLong(auth.getName()), id, fileId);
    try (InputStream content = found.content()) {
      attachment(response, MediaType.APPLICATION_OCTET_STREAM_VALUE, found.file().getName());
      content.transferTo(response.getOutputStream());
    }
  }

  @GetMapping("/{id}/download")
  public void downloadAll(@PathVariable UUID id, JwtAuthenticationToken auth, HttpServletResponse response) throws IOException {
    var toZip = service.prepareZip(Long.parseLong(auth.getName()), id);
    attachment(response, "application/zip", "logs-" + id + ".zip");
    service.writeZip(toZip, response.getOutputStream());
  }

  private static void attachment(HttpServletResponse response, String contentType, String filename) {
    response.setContentType(contentType);
    response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(filename).build().toString());
    response.setHeader(HttpHeaders.CACHE_CONTROL, CacheControl.noStore().getHeaderValue());
    response.setHeader("X-Content-Type-Options", "nosniff");
  }
}
