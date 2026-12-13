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
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;

/**
 * Stateless HTTP Basic security for the REST API and the web dashboard.
 * Health and info endpoints stay open so load balancers and Docker can probe them.
 */
@Configuration
public class SecurityConfig {

  private static final Logger LOG = LoggerFactory.getLogger(SecurityConfig.class);
  static final String DEFAULT_PASSWORD = "api-secret";

  @Bean
  SecurityFilterChain apiSecurity(HttpSecurity http) throws Exception {
    http
        // No cookies or sessions, so no CSRF token; SameOriginFilter blocks cross-site writes instead
        .csrf(csrf -> csrf.disable())
        .addFilterBefore(new SameOriginFilter(), BasicAuthenticationFilter.class)
        .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(
            "default-src 'self'; img-src 'self' data:; frame-ancestors 'none'; form-action 'self'")))
        .authorizeHttpRequests(auth -> auth
            .requestMatchers("/actuator/health/**", "/actuator/info", "/error").permitAll()
            // The customer's tracking page: the link is signed, so it needs no login (OrderTracking)
            .requestMatchers(org.springframework.http.HttpMethod.GET, "/track.html", "/track.js", "/track.css", "/track/*").permitAll()
            // The built-in webhook test receiver: called by the app's webhook sender, like any receiver (TestReceiver)
            .requestMatchers(org.springframework.http.HttpMethod.POST, "/webhook-test/*").permitAll()
            .anyRequest().authenticated()) // includes the dashboard: the browser asks for the login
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
