package com.intra.service;

// Pedido de logs inválido (período fora das regras, dados que faltam). A resposta ao chamador é sempre só "pedido inválido"
public class InvalidRequestException extends RuntimeException {
  public InvalidRequestException(String reason) {
    super(reason);
  }
}
