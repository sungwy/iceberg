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

import com.google.auth.oauth2.GoogleCredentials;
import com.google.auth.oauth2.IdentityPoolCredentials;
import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.apache.iceberg.CatalogProperties;
import org.apache.iceberg.catalog.SessionCatalog;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.exceptions.NotAuthorizedException;
import org.apache.iceberg.relocated.com.google.common.base.Preconditions;
import org.apache.iceberg.relocated.com.google.common.base.Splitter;
import org.apache.iceberg.relocated.com.google.common.base.Strings;
import org.apache.iceberg.relocated.com.google.common.collect.ImmutableList;
import org.apache.iceberg.rest.RESTClient;
import org.apache.iceberg.rest.auth.AuthManager;
import org.apache.iceberg.rest.auth.AuthProperties;
import org.apache.iceberg.rest.auth.AuthSession;
import org.apache.iceberg.rest.auth.AuthSessionCache;
import org.apache.iceberg.util.PropertyUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An authentication manager that uses Google Credentials (typically Application Default
 * Credentials) to create {@link GoogleAuthSession} instances.
 *
 * <p>This manager can be configured with properties such as:
 *
 * <ul>
 *   <li>{@code gcp.auth.credentials-path}: Path to a service account JSON key file. If neither this
 *       property nor {@code gcp.auth.credentials-json} is set, Application Default Credentials will
 *       be used.
 *   <li>{@code gcp.auth.credentials-json}: JSON string of a service account credential. If neither
 *       this property nor {@code gcp.auth.credentials-path} is set, Application Default Credentials
 *       will be used.
 *   <li>{@code gcp.auth.scopes}: Comma-separated list of OAuth scopes to request. Defaults to
 *       "https://www.googleapis.com/auth/cloud-platform".
 *   <li>{@code gcp.auth.sts.audience}: Resource name of the workforce identity pool provider. When
 *       set, each session context must carry a {@code gcp.auth.sts.subject-token} credential, which
 *       is exchanged at the Google Security Token Service for a session of the context's own.
 *   <li>{@code gcp.auth.sts.subject-token-type}: Token type of the subject token. Defaults to
 *       "urn:ietf:params:oauth:token-type:jwt".
 *   <li>{@code gcp.auth.sts.workforce-pool-user-project}: Project sent to the Security Token
 *       Service as {@code options.userProject}.
 *   <li>{@code gcp.auth.sts.token-url}: HTTPS URL of the Security Token Service token endpoint.
 *   <li>{@code gcp.auth.sts.subject-token}: Subject token for the catalog session. When set, the
 *       catalog session exchanges it at the Security Token Service, and neither the credentials
 *       properties nor Application Default Credentials are loaded. An empty value fails.
 * </ul>
 *
 * <p>Settings are read once, from the properties of the first {@code initSession} or {@code
 * catalogSession} call. Settings in session contexts are never read.
 */
public class GoogleAuthManager implements AuthManager {
  private static final Logger LOG = LoggerFactory.getLogger(GoogleAuthManager.class);
  private static final Splitter SPLITTER = Splitter.on(',').trimResults().omitEmptyStrings();
  public static final String DEFAULT_SCOPES = "https://www.googleapis.com/auth/cloud-platform";
  public static final String GCP_CREDENTIALS_PATH_PROPERTY = "gcp.auth.credentials-path";
  public static final String GCP_CREDENTIALS_JSON_PROPERTY = "gcp.auth.credentials-json";
  public static final String GCP_SCOPES_PROPERTY = "gcp.auth.scopes";
  public static final String STS_AUDIENCE = "gcp.auth.sts.audience";
  public static final String STS_SUBJECT_TOKEN_TYPE = "gcp.auth.sts.subject-token-type";
  public static final String STS_SUBJECT_TOKEN_TYPE_DEFAULT =
      "urn:ietf:params:oauth:token-type:jwt";
  public static final String STS_WORKFORCE_POOL_USER_PROJECT =
      "gcp.auth.sts.workforce-pool-user-project";
  public static final String STS_TOKEN_URL = "gcp.auth.sts.token-url";
  public static final String STS_SUBJECT_TOKEN = "gcp.auth.sts.subject-token";
  private final String name;

  private GoogleCredentials credentials;
  private List<String> scopes;
  private String stsAudience;
  private String stsSubjectTokenType;
  private String stsUserProject;
  private String stsTokenUrl;
  private AuthSessionCache contextSessions;
  private boolean initialized = false;

  public GoogleAuthManager(String managerName) {
    this.name = managerName;
  }

  public String name() {
    return name;
  }

  private void initialize(Map<String, String> properties) {
    if (initialized) {
      return;
    }

    String credentialsPath = properties.get(GCP_CREDENTIALS_PATH_PROPERTY);
    String credentialsJson = properties.get(GCP_CREDENTIALS_JSON_PROPERTY);
    boolean useCredentialsPath = credentialsPath != null && !credentialsPath.isEmpty();
    boolean useCredentialsJson = credentialsJson != null && !credentialsJson.isEmpty();
    if (useCredentialsPath && useCredentialsJson) {
      throw new IllegalArgumentException(
          String.format(
              "Cannot specify both %s and %s",
              GCP_CREDENTIALS_PATH_PROPERTY, GCP_CREDENTIALS_JSON_PROPERTY));
    }

    String scopesString = properties.getOrDefault(GCP_SCOPES_PROPERTY, DEFAULT_SCOPES);
    this.scopes =
        Strings.isNullOrEmpty(scopesString)
            ? ImmutableList.of()
            : ImmutableList.copyOf(SPLITTER.splitToList(scopesString));
    initializeSts(properties);
    boolean failOnConflict = failOnCredentialConflict(properties);

    String subjectToken = properties.get(STS_SUBJECT_TOKEN);
    if (subjectToken != null) {
      this.credentials =
          subjectTokenCredentials(
              subjectToken, useCredentialsPath, useCredentialsJson, failOnConflict);
      finishInitialization(properties);
      return;
    }

    try {
      if (useCredentialsPath) {
        LOG.info("Using Google credentials from path: {}", credentialsPath);
        try (FileInputStream credentialsStream = new FileInputStream(credentialsPath)) {
          this.credentials = GoogleCredentials.fromStream(credentialsStream).createScoped(scopes);
        }
      } else if (useCredentialsJson) {
        LOG.info("Using Google credentials from json");
        try (InputStream credentialsStream =
            new ByteArrayInputStream(credentialsJson.getBytes(StandardCharsets.UTF_8))) {
          this.credentials = GoogleCredentials.fromStream(credentialsStream).createScoped(scopes);
        }
      } else {
        LOG.info("Using Application Default Credentials with scopes: {}", scopesString);
        this.credentials = GoogleCredentials.getApplicationDefault().createScoped(scopes);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to load Google credentials", e);
    }

    finishInitialization(properties);
  }

  private GoogleCredentials subjectTokenCredentials(
      String subjectToken,
      boolean useCredentialsPath,
      boolean useCredentialsJson,
      boolean failOnConflict) {
    if (subjectToken.isEmpty()) {
      throw new NotAuthorizedException("Cannot exchange %s: empty value", STS_SUBJECT_TOKEN);
    }

    Preconditions.checkArgument(
        stsAudience != null, "Cannot exchange %s: %s is not set", STS_SUBJECT_TOKEN, STS_AUDIENCE);
    if (useCredentialsPath || useCredentialsJson) {
      reportConflict(
          failOnConflict,
          useCredentialsPath ? GCP_CREDENTIALS_PATH_PROPERTY : GCP_CREDENTIALS_JSON_PROPERTY);
    }

    return newStsCredentials(subjectToken);
  }

  private void initializeSts(Map<String, String> properties) {
    this.stsAudience = Strings.emptyToNull(properties.get(STS_AUDIENCE));
    String subjectTokenType = Strings.emptyToNull(properties.get(STS_SUBJECT_TOKEN_TYPE));
    this.stsSubjectTokenType =
        subjectTokenType != null ? subjectTokenType : STS_SUBJECT_TOKEN_TYPE_DEFAULT;
    this.stsUserProject = Strings.emptyToNull(properties.get(STS_WORKFORCE_POOL_USER_PROJECT));
    this.stsTokenUrl = Strings.emptyToNull(properties.get(STS_TOKEN_URL));
    if (stsTokenUrl != null) {
      URI tokenUri = URI.create(stsTokenUrl);
      Preconditions.checkArgument(
          "https".equalsIgnoreCase(tokenUri.getScheme()) && tokenUri.getHost() != null,
          "Invalid %s: must be an HTTPS URL",
          STS_TOKEN_URL);
    }
  }

  private void finishInitialization(Map<String, String> properties) {
    if (stsAudience != null) {
      this.contextSessions =
          new AuthSessionCache(
              name,
              Duration.ofMillis(
                  PropertyUtil.propertyAsLong(
                      properties,
                      CatalogProperties.AUTH_SESSION_TIMEOUT_MS,
                      CatalogProperties.AUTH_SESSION_TIMEOUT_MS_DEFAULT)));
    }

    this.initialized = true;
  }

  private static boolean failOnCredentialConflict(Map<String, String> properties) {
    String mode =
        properties
            .getOrDefault(
                AuthProperties.CREDENTIAL_CONFLICT, AuthProperties.CREDENTIAL_CONFLICT_DEFAULT)
            .toLowerCase(Locale.ROOT);
    return switch (mode) {
      case AuthProperties.CREDENTIAL_CONFLICT_WARN -> false;
      case AuthProperties.CREDENTIAL_CONFLICT_FAIL -> true;
      default ->
          throw new IllegalArgumentException(
              String.format(
                  "Invalid %s: %s, expected %s or %s",
                  AuthProperties.CREDENTIAL_CONFLICT,
                  mode,
                  AuthProperties.CREDENTIAL_CONFLICT_WARN,
                  AuthProperties.CREDENTIAL_CONFLICT_FAIL));
    };
  }

  private static void reportConflict(boolean failOnConflict, String credentialProperty) {
    if (failOnConflict) {
      throw new IllegalArgumentException(
          String.format(
              "Credential conflict: %s and %s are both set",
              STS_SUBJECT_TOKEN, credentialProperty));
    }

    LOG.error(
        "Credential conflict: {} and {} are both set, using {}",
        STS_SUBJECT_TOKEN,
        credentialProperty,
        STS_SUBJECT_TOKEN);
  }

  private GoogleCredentials newStsCredentials(String subjectToken) {
    IdentityPoolCredentials.Builder builder =
        IdentityPoolCredentials.newBuilder()
            .setAudience(stsAudience)
            .setSubjectTokenType(stsSubjectTokenType)
            .setSubjectTokenSupplier(supplierContext -> subjectToken)
            .setScopes(scopes);
    if (stsUserProject != null) {
      builder.setWorkforcePoolUserProject(stsUserProject);
    }

    if (stsTokenUrl != null) {
      builder.setTokenUrl(stsTokenUrl);
    }

    return builder.build();
  }

  /**
   * Initializes and returns a short-lived session, typically for fetching configuration. This
   * implementation reuses the long-lived catalog session logic.
   */
  @Override
  public AuthSession initSession(RESTClient initClient, Map<String, String> properties) {
    return catalogSession(initClient, properties);
  }

  /**
   * Returns a long-lived session tied to the catalog's lifecycle. This session exchanges {@code
   * gcp.auth.sts.subject-token} when the properties set it, and otherwise uses Google Application
   * Default Credentials or a specified service account.
   *
   * @param sharedClient The long-lived RESTClient (not used by this implementation for credential
   *     fetching).
   * @param properties Configuration properties for the auth manager.
   * @return A {@link GoogleAuthSession}.
   * @throws UncheckedIOException if credential loading fails.
   * @throws NotAuthorizedException if {@code gcp.auth.sts.subject-token} is empty.
   * @throws IllegalArgumentException if {@code gcp.auth.sts.subject-token} is set without {@code
   *     gcp.auth.sts.audience}, or together with a credentials property while {@code
   *     rest.auth.credential-conflict} is {@code fail}.
   */
  @Override
  public AuthSession catalogSession(RESTClient sharedClient, Map<String, String> properties) {
    initialize(properties);
    Preconditions.checkState(
        credentials != null, "GoogleAuthManager not initialized or failed to load credentials");
    return new GoogleAuthSession(credentials);
  }

  /**
   * Returns a session for a specific context.
   *
   * <p>Without {@code gcp.auth.sts.audience}, returns the parent session. With it, returns a
   * session that exchanges the context's {@code gcp.auth.sts.subject-token} credential at the
   * Security Token Service. Sessions are cached by session ID and serve every later context with
   * that ID, so callers must keep a session ID's identity and credentials fixed.
   *
   * @throws NotAuthorizedException if {@code gcp.auth.sts.audience} is set and the context carries
   *     no non-empty {@code gcp.auth.sts.subject-token}.
   */
  @Override
  public AuthSession contextualSession(SessionCatalog.SessionContext context, AuthSession parent) {
    if (stsAudience == null) {
      return parent;
    }

    String subjectToken =
        context.credentials() != null ? context.credentials().get(STS_SUBJECT_TOKEN) : null;
    if (Strings.isNullOrEmpty(subjectToken)) {
      throw new NotAuthorizedException(
          "Cannot create a session for session %s: no %s credential",
          context.sessionId(), STS_SUBJECT_TOKEN);
    }

    return contextSessions.cachedSession(
        context.sessionId(), id -> new GoogleAuthSession(newStsCredentials(subjectToken)));
  }

  /** Returns a session for a specific table or view. Defaults to the catalog session. */
  @Override
  public AuthSession tableSession(
      TableIdentifier table, Map<String, String> properties, AuthSession parent) {
    return parent;
  }

  /** Closes the manager and its context sessions. */
  @Override
  public void close() {
    if (contextSessions != null) {
      contextSessions.close();
    }
  }
}
