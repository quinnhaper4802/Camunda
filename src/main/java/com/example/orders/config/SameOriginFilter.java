package com.example.orders.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Blocks cross-site requests that change data (CSRF protection for the dashboard).
 *
 * <p>Once you log in to the dashboard, the browser remembers the HTTP Basic credentials and
 * would send them with any request to this app, even one triggered by another website. Browsers
 * mark such requests with the {@code Sec-Fetch-Site} and {@code Origin} headers, so this filter
 * rejects POST/PUT/PATCH/DELETE requests that come from another site. Scripts and API clients
 * (PowerShell, curl) send neither header and are not affected.
 */
public class SameOriginFilter extends OncePerRequestFilter {

  private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");
  private static final Set<String> ALLOWED_FETCH_SITES = Set.of("same-origin", "none");

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
      FilterChain chain) throws ServletException, IOException {
    if (SAFE_METHODS.contains(request.getMethod()) || isSameOrigin(request)) {
      chain.doFilter(request, response);
      return;
    }
    response.setStatus(HttpStatus.FORBIDDEN.value());
    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    response.getWriter().write("""
        {"title":"Cross-site request blocked","status":403,\
        "detail":"Requests that change data must come from this app's own pages or from an API client."}""");
  }

  static boolean isSameOrigin(HttpServletRequest request) {
    String fetchSite = request.getHeader("Sec-Fetch-Site");
    if (fetchSite != null) {
      return ALLOWED_FETCH_SITES.contains(fetchSite);
    }
    String origin = request.getHeader("Origin");
    if (origin == null) {
      return true; // not sent by a browser (or an old browser on a same-origin GET-like request)
    }
    return origin.equalsIgnoreCase(ownOrigin(request));
  }

  /** scheme://host[:port] of this app as the browser sees it (the port is left out if it's the default). */
  static String ownOrigin(HttpServletRequest request) {
    String scheme = request.getScheme();
    int port = request.getServerPort();
    boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
    return scheme + "://" + request.getServerName() + (defaultPort ? "" : ":" + port);
  }
}
