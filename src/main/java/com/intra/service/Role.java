package com.intra.service;

// Papéis que a API principal coloca no token (claim "role"). Hierarquia: ADMIN > SUPPORT > USER.
// SYSTEM existe na API mas nunca recebe token, então aqui não existe: um token com esse papel é recusado
public enum Role {
  USER,
  SUPPORT,
  ADMIN;

  public String authority() {
    return "ROLE_" + name();
  }

  // Formato do RoleHierarchy do Spring Security
  public static String hierarchy() {
    return ADMIN.authority() + " > " + SUPPORT.authority() + "\n"
        + SUPPORT.authority() + " > " + USER.authority();
  }
}
