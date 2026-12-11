package com.intra.service;

import java.net.URI;
import java.net.URISyntaxException;

// Endereço da API principal. É de lá que vem a chave pública que decide quem pode pedir logs: tem que ser https (http só para a
// máquina local), sem usuário e senha na URL, sem query nem fragmento. As mensagens não repetem o valor (a URL pode trazer credencial)
public final class ApiUrl {

  private static final String MESSAGE =
      "API_URL must be an https address (http only for localhost) without credentials, query or fragment";

  private ApiUrl() {
  }

  // Devolve o endereço sem a barra final
  public static String require(String url) {
    if (url == null || url.isBlank())
      throw new IllegalStateException("API_URL is required: the address of the minhasContas API");

    URI uri;
    try {
      uri = new URI(url);
    } catch (URISyntaxException e) {
      throw new IllegalStateException(MESSAGE);
    }

    String host = uri.getHost();
    boolean local = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host);
    boolean schemeOk = "https".equalsIgnoreCase(uri.getScheme()) || ("http".equalsIgnoreCase(uri.getScheme()) && local);
    if (!schemeOk || host == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
        || url.contains("@") || url.contains(" "))
      throw new IllegalStateException(MESSAGE);

    return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
  }
}
