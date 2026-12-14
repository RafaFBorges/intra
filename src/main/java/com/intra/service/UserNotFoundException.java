package com.intra.service;

// A API principal não conhece o usuário de quem se pediu os logs
public class UserNotFoundException extends RuntimeException {
  public UserNotFoundException() {
    super("User not found");
  }
}
