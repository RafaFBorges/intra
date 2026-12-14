package com.intra.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ApiClientTests {

  private static final String KEY = "0123456789abcdef0123456789abcdef";

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = { "   ", "\n" })
  void theKeyIsRequired(String key) {
    assertThrows(IllegalStateException.class, () -> ApiClient.requireKey(key));
  }

  @Test
  void refusesAWeakKeyWithoutEchoingIt() {
    String weak = "short-secret-value";
    IllegalStateException e = assertThrows(IllegalStateException.class, () -> ApiClient.requireKey(weak));

    assertFalse(e.getMessage().contains(weak));
  }

  @Test
  void stripsSpacesAndLineBreaksFromThePastedKey() {
    assertEquals(KEY, ApiClient.requireKey("  " + KEY + "\n"));
    // Os 32 bytes contam depois de tirar o espaço
    assertThrows(IllegalStateException.class, () -> ApiClient.requireKey("  " + KEY.substring(1) + "\n"));
  }
}
