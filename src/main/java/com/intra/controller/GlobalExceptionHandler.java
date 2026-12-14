package com.intra.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import com.intra.dto.ErrorResponseDTO;
import com.intra.service.ApiUnavailableException;
import com.intra.service.InvalidRequestException;
import com.intra.service.UserNotFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler {

  private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  // O motivo exato fica só no log: a resposta não ensina quais são as regras do período
  @ExceptionHandler({ InvalidRequestException.class, HttpMessageNotReadableException.class })
  public ResponseEntity<ErrorResponseDTO> invalid(Exception e) {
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
}
