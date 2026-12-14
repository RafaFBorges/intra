package com.intra.config;

import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.access.hierarchicalroles.RoleHierarchyImpl;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;

import com.intra.service.ApiUrl;
import com.intra.service.Role;

@Configuration
public class SecurityConfig {

  // O que a API principal põe no access token (veja o JwtService dela)
  public static final String ISSUER = "minhascontas-db";
  public static final String AUDIENCE_API = "minhascontas-api";
  public static final String CLAIM_ROLE = "role";

  // Os servidores podem ter relógios um pouco diferentes: o token vencido há menos que isto ainda vale
  static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

  @Bean
  public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
    http
        // Só token no cabeçalho Authorization, nada de cookie nem sessão: não há o que um CSRF possa aproveitar
        .csrf(AbstractHttpConfigurer::disable)
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(auth -> auth
            .requestMatchers(HttpMethod.GET, "/requests").hasRole(Role.SUPPORT.name())
            .requestMatchers(HttpMethod.POST, "/requests").hasRole(Role.SUPPORT.name())
            .anyRequest().denyAll())
        .oauth2ResourceServer(oauth -> oauth
            .jwt(j -> j.jwtAuthenticationConverter(SecurityConfig.converter())))
        .httpBasic(AbstractHttpConfigurer::disable)
        .formLogin(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable);

    return http.build();
  }

  @Bean
  public RoleHierarchy roleHierarchy() {
    return RoleHierarchyImpl.fromHierarchy(Role.hierarchy());
  }

  // Valida o token do Admin ou Suporte com a chave pública da API: assinatura RS256 (um token HS256 ou "none" é recusado, o que
  // fecha o ataque de confusão de algoritmo), validade, emissor e audiência. A chave é buscada no primeiro token e guardada em cache
  @Bean
  public JwtDecoder jwtDecoder(@Value("${intra.api-url:}") String apiUrl, RestTemplateBuilder restTemplates) {
    String jwksUri = ApiUrl.require(apiUrl) + "/.well-known/jwks.json";

    // Com a API lenta ou fora do ar, a requisição não pode ficar pendurada
    var rest = restTemplates.connectTimeout(Duration.ofSeconds(3)).readTimeout(Duration.ofSeconds(5)).build();
    NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwksUri)
        .jwsAlgorithm(SignatureAlgorithm.RS256)
        .restOperations(rest)
        .build();
    decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
        new JwtTimestampValidator(CLOCK_SKEW), new JwtIssuerValidator(ISSUER), audience(AUDIENCE_API)));

    return decoder;
  }

  // O token só vale se foi emitido para esta audiência: o ticket de envio de um cliente (aud "intra-upload") não abre as rotas do admin
  static OAuth2TokenValidator<Jwt> audience(String expected) {
    OAuth2Error error = new OAuth2Error("invalid_token", "The token is not meant for this service", null);
    return jwt -> jwt.getAudience() != null && jwt.getAudience().contains(expected)
        ? OAuth2TokenValidatorResult.success()
        : OAuth2TokenValidatorResult.failure(error);
  }

  // Do JWT já validado para o usuário e o papel. O papel e o "sub" (id do usuário na API) são obrigatórios e conferidos
  static Converter<Jwt, AbstractAuthenticationToken> converter() {
    return jwt -> {
      try {
        Role role = Role.valueOf(jwt.getClaimAsString(CLAIM_ROLE));
        Long.parseLong(jwt.getSubject());

        return new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority(role.authority())), jwt.getSubject());
      } catch (RuntimeException e) {
        throw new InvalidBearerTokenException("Invalid token claims", e);
      }
    };
  }
}
