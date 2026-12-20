package com.intra.service;

import org.springframework.http.HttpStatus;

// O envio de arquivos foi recusado por causa do estado do pedido ou de quem enviou. As respostas não dão detalhes
public class RequestRefusedException extends RuntimeException {

  private final HttpStatus status;

  public RequestRefusedException(HttpStatus status, String reason) {
    super(reason);
    this.status = status;
  }

  public HttpStatus status() {
    return status;
  }
}
