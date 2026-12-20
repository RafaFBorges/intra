package com.intra.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class CorsConfigTests {

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = { "  ", " , " })
  void blankMeansNoOrigin(String value) {
    assertEquals(List.of(), CorsConfig.parseOrigins(value));
  }

  @Test
  void listsOriginsSeparatedByComma() {
    assertEquals(List.of("https://app.example.com", "http://localhost:3000"),
        CorsConfig.parseOrigins(" https://app.example.com , http://localhost:3000,"));
  }

  @ParameterizedTest
  @ValueSource(strings = { "*", "https://*.example.com", "https://app.example.com/", "https://app.example.com/path", "app.example.com",
      "ftp://app.example.com", "https://user@app.example.com", "https://app.example.com?x=1", "null" })
  void refusesWildcardsAndAnythingThatIsNotAnOrigin(String value) {
    assertThrows(IllegalStateException.class, () -> CorsConfig.parseOrigins(value));
  }
}
