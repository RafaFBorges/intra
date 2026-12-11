package com.intra.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class ApiUrlTests {

  @ParameterizedTest
  @ValueSource(strings = { "https://api.example.com", "https://api.example.com/", "http://localhost:8080", "http://127.0.0.1:8080",
      "http://[::1]:8080", "HTTPS://api.example.com" })
  void acceptsHttpsAndLocalHttp(String url) {
    ApiUrl.require(url);
  }

  @Test
  void removesTheTrailingSlash() {
    assertEquals("https://api.example.com", ApiUrl.require("https://api.example.com/"));
    assertEquals("http://localhost:8080", ApiUrl.require("http://localhost:8080"));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = { " " })
  void blankIsRequired(String url) {
    assertThrows(IllegalStateException.class, () -> ApiUrl.require(url));
  }

  @ParameterizedTest
  @ValueSource(strings = { "http://api.example.com", "ftp://api.example.com", "api.example.com", "https://user:secret@api.example.com",
      "https://api.example.com?x=1", "https://api.example.com#frag", "https://api .example.com", "https://", "http://localhost.evil.com",
      "http://evil.com@localhost" })
  void refusesUnsafeAddressesWithoutEchoingThem(String url) {
    IllegalStateException e = assertThrows(IllegalStateException.class, () -> ApiUrl.require(url));

    assertFalse(e.getMessage().contains("secret"));
    assertFalse(e.getMessage().contains("evil"));
  }
}
