package com.intra.controller;

import java.io.UncheckedIOException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import com.intra.dto.ErrorResponseDTO;
import com.intra.service.ApiUnavailableException;
import com.intra.service.InvalidRequestException;
import com.intra.service.RequestRefusedException;
import com.intra.service.UserNotFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  // O motivo exato fica só no log: a resposta não ensina quais são as regras do período
  @ExceptionHandler({ InvalidRequestException.class, HttpMessageNotReadableException.class, MultipartException.class,
    MethodArgumentTypeMismatchException.class, MissingServletRequestPartException.class,
    MissingServletRequestParameterException.class })
  public ResponseEntity<ErrorResponseDTO> invalid(Exception e) {
    // Falha do multipart (corpo malformado, partes demais, mas também disco cheio no spool) vira 400: o motivo precisa estar no log
    // Uma linha só: quem tem um ticket válido pode mandar lixo à vontade, e um stack trace por requisição encheria o log. A causa completa
    // fica em debug
    if (e instanceof MultipartException) {
      log.warn("Multipart request refused: {} ({})", e.getMessage(), e.getCause() == null ? "no cause" : e.getCause().getClass().getSimpleName());
      log.debug("Multipart failure", e);
    } else
      log.debug("Invalid request: {}", e.getMessage());

    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new ErrorResponseDTO("pedido inválido"));
  }

  @ExceptionHandler(UserNotFoundException.class)
  public ResponseEntity<ErrorResponseDTO> userNotFound() {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ErrorResponseDTO("usuário não encontrado"));
  }

  @ExceptionHandler(ApiUnavailableException.class)
  public ResponseEntity<ErrorResponseDTO> apiUnavailable() {
    return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(new ErrorResponseDTO("a API não registrou o pedido; tente de novo"));
  }

  // Arquivo ou envio maior que o limite (veja spring.servlet.multipart.*)
  @ExceptionHandler(MaxUploadSizeExceededException.class)
  public ResponseEntity<ErrorResponseDTO> tooLarge() {
    return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(new ErrorResponseDTO("arquivo grande demais"));
  }

  // Erro de disco ao ler um arquivo (permissão, I/O): 500 no formato das outras respostas e sem detalhe para quem chamou. Só este tipo: um
  // handler para qualquer exceção esconderia os 405/415 e os outros status que o Spring já escolhe
  @ExceptionHandler(UncheckedIOException.class)
  public ResponseEntity<ErrorResponseDTO> storageFailure(UncheckedIOException e) {
    log.error("Storage failure: {}", e.getMessage(), e);

    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(new ErrorResponseDTO("erro interno"));
  }

  // Ticket de outro pedido ou usuário (403), pedido desconhecido (404), já respondido (409) ou vencido (410)
  @ExceptionHandler(RequestRefusedException.class)
  public ResponseEntity<ErrorResponseDTO> refused(RequestRefusedException e) {
    log.debug("Upload refused: {}", e.getMessage());

    return ResponseEntity.status(e.status()).body(new ErrorResponseDTO(switch (e.status()) {
      case FORBIDDEN -> "ticket não vale para este pedido";
      case NOT_FOUND -> "pedido não encontrado";
      case CONFLICT -> "pedido já respondido";
      case GONE -> "pedido vencido";
      default -> "pedido recusado";
    }));
  }
}
