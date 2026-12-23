package com.intra.config;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.access.hierarchicalroles.RoleHierarchyImpl;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationManagerResolver;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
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
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationProvider;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

import com.intra.service.ApiUrl;
import com.intra.service.Role;

@Configuration
public class SecurityConfig {

  // O que a API principal põe no access token (veja o JwtService dela)
  public static final String ISSUER = "minhascontas-db";
  public static final String AUDIENCE_API = "minhascontas-api";
  public static final String AUDIENCE_UPLOAD = "intra-upload";
  public static final String CLAIM_ROLE = "role";
  public static final String CLAIM_REQUEST_ID = "request_id";
  // Autoridade de quem apresentou um ticket de envio válido (não é um papel: o ticket não dá acesso a nada além do envio)
  public static final String AUTHORITY_UPLOAD = "TICKET_UPLOAD";

  // Os servidores podem ter relógios um pouco diferentes: o token vencido há menos que isto ainda vale
  static final Duration CLOCK_SKEW = Duration.ofSeconds(30);
  // Teto do intra.ticket-minutes da API
  static final Duration MAX_TICKET_LIFETIME = Duration.ofMinutes(60);

  // As rotas de resposta do usuário (envio de arquivos, "sem logs" e "erro de leitura") têm token próprio (o ticket, audiência intra-upload); as demais, o
  // token do Admin ou Suporte
  private static final RequestMatcher TICKET_ROUTES = new OrRequestMatcher(
      PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, CorsConfig.UPLOAD_PATH),
      PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, CorsConfig.NO_LOGS_PATH),
      PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, CorsConfig.READ_ERROR_PATH));

  @Bean
  public SecurityFilterChain filterChain(HttpSecurity http, @Qualifier("adminJwtDecoder") JwtDecoder adminDecoder,
      @Qualifier("ticketJwtDecoder") JwtDecoder ticketDecoder) throws Exception {
    // Cada rota só aceita o seu tipo de token: o ticket de um cliente não abre as rotas do admin e o token do admin não abre o envio
    AuthenticationManager admin = manager(adminDecoder, adminConverter());
    AuthenticationManager ticket = manager(ticketDecoder, ticketConverter());
    AuthenticationManagerResolver<HttpServletRequest> resolver = request -> TICKET_ROUTES.matches(request) ? ticket : admin;

    http
        // Só token no cabeçalho Authorization, nada de cookie nem sessão: não há o que um CSRF possa aproveitar
        .csrf(AbstractHttpConfigurer::disable)
        .cors(Customizer.withDefaults())
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(auth -> auth
            .requestMatchers(TICKET_ROUTES).hasAuthority(AUTHORITY_UPLOAD)
            .requestMatchers(HttpMethod.GET, "/requests").hasRole(Role.SUPPORT.name())
            // Ler e baixar o que o usuário enviou (Admin e Suporte). O POST dessas rotas é do ticket e já foi tratado acima
            .requestMatchers(HttpMethod.GET, "/requests/*/files", "/requests/*/files/*", "/requests/*/download").hasRole(Role.SUPPORT.name())
            .requestMatchers(HttpMethod.POST, "/requests").hasRole(Role.SUPPORT.name())
            .anyRequest().denyAll())
        .oauth2ResourceServer(oauth -> oauth.authenticationManagerResolver(resolver))
        .httpBasic(AbstractHttpConfigurer::disable)
        .formLogin(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable);

    return http.build();
  }

  private static AuthenticationManager manager(JwtDecoder decoder, Converter<Jwt, AbstractAuthenticationToken> converter) {
    JwtAuthenticationProvider provider = new JwtAuthenticationProvider(decoder);
    provider.setJwtAuthenticationConverter(converter);

    return new ProviderManager(provider);
  }

  @Bean
  public RoleHierarchy roleHierarchy() {
    return RoleHierarchyImpl.fromHierarchy(Role.hierarchy());
  }

  // Valida o token do Admin ou Suporte com a chave pública da API: assinatura RS256 (um token HS256 ou "none" é recusado, o que
  // fecha o ataque de confusão de algoritmo), validade, emissor e audiência. A chave é buscada no primeiro token e guardada em cache
  @Bean
  public JwtDecoder adminJwtDecoder(@Value("${intra.api-url:}") String apiUrl, RestTemplateBuilder restTemplates) {
    return decoder(apiUrl, restTemplates, AUDIENCE_API, jwt -> OAuth2TokenValidatorResult.success());
  }

  // O mesmo para o ticket de envio que a API dá ao cliente: só muda a audiência
  @Bean
  public JwtDecoder ticketJwtDecoder(@Value("${intra.api-url:}") String apiUrl, RestTemplateBuilder restTemplates, Clock clock) {
    return decoder(apiUrl, restTemplates, AUDIENCE_UPLOAD, boundedLifetime(MAX_TICKET_LIFETIME, clock));
  }

  private static JwtDecoder decoder(String apiUrl, RestTemplateBuilder restTemplates, String audience,
      OAuth2TokenValidator<Jwt> extra) {
    String jwksUri = ApiUrl.require(apiUrl) + "/.well-known/jwks.json";

    // Com a API lenta ou fora do ar, a requisição não pode ficar pendurada
    var rest = restTemplates.connectTimeout(Duration.ofSeconds(3)).readTimeout(Duration.ofSeconds(5)).build();
    NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwksUri)
        .jwsAlgorithm(SignatureAlgorithm.RS256)
        .restOperations(rest)
        .build();
    decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
        new JwtTimestampValidator(CLOCK_SKEW), new JwtIssuerValidator(ISSUER), audience(audience), extra));

    return decoder;
  }

  // O JwtTimestampValidator aceita um token sem "exp": um ticket assim nunca expiraria e valeria até o pedido vencer. O ticket tem que
  // trazer "exp" e ele não pode estar além de agora + maxLifetime (a API emite de 1 a 60 minutos, ver intra.ticket-minutes lá). Conta a
  // partir de agora e não do "iat": o Spring preenche um "iat" que faltou, então ele não prova nada
  static OAuth2TokenValidator<Jwt> boundedLifetime(Duration maxLifetime, Clock clock) {
    OAuth2Error error = new OAuth2Error("invalid_token", "The token lifetime is not valid", null);
    return jwt -> {
      Instant expiresAt = jwt.getExpiresAt();
      boolean valid = expiresAt != null && !expiresAt.isAfter(clock.instant().plus(maxLifetime).plus(CLOCK_SKEW));

      return valid ? OAuth2TokenValidatorResult.success() : OAuth2TokenValidatorResult.failure(error);
    };
  }

  // O token só vale se foi emitido para esta audiência: o ticket de envio de um cliente (aud "intra-upload") não abre as rotas do admin
  static OAuth2TokenValidator<Jwt> audience(String expected) {
    OAuth2Error error = new OAuth2Error("invalid_token", "The token is not meant for this service", null);
    return jwt -> jwt.getAudience() != null && jwt.getAudience().contains(expected)
        ? OAuth2TokenValidatorResult.success()
        : OAuth2TokenValidatorResult.failure(error);
  }

  // Do JWT já validado para o usuário e o papel. O papel e o "sub" (id do usuário na API) são obrigatórios e conferidos
  static Converter<Jwt, AbstractAuthenticationToken> adminConverter() {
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

  // O ticket de envio leva o id do usuário (sub) e o do pedido (request_id), ambos obrigatórios. Não tem papel
  static Converter<Jwt, AbstractAuthenticationToken> ticketConverter() {
    return jwt -> {
      try {
        Long.parseLong(jwt.getSubject());
        UUID.fromString(jwt.getClaimAsString(CLAIM_REQUEST_ID));

        return new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority(AUTHORITY_UPLOAD)), jwt.getSubject());
      } catch (RuntimeException e) {
        throw new InvalidBearerTokenException("Invalid token claims", e);
      }
    };
  }
}
