package com.intra.service;

// A API principal não registrou o pedido (fora do ar, lenta ou respondeu erro)
public class ApiUnavailableException extends RuntimeException {
  public ApiUnavailableException() {
    super("The API did not register the request");
  }
}
