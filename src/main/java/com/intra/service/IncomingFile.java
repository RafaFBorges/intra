package com.intra.service;

import java.io.IOException;
import java.io.InputStream;

// Um arquivo recebido no envio, ainda não validado. open() pode ser chamado uma vez por tentativa de gravação
public record IncomingFile(String name, long size, Opener opener) {

  @FunctionalInterface
  public interface Opener {
    InputStream open() throws IOException;
  }
}
