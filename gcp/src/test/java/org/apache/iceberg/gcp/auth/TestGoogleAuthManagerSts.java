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

import static org.apache.iceberg.gcp.auth.GoogleStsServer.ACCESS_TOKEN_TYPE;
import static org.apache.iceberg.gcp.auth.GoogleStsServer.AUDIENCE;
import static org.apache.iceberg.gcp.auth.GoogleStsServer.CATALOG_PRINCIPAL;
import static org.apache.iceberg.gcp.auth.GoogleStsServer.CLOUD_PLATFORM;
import static org.apache.iceberg.gcp.auth.GoogleStsServer.ID_TOKEN_TYPE;
import static org.apache.iceberg.gcp.auth.GoogleStsServer.JWT_TOKEN_TYPE;
import static org.apache.iceberg.gcp.auth.GoogleStsServer.TOKEN_EXCHANGE;
import static org.apache.iceberg.gcp.auth.GoogleStsServer.USER_PROJECT;
import static org.apache.iceberg.gcp.auth.GoogleStsServer.principal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;

import com.google.auth.oauth2.GoogleCredentials;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.apache.iceberg.CatalogProperties;
import org.apache.iceberg.Schema;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.SessionCatalog.SessionContext;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.exceptions.NotAuthorizedException;
import org.apache.iceberg.inmemory.InMemoryCatalog;
import org.apache.iceberg.inmemory.InMemoryFileIO;
import org.apache.iceberg.relocated.com.google.common.collect.ImmutableMap;
import org.apache.iceberg.rest.HTTPHeaders;
import org.apache.iceberg.rest.HTTPRequest;
import org.apache.iceberg.rest.ImmutableHTTPRequest;
import org.apache.iceberg.rest.RESTSessionCatalog;
import org.apache.iceberg.rest.auth.AuthProperties;
import org.apache.iceberg.rest.auth.AuthSession;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

public class TestGoogleAuthManagerSts {
  private static final Namespace NAMESPACE = Namespace.of("ns");
  private static final TableIdentifier TABLE = TableIdentifier.of(NAMESPACE, "t");
  private static final Schema SCHEMA =
      new Schema(Types.NestedField.required(1, "id", Types.LongType.get()));
  private static final HTTPRequest REQUEST =
      ImmutableHTTPRequest.builder()
          .baseUri(URI.create("http://localhost/catalog"))
          .method(HTTPRequest.HTTPMethod.GET)
          .path("v1/config")
          .build();
  private static final String OVERRIDE_STS_URL = "https://sts.example.com/v1/token";

  @TempDir private Path temp;
  private InMemoryCatalog backend;
  private GoogleStsServer server;
  private RESTSessionCatalog catalog;
  private GoogleAuthManager workerManager;
  private RedirectingTransport transport;

  @BeforeEach
  public void before() throws Exception {
    this.backend = new InMemoryCatalog();
    backend.initialize("backend", Map.of(CatalogProperties.WAREHOUSE_LOCATION, temp.toString()));
    backend.createNamespace(NAMESPACE);
    backend.createTable(TABLE, SCHEMA);
    this.server = new GoogleStsServer(backend);
    this.transport =
        new RedirectingTransport(server.stsUri(), RedirectingTransport.STS_URL, OVERRIDE_STS_URL);
    RedirectingTransportFactory.install(transport);
  }

  @AfterEach
  public void after() throws Exception {
    RedirectingTransportFactory.uninstall();
    if (catalog != null) {
      catalog.close();
    }

    if (workerManager != null) {
      workerManager.close();
    }

    server.close();
    backend.close();
  }

  private ImmutableMap.Builder<String, String> clientProperties() {
    return ImmutableMap.<String, String>builder()
        .put(CatalogProperties.URI, server.catalogUri().toString())
        .put(AuthProperties.AUTH_TYPE, GoogleAuthManager.class.getName())
        .put(CatalogProperties.FILE_IO_IMPL, InMemoryFileIO.class.getName())
        .put(GoogleAuthManager.GCP_CREDENTIALS_JSON_PROPERTY, server.catalogCredentialsJson());
  }

  private RESTSessionCatalog coordinator() {
    return coordinator(
        clientProperties()
            .put(GoogleAuthManager.STS_AUDIENCE, AUDIENCE)
            .put(GoogleAuthManager.STS_WORKFORCE_POOL_USER_PROJECT, USER_PROJECT)
            .buildOrThrow());
  }

  private RESTSessionCatalog coordinator(Map<String, String> properties) {
    this.catalog = new RESTSessionCatalog();
    catalog.initialize("lakehouse", properties);
    return catalog;
  }

  private static ImmutableMap.Builder<String, String> workerProperties(String subjectToken) {
    return ImmutableMap.<String, String>builder()
        .put(GoogleAuthManager.STS_AUDIENCE, AUDIENCE)
        .put(GoogleAuthManager.STS_WORKFORCE_POOL_USER_PROJECT, USER_PROJECT)
        .put(GoogleAuthManager.STS_SUBJECT_TOKEN, subjectToken);
  }

  private AuthSession worker(Map<String, String> properties) {
    this.workerManager = new GoogleAuthManager("gcs-credentials-refresh");
    return workerManager.catalogSession(null, properties);
  }

  private static SessionContext context(String sessionId, String user, String subjectToken) {
    return new SessionContext(
        sessionId,
        user,
        ImmutableMap.of(GoogleAuthManager.STS_SUBJECT_TOKEN, subjectToken),
        ImmutableMap.of());
  }

  private SessionContext userContext(String user) {
    return context(user + "-q1", user, server.subjectToken(user, Duration.ofHours(1)));
  }

  private static String bearer(HTTPRequest request) {
    return request
        .headers()
        .firstEntry("Authorization")
        .map(HTTPHeaders.HTTPHeader::value)
        .map(value -> value.substring("Bearer ".length()))
        .orElse(null);
  }

  private List<Map<String, String>> exchanges() {
    return server.stsRequests();
  }

  @Test
  public void contextualSessionExchangesSubjectToken() {
    String subjectToken = server.subjectToken("alice", Duration.ofHours(1));

    coordinator().loadTable(context("alice-q1", "alice", subjectToken), TABLE);

    assertThat(server.configPrincipals()).containsExactly(CATALOG_PRINCIPAL);
    assertThat(server.loadTablePrincipals()).containsExactly(principal("alice"));
    assertThat(exchanges())
        .singleElement()
        .satisfies(request -> assertThat(request).containsEntry("subject_token", subjectToken));
  }

  @Test
  public void usersGetTheirOwnTokens() {
    RESTSessionCatalog sessionCatalog = coordinator();

    sessionCatalog.loadTable(userContext("alice"), TABLE);
    sessionCatalog.loadTable(userContext("bob"), TABLE);

    assertThat(server.loadTablePrincipals()).containsExactly(principal("alice"), principal("bob"));
  }

  @Test
  public void contextualSessionIsCachedPerSessionId() {
    RESTSessionCatalog sessionCatalog = coordinator();
    SessionContext context = userContext("alice");

    sessionCatalog.loadTable(context, TABLE);
    sessionCatalog.loadTable(context, TABLE);

    assertThat(server.loadTablePrincipals())
        .containsExactly(principal("alice"), principal("alice"));
    assertThat(exchanges()).hasSize(1);
  }

  private static Stream<Arguments> contextsWithoutSubjectToken() {
    return Stream.of(
        Arguments.of(
            named(
                "identity without credentials",
                new SessionContext("carol-q1", "carol", ImmutableMap.of(), ImmutableMap.of()))),
        Arguments.of(named("identity with an empty value", context("carol-q2", "carol", ""))),
        Arguments.of(
            named(
                "no identity",
                new SessionContext("anonymous-q3", null, ImmutableMap.of(), ImmutableMap.of()))),
        Arguments.of(named("empty context", SessionContext.createEmpty())));
  }

  @ParameterizedTest
  @MethodSource("contextsWithoutSubjectToken")
  public void contextWithoutSubjectTokenFails(SessionContext context) {
    RESTSessionCatalog sessionCatalog = coordinator();

    assertThatThrownBy(() -> sessionCatalog.loadTable(context, TABLE))
        .isInstanceOf(NotAuthorizedException.class)
        .hasMessageContaining(context.sessionId())
        .hasMessageContaining(GoogleAuthManager.STS_SUBJECT_TOKEN);
    assertThat(server.loadTablePrincipals()).isEmpty();
    assertThat(exchanges()).isEmpty();
  }

  @Test
  public void catalogSessionExchangesSubjectTokenFromProperties() {
    String subjectToken = server.subjectToken("alice", Duration.ofHours(1));
    try (MockedStatic<GoogleCredentials> credentials =
        Mockito.mockStatic(GoogleCredentials.class, Mockito.CALLS_REAL_METHODS)) {
      AuthSession session = worker(workerProperties(subjectToken).buildOrThrow());

      assertThat(server.principalOf(bearer(session.authenticate(REQUEST))))
          .isEqualTo(principal("alice"));
      credentials.verify(GoogleCredentials::getApplicationDefault, never());
      credentials.verify(() -> GoogleCredentials.fromStream(any(InputStream.class)), never());
    }

    assertThat(server.oauthRequests()).isEmpty();
    assertThat(exchanges())
        .singleElement()
        .satisfies(request -> assertThat(request).containsEntry("subject_token", subjectToken));
  }

  @Test
  public void catalogSessionRejectsEmptySubjectToken() {
    try (MockedStatic<GoogleCredentials> credentials =
        Mockito.mockStatic(GoogleCredentials.class, Mockito.CALLS_REAL_METHODS)) {
      assertThatThrownBy(() -> worker(workerProperties("").buildOrThrow()))
          .isInstanceOf(NotAuthorizedException.class)
          .hasMessage("Cannot exchange %s: empty value", GoogleAuthManager.STS_SUBJECT_TOKEN);
      credentials.verify(GoogleCredentials::getApplicationDefault, never());
    }

    assertThat(exchanges()).isEmpty();
  }

  @Test
  public void catalogSessionSubjectTokenWithoutAudienceFails() {
    Map<String, String> properties =
        ImmutableMap.of(
            GoogleAuthManager.STS_SUBJECT_TOKEN, server.subjectToken("alice", Duration.ofHours(1)));

    assertThatThrownBy(() -> worker(properties))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Cannot exchange %s: %s is not set",
            GoogleAuthManager.STS_SUBJECT_TOKEN, GoogleAuthManager.STS_AUDIENCE);
    assertThat(exchanges()).isEmpty();
  }

  @Test
  public void catalogSessionSubjectTokenConflictWarns() {
    AuthSession session =
        worker(
            workerProperties(server.subjectToken("alice", Duration.ofHours(1)))
                .put(
                    GoogleAuthManager.GCP_CREDENTIALS_JSON_PROPERTY,
                    server.catalogCredentialsJson())
                .buildOrThrow());

    assertThat(server.principalOf(bearer(session.authenticate(REQUEST))))
        .isEqualTo(principal("alice"));
    assertThat(server.oauthRequests()).isEmpty();
  }

  @Test
  public void catalogSessionSubjectTokenConflictFails() {
    Map<String, String> properties =
        workerProperties(server.subjectToken("alice", Duration.ofHours(1)))
            .put(GoogleAuthManager.GCP_CREDENTIALS_JSON_PROPERTY, server.catalogCredentialsJson())
            .put(AuthProperties.CREDENTIAL_CONFLICT, AuthProperties.CREDENTIAL_CONFLICT_FAIL)
            .buildOrThrow();

    assertThatThrownBy(() -> worker(properties))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Credential conflict: %s and %s are both set",
            GoogleAuthManager.STS_SUBJECT_TOKEN, GoogleAuthManager.GCP_CREDENTIALS_JSON_PROPERTY);
    assertThat(exchanges()).isEmpty();
    assertThat(server.oauthRequests()).isEmpty();
  }

  @Test
  public void stsRequestFollowsGoogleFormat() {
    String subjectToken = server.subjectToken("alice", Duration.ofHours(1));
    String bigQuery = "https://www.googleapis.com/auth/bigquery";
    AuthSession session =
        worker(
            workerProperties(subjectToken)
                .put(GoogleAuthManager.GCP_SCOPES_PROPERTY, CLOUD_PLATFORM + "," + bigQuery)
                .buildOrThrow());

    session.authenticate(REQUEST);

    assertThat(exchanges())
        .singleElement()
        .satisfies(
            request -> {
              assertThat(request)
                  .containsEntry("status", "200")
                  .containsEntry("authorization", "absent")
                  .containsEntry("grant_type", TOKEN_EXCHANGE)
                  .containsEntry("audience", AUDIENCE)
                  .containsEntry("scope", CLOUD_PLATFORM + " " + bigQuery)
                  .containsEntry("requested_token_type", ACCESS_TOKEN_TYPE)
                  .containsEntry("subject_token_type", JWT_TOKEN_TYPE)
                  .containsEntry("subject_token", subjectToken)
                  .containsEntry("options", "{\"userProject\":\"" + USER_PROJECT + "\"}")
                  .doesNotContainKeys("actor_token", "client_id", "client_secret");
              assertThat(request.get("content-type"))
                  .startsWith("application/x-www-form-urlencoded");
            });
    assertThat(transport.requestedUrls()).containsOnly(RedirectingTransport.STS_URL);
  }

  @Test
  public void subjectTokenTypeIsConfigurable() {
    AuthSession session =
        worker(
            workerProperties(server.subjectToken("alice", Duration.ofHours(1)))
                .put(GoogleAuthManager.STS_SUBJECT_TOKEN_TYPE, ID_TOKEN_TYPE)
                .buildOrThrow());

    session.authenticate(REQUEST);

    assertThat(exchanges())
        .singleElement()
        .satisfies(
            request -> assertThat(request).containsEntry("subject_token_type", ID_TOKEN_TYPE));
  }

  @Test
  public void emptySubjectTokenTypeUsesDefault() {
    AuthSession session =
        worker(
            workerProperties(server.subjectToken("alice", Duration.ofHours(1)))
                .put(GoogleAuthManager.STS_SUBJECT_TOKEN_TYPE, "")
                .buildOrThrow());

    session.authenticate(REQUEST);

    assertThat(exchanges())
        .singleElement()
        .satisfies(
            request -> assertThat(request).containsEntry("subject_token_type", JWT_TOKEN_TYPE));
  }

  @Test
  public void invalidCredentialConflictModeFailsWithoutConflict() {
    Map<String, String> properties =
        workerProperties(server.subjectToken("alice", Duration.ofHours(1)))
            .put(AuthProperties.CREDENTIAL_CONFLICT, "fial")
            .buildOrThrow();

    assertThatThrownBy(() -> worker(properties))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid %s: fial, expected warn or fail", AuthProperties.CREDENTIAL_CONFLICT);
  }

  @Test
  public void tokenUrlOverrideIsUsed() {
    AuthSession session =
        worker(
            workerProperties(server.subjectToken("alice", Duration.ofHours(1)))
                .put(GoogleAuthManager.STS_TOKEN_URL, OVERRIDE_STS_URL)
                .buildOrThrow());

    session.authenticate(REQUEST);

    assertThat(transport.requestedUrls()).containsOnly(OVERRIDE_STS_URL);
  }

  @Test
  public void nonHttpsTokenUrlIsRejected() {
    Map<String, String> properties =
        workerProperties(server.subjectToken("alice", Duration.ofHours(1)))
            .put(GoogleAuthManager.STS_TOKEN_URL, "http://sts.example.com/v1/token")
            .buildOrThrow();

    assertThatThrownBy(() -> worker(properties))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid %s: must be an HTTPS URL", GoogleAuthManager.STS_TOKEN_URL);
  }

  @Test
  public void renewalExchangesTheSameSubjectAgain() {
    server.federatedLifetime(Duration.ofSeconds(4));
    String subjectToken = server.subjectToken("alice", Duration.ofHours(1));
    AuthSession session = worker(workerProperties(subjectToken).buildOrThrow());

    String first = bearer(session.authenticate(REQUEST));
    String renewed = bearer(session.authenticate(REQUEST));

    assertThat(renewed).isNotEqualTo(first);
    assertThat(server.principalOf(renewed)).isEqualTo(principal("alice"));
    assertThat(exchanges())
        .hasSize(2)
        .allSatisfy(request -> assertThat(request).containsEntry("subject_token", subjectToken));
  }

  @Test
  public void sessionKeepsItsTokenUntilExpiresIn() {
    server.federatedLifetime(Duration.ofMinutes(30));
    AuthSession session =
        worker(workerProperties(server.subjectToken("alice", Duration.ofHours(1))).buildOrThrow());

    String first = bearer(session.authenticate(REQUEST));
    String second = bearer(session.authenticate(REQUEST));

    assertThat(second).isEqualTo(first);
    assertThat(exchanges()).hasSize(1);
  }

  @Test
  public void rejectedSubjectFails() {
    server.federatedLifetime(Duration.ofSeconds(4));
    AuthSession session =
        worker(workerProperties(server.subjectToken("alice", Duration.ofHours(1))).buildOrThrow());
    session.authenticate(REQUEST);
    server.disableSubject("alice");

    assertThatThrownBy(() -> session.authenticate(REQUEST))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessage("Failed to refresh Google access token");
    assertThat(exchanges())
        .last()
        .satisfies(request -> assertThat(request).containsEntry("error", "invalid_grant"));
  }

  @Test
  public void expiredSubjectTokenFails() {
    server.federatedLifetime(Duration.ofSeconds(4));
    String subjectToken = server.subjectToken("alice", Duration.ofHours(1));
    AuthSession session = worker(workerProperties(subjectToken).buildOrThrow());
    session.authenticate(REQUEST);
    server.expireSubjectToken(subjectToken);

    assertThatThrownBy(() -> session.authenticate(REQUEST))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessage("Failed to refresh Google access token");
    assertThat(exchanges())
        .last()
        .satisfies(request -> assertThat(request).containsEntry("error", "invalid_grant"));
  }

  @Test
  public void contextCannotConfigureTheManager() {
    Map<String, String> settings =
        ImmutableMap.of(
            GoogleAuthManager.STS_SUBJECT_TOKEN,
            server.subjectToken("alice", Duration.ofHours(1)),
            GoogleAuthManager.STS_AUDIENCE,
            "//iam.googleapis.com/locations/global/workforcePools/other/providers/p",
            GoogleAuthManager.STS_TOKEN_URL,
            OVERRIDE_STS_URL,
            GoogleAuthManager.STS_SUBJECT_TOKEN_TYPE,
            ID_TOKEN_TYPE,
            GoogleAuthManager.GCP_CREDENTIALS_JSON_PROPERTY,
            "{}");

    coordinator().loadTable(new SessionContext("alice-q1", "alice", settings, settings), TABLE);

    assertThat(exchanges())
        .singleElement()
        .satisfies(
            request ->
                assertThat(request)
                    .containsEntry("audience", AUDIENCE)
                    .containsEntry("subject_token_type", JWT_TOKEN_TYPE));
    assertThat(transport.requestedUrls()).containsOnly(RedirectingTransport.STS_URL);
    assertThat(server.loadTablePrincipals()).containsExactly(principal("alice"));
  }

  @Test
  public void serverConfigCannotChangeStsSettings() {
    server.configOverrides(
        ImmutableMap.of(
            GoogleAuthManager.STS_AUDIENCE,
            "//iam.googleapis.com/locations/global/workforcePools/other/providers/p",
            GoogleAuthManager.STS_TOKEN_URL,
            OVERRIDE_STS_URL,
            GoogleAuthManager.STS_SUBJECT_TOKEN_TYPE,
            ID_TOKEN_TYPE));

    coordinator().loadTable(userContext("alice"), TABLE);

    assertThat(exchanges())
        .singleElement()
        .satisfies(
            request ->
                assertThat(request)
                    .containsEntry("audience", AUDIENCE)
                    .containsEntry("subject_token_type", JWT_TOKEN_TYPE));
    assertThat(transport.requestedUrls()).containsOnly(RedirectingTransport.STS_URL);
  }

  @Test
  public void failuresDoNotExposeSecrets() {
    String subjectToken = server.subjectToken("alice", Duration.ofHours(1));
    String credentialsJson = server.catalogCredentialsJson();
    AuthSession session = worker(workerProperties(subjectToken).buildOrThrow());
    assertThat(session.toString()).doesNotContain(subjectToken);

    Map<String, String> conflicting =
        workerProperties(subjectToken)
            .put(GoogleAuthManager.GCP_CREDENTIALS_JSON_PROPERTY, credentialsJson)
            .put(AuthProperties.CREDENTIAL_CONFLICT, AuthProperties.CREDENTIAL_CONFLICT_FAIL)
            .buildOrThrow();
    assertThatThrownBy(() -> new GoogleAuthManager("conflict").catalogSession(null, conflicting))
        .satisfies(
            failure ->
                assertThat(failure.getMessage())
                    .doesNotContain(subjectToken)
                    .doesNotContain(credentialsJson));
  }

  @Test
  public void withoutAudienceContextualReturnsParent() {
    coordinator(clientProperties().buildOrThrow()).loadTable(userContext("alice"), TABLE);

    assertThat(server.loadTablePrincipals()).containsExactly(CATALOG_PRINCIPAL);
    assertThat(exchanges()).isEmpty();
  }
}
