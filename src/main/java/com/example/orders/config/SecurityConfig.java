package com.example.orders.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Stateless HTTP Basic security for the REST API.
 * Health and info endpoints stay open so load balancers and Docker can probe them.
 */
@Configuration
public class SecurityConfig {

  private static final Logger LOG = LoggerFactory.getLogger(SecurityConfig.class);
  static final String DEFAULT_PASSWORD = "api-secret";

  @Bean
  SecurityFilterChain apiSecurity(HttpSecurity http) throws Exception {
    http
        .csrf(csrf -> csrf.disable()) // stateless JSON API, no browser sessions or cookies
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .authorizeHttpRequests(auth -> auth
            .requestMatchers("/actuator/health/**", "/actuator/info", "/error").permitAll()
            .anyRequest().authenticated())
        .httpBasic(Customizer.withDefaults());
    return http.build();
  }

  @Bean
  UserDetailsService apiUsers(AppProperties properties, PasswordEncoder passwordEncoder) {
    AppProperties.Security security = properties.security();
    if (DEFAULT_PASSWORD.equals(security.password())) {
      LOG.warn("The REST API uses the default password. Set APP_API_PASSWORD before sharing this app.");
    }
    return new InMemoryUserDetailsManager(User.withUsername(security.username())
        .password(passwordEncoder.encode(security.password()))
        .roles("API")
        .build());
  }

  @Bean
  PasswordEncoder passwordEncoder() {
    return PasswordEncoderFactories.createDelegatingPasswordEncoder();
  }
}
