/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.iceberg.gcp.auth;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.apache.iceberg.catalog.Catalog;
import org.apache.iceberg.relocated.com.google.common.collect.ImmutableList;
import org.apache.iceberg.relocated.com.google.common.collect.ImmutableMap;
import org.apache.iceberg.relocated.com.google.common.collect.ImmutableSet;
import org.apache.iceberg.relocated.com.google.common.collect.Maps;
import org.apache.iceberg.relocated.com.google.common.collect.Sets;
import org.apache.iceberg.relocated.com.google.common.io.CharStreams;
import org.apache.iceberg.rest.RESTCatalogAdapter;
import org.apache.iceberg.rest.RESTCatalogServlet;
import org.apache.iceberg.rest.responses.ConfigResponse;
import org.apache.iceberg.rest.responses.ConfigResponseParser;
import org.apache.iceberg.rest.responses.ErrorResponse;
import org.apache.iceberg.rest.responses.ErrorResponseParser;
import org.apache.iceberg.util.JsonUtil;
import org.eclipse.jetty.ee10.servlet.FilterHolder;
import org.eclipse.jetty.ee10.servlet.ServletContextHandler;
import org.eclipse.jetty.ee10.servlet.ServletHolder;
import org.eclipse.jetty.server.Server;

/**
 * One HTTP server with a REST catalog, a stub of the Google Security Token Service (STS) token
 * exchange for workforce identity federation, and a stub of the Google OAuth token endpoint for the
 * catalog's own credentials.
 *
 * <p>The STS stub follows the STS reference for {@code POST https://sts.googleapis.com/v1/token}
 * and the workforce identity federation guide:
 *
 * <ul>
 *   <li>form-encoded RFC 8693 parameters; {@code audience}, {@code scope}, {@code
 *       requested_token_type}, {@code subject_token} and {@code subject_token_type} are required;
 *   <li>{@code requested_token_type} is {@code access_token} or {@code
 *       access_boundary_intermediary_token};
 *   <li>no {@code Authorization} header;
 *   <li>{@code options} is a serialized JSON object; workforce requests carry {@code userProject};
 *   <li>the response has {@code access_token}, {@code issued_token_type}, {@code token_type} {@code
 *       Bearer} and {@code expires_in}, and no refresh token.
 * </ul>
 *
 * <p>Subject tokens are opaque strings that this server issues and tracks. The catalog accepts only
 * access tokens that this server issued and that are active, and records the principal of every
 * request.
 */
class GoogleStsServer implements AutoCloseable {
  static final String POOL = "example-pool";
  static final String AUDIENCE =
      "//iam.googleapis.com/locations/global/workforcePools/" + POOL + "/providers/corp-idp";
  static final String USER_PROJECT = "123456789";
  static final String CLOUD_PLATFORM = "https://www.googleapis.com/auth/cloud-platform";
  static final String CATALOG_PRINCIPAL = "serviceAccount:catalog@project.iam.gserviceaccount.com";
  static final String TOKEN_EXCHANGE = "urn:ietf:params:oauth:grant-type:token-exchange";
  static final String ACCESS_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:access_token";
  static final String ID_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:id_token";
  static final String JWT_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:jwt";
  static final String INVALID_SUBJECT_DESCRIPTION = "The subject token is invalid or expired.";

  private static final String CATALOG_CLIENT_ID = "catalog-client";
  private static final String CATALOG_CLIENT_SECRET = "catalog-client-secret";
  private static final String CATALOG_REFRESH_TOKEN = "catalog-refresh-token";
  private static final String CONFIG_PATH = "/v1/config";
  private static final Pattern LOAD_TABLE_PATH =
      Pattern.compile("/v1/namespaces/[^/]+/tables/[^/]+");
  private static final Set<String> SUBJECT_TOKEN_TYPES =
      ImmutableSet.of(JWT_TOKEN_TYPE, ID_TOKEN_TYPE, ACCESS_TOKEN_TYPE);
  private static final Set<String> REQUESTED_TOKEN_TYPES =
      ImmutableSet.of(
          ACCESS_TOKEN_TYPE, "urn:ietf:params:oauth:token-type:access_boundary_intermediary_token");

  private final Map<String, Grant> issued = Maps.newConcurrentMap();
  private final Map<String, Grant> subjectTokens = Maps.newConcurrentMap();
  private final Set<String> disabledSubjects = Sets.newConcurrentHashSet();
  private final List<Map<String, String>> stsRequests = new CopyOnWriteArrayList<>();
  private final List<Map<String, String>> oauthRequests = new CopyOnWriteArrayList<>();
  private final List<CatalogRequest> catalogRequests = new CopyOnWriteArrayList<>();
  private final AtomicInteger counter = new AtomicInteger();
  private volatile Duration federatedLifetime = Duration.ofHours(1);
  private volatile Map<String, String> configOverrides = ImmutableMap.of();
  private final Server server;
  private final URI baseUri;

  private record Grant(String principal, Instant expiresAt) {
    boolean isActive() {
      return expiresAt.isAfter(Instant.now());
    }
  }

  private record CatalogRequest(String method, String path, String principal) {}

  GoogleStsServer(Catalog backend) throws Exception {
    ServletContextHandler context = new ServletContextHandler(ServletContextHandler.NO_SESSIONS);
    context.addServlet(
        new ServletHolder(new RESTCatalogServlet(new RESTCatalogAdapter(backend))), "/v1/*");
    context.addFilter(
        new FilterHolder(new CatalogAuthFilter()), "/v1/*", EnumSet.of(DispatcherType.REQUEST));
    context.addServlet(new ServletHolder(new Sts()), "/sts/v1/token");
    context.addServlet(new ServletHolder(new OAuthTokenEndpoint()), "/oauth2/token");
    this.server = new Server(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
    server.setHandler(context);
    server.start();
    this.baseUri = server.getURI();
  }

  URI catalogUri() {
    return baseUri;
  }

  URI stsUri() {
    return baseUri.resolve("sts/v1/token");
  }

  /** An {@code authorized_user} credential whose token endpoint is this server. */
  String catalogCredentialsJson() {
    try {
      return JsonUtil.mapper()
          .writeValueAsString(
              ImmutableMap.of(
                  "type", "authorized_user",
                  "client_id", CATALOG_CLIENT_ID,
                  "client_secret", CATALOG_CLIENT_SECRET,
                  "refresh_token", CATALOG_REFRESH_TOKEN,
                  "token_uri", baseUri.resolve("oauth2/token").toString()));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Issues an opaque subject token for a user, as the identity provider would in hop 1. */
  String subjectToken(String subject, Duration lifetime) {
    String token = "idp-" + subject + "-" + counter.incrementAndGet();
    subjectTokens.put(token, new Grant(subject, Instant.now().plus(lifetime)));
    return token;
  }

  /** Expires a subject token now. */
  void expireSubjectToken(String token) {
    Grant grant = subjectTokens.get(token);
    subjectTokens.put(token, new Grant(grant.principal(), Instant.now().minusSeconds(1)));
  }

  /** The identity provider disables the user: STS rejects the user's subject tokens. */
  void disableSubject(String subject) {
    disabledSubjects.add(subject);
  }

  static String principal(String subject) {
    return "principal://iam.googleapis.com/locations/global/workforcePools/"
        + POOL
        + "/subject/"
        + subject;
  }

  void federatedLifetime(Duration lifetime) {
    this.federatedLifetime = lifetime;
  }

  /** Overrides that the catalog returns from its config endpoint. */
  void configOverrides(Map<String, String> overrides) {
    this.configOverrides = ImmutableMap.copyOf(overrides);
  }

  String principalOf(String token) {
    Grant grant = token == null ? null : issued.get(token);
    return grant == null ? null : grant.principal();
  }

  Instant expiresAt(String token) {
    return issued.get(token).expiresAt();
  }

  List<Map<String, String>> stsRequests() {
    return ImmutableList.copyOf(stsRequests);
  }

  List<Map<String, String>> oauthRequests() {
    return ImmutableList.copyOf(oauthRequests);
  }

  /** Returns the principal of each config request, in arrival order; null for a rejected one. */
  List<String> configPrincipals() {
    return catalogPrincipals(path -> CONFIG_PATH.equals(path));
  }

  /**
   * Returns the principal of each load table request, in arrival order; null for a rejected one.
   */
  List<String> loadTablePrincipals() {
    return catalogPrincipals(path -> LOAD_TABLE_PATH.matcher(path).matches());
  }

  private List<String> catalogPrincipals(Predicate<String> pathMatches) {
    return catalogRequests.stream()
        .filter(request -> "GET".equals(request.method()) && pathMatches.test(request.path()))
        .map(CatalogRequest::principal)
        .collect(Collectors.toList());
  }

  @Override
  public void close() throws Exception {
    server.stop();
    server.join();
  }

  private String issue(String principal, Duration lifetime) {
    String token = "ya29." + counter.incrementAndGet();
    issued.put(token, new Grant(principal, Instant.now().plus(lifetime)));
    return token;
  }

  private String activePrincipal(String token) {
    Grant grant = token == null ? null : issued.get(token);
    return grant != null && grant.isActive() ? grant.principal() : null;
  }

  private String subjectPrincipal(String token) {
    Grant grant = token == null ? null : subjectTokens.get(token);
    if (grant == null || !grant.isActive() || disabledSubjects.contains(grant.principal())) {
      return null;
    }

    return principal(grant.principal());
  }

  private class CatalogAuthFilter implements Filter {
    @Override
    public void doFilter(
        ServletRequest servletRequest, ServletResponse servletResponse, FilterChain chain)
        throws IOException, ServletException {
      HttpServletRequest request = (HttpServletRequest) servletRequest;
      HttpServletResponse response = (HttpServletResponse) servletResponse;
      String path = request.getRequestURI();
      String authorization = request.getHeader("Authorization");
      String token =
          authorization != null && authorization.startsWith("Bearer ")
              ? authorization.substring("Bearer ".length())
              : null;
      String principal = activePrincipal(token);
      catalogRequests.add(new CatalogRequest(request.getMethod(), path, principal));
      if (principal == null) {
        response.setStatus(401);
        response.setContentType("application/json");
        response
            .getWriter()
            .write(
                ErrorResponseParser.toJson(
                    ErrorResponse.builder()
                        .responseCode(401)
                        .withType("NotAuthorizedException")
                        .withMessage("Not authorized: unknown or expired token")
                        .build()));
      } else if (CONFIG_PATH.equals(path) && !configOverrides.isEmpty()) {
        response.setStatus(200);
        response.setContentType("application/json");
        response
            .getWriter()
            .write(
                ConfigResponseParser.toJson(
                    ConfigResponse.builder().withOverrides(configOverrides).build()));
      } else {
        chain.doFilter(request, response);
      }
    }
  }

  private class Sts extends HttpServlet {
    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response)
        throws IOException {
      Map<String, String> params = Maps.newLinkedHashMap();
      String contentType = String.valueOf(request.getContentType());
      params.put("content-type", contentType);
      params.put(
          "authorization", request.getHeader("Authorization") != null ? "present" : "absent");
      if (contentType.startsWith("application/x-www-form-urlencoded")) {
        params.putAll(formParameters(request));
      }

      stsRequests.add(params);
      String failure = validate(params);
      if (failure != null) {
        int separator = failure.indexOf(':');
        error(params, response, failure.substring(0, separator), failure.substring(separator + 2));
        return;
      }

      String principal = subjectPrincipal(params.get("subject_token"));
      if (principal == null) {
        error(params, response, "invalid_grant", INVALID_SUBJECT_DESCRIPTION);
        return;
      }

      String token = issue(principal, federatedLifetime);
      params.put("status", "200");
      params.put("issued", token);
      write(
          response,
          200,
          ImmutableMap.<String, Object>of(
              "access_token",
              token,
              "issued_token_type",
              params.get("requested_token_type"),
              "token_type",
              "Bearer",
              "expires_in",
              federatedLifetime.toSeconds()));
    }

    @SuppressWarnings("checkstyle:CyclomaticComplexity")
    private String validate(Map<String, String> params) {
      if (!params.get("content-type").startsWith("application/x-www-form-urlencoded")) {
        return "invalid_request: form encoding expected by the stub";
      } else if ("present".equals(params.get("authorization"))) {
        return "invalid_request: do not send the Authorization header";
      } else if (!TOKEN_EXCHANGE.equals(params.get("grant_type"))) {
        return "unsupported_grant_type: grant_type must be token-exchange";
      } else if (!AUDIENCE.equals(params.get("audience"))) {
        return "invalid_request: audience must name a provider of the workforce pool";
      } else if (params.get("scope") == null
          || !List.of(params.get("scope").split(" ")).contains(CLOUD_PLATFORM)) {
        return "invalid_scope: scope is required";
      } else if (!REQUESTED_TOKEN_TYPES.contains(params.get("requested_token_type"))) {
        return "invalid_request: unsupported requested_token_type";
      } else if (params.get("subject_token") == null
          || !SUBJECT_TOKEN_TYPES.contains(params.get("subject_token_type"))) {
        return "invalid_request: subject_token and a supported subject_token_type are required";
      }

      String userProject = null;
      if (params.containsKey("options")) {
        try {
          Object value =
              JsonUtil.mapper().readValue(params.get("options"), Map.class).get("userProject");
          userProject = value == null ? null : value.toString();
        } catch (IOException e) {
          return "invalid_request: options must be a serialized JSON object";
        }
      }

      if (!USER_PROJECT.equals(userProject)) {
        return "invalid_request: options.userProject is required for workforce pools";
      }

      return null;
    }
  }

  private class OAuthTokenEndpoint extends HttpServlet {
    @Override
    protected void doPost(HttpServletRequest request, HttpServletResponse response)
        throws IOException {
      Map<String, String> params = Maps.newLinkedHashMap(formParameters(request));
      oauthRequests.add(params);
      if (!"refresh_token".equals(params.get("grant_type"))
          || !CATALOG_REFRESH_TOKEN.equals(params.get("refresh_token"))
          || !CATALOG_CLIENT_ID.equals(params.get("client_id"))
          || !CATALOG_CLIENT_SECRET.equals(params.get("client_secret"))) {
        error(params, response, "invalid_grant", "Bad refresh token or client");
      } else {
        params.put("status", "200");
        write(
            response,
            200,
            ImmutableMap.<String, Object>of(
                "access_token", issue(CATALOG_PRINCIPAL, Duration.ofHours(1)),
                "token_type", "Bearer",
                "expires_in", Duration.ofHours(1).toSeconds()));
      }
    }
  }

  private static void error(
      Map<String, String> params, HttpServletResponse response, String code, String description)
      throws IOException {
    params.put("status", "400");
    params.put("error", code);
    write(
        response,
        400,
        ImmutableMap.<String, Object>of("error", code, "error_description", description));
  }

  private static void write(HttpServletResponse response, int status, Map<String, Object> body)
      throws IOException {
    response.setStatus(status);
    response.setContentType("application/json");
    response.setHeader("Cache-Control", "no-store");
    response.getWriter().write(JsonUtil.mapper().writeValueAsString(body));
  }

  private static Map<String, String> formParameters(HttpServletRequest request) throws IOException {
    Map<String, String> parameters = Maps.newLinkedHashMap();
    for (String pair : CharStreams.toString(request.getReader()).split("&")) {
      if (!pair.isEmpty()) {
        int separator = pair.indexOf('=');
        String name = separator < 0 ? pair : pair.substring(0, separator);
        String value = separator < 0 ? "" : pair.substring(separator + 1);
        parameters.putIfAbsent(
            URLDecoder.decode(name, StandardCharsets.UTF_8),
            URLDecoder.decode(value, StandardCharsets.UTF_8));
      }
    }

    return parameters;
  }
}
