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
package org.apache.iceberg.gcp.gcs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.auth.oauth2.OAuth2Credentials;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import org.apache.iceberg.CatalogProperties;
import org.apache.iceberg.PartitionSpec;
import org.apache.iceberg.Schema;
import org.apache.iceberg.Table;
import org.apache.iceberg.TableMetadata;
import org.apache.iceberg.TestHelpers;
import org.apache.iceberg.catalog.SessionCatalog.SessionContext;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.exceptions.NotAuthorizedException;
import org.apache.iceberg.gcp.GCPProperties;
import org.apache.iceberg.io.FileIO;
import org.apache.iceberg.relocated.com.google.common.collect.ImmutableMap;
import org.apache.iceberg.rest.HTTPClient;
import org.apache.iceberg.rest.RESTSessionCatalog;
import org.apache.iceberg.rest.auth.AuthProperties;
import org.apache.iceberg.rest.credentials.ImmutableCredential;
import org.apache.iceberg.rest.responses.ConfigResponse;
import org.apache.iceberg.rest.responses.ConfigResponseParser;
import org.apache.iceberg.rest.responses.ImmutableLoadCredentialsResponse;
import org.apache.iceberg.rest.responses.LoadCredentialsResponseParser;
import org.apache.iceberg.rest.responses.LoadTableResponse;
import org.apache.iceberg.rest.responses.LoadTableResponseParser;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TestGCSFileIOSessionContext {
  private static final TableIdentifier TABLE = TableIdentifier.of("ns", "t");
  private static final String CONFIG = "/v1/config";
  private static final String LOAD_TABLE = "/v1/namespaces/ns/tables/t";
  private static final String REFRESH_CREDENTIALS = "/v1/namespaces/ns/tables/t/credentials";

  /** The path and the Authorization header of each request to the catalog server. */
  private final List<Map.Entry<String, String>> requests = new CopyOnWriteArrayList<>();

  private RESTSessionCatalog catalog;
  private HttpServer server;

  @BeforeEach
  void before() throws IOException {
    this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext("/", this::handle);
    server.start();
  }

  @AfterEach
  void after() throws IOException {
    catalog.close();
    server.stop(0);
  }

  @Test
  void catalogAndFileIOAuthenticateAsTheSameUser() throws Exception {
    initialize(TestGCSFileIOSessionContext::fileIOWithContext);
    assertThat(requests).containsExactly(Map.entry(CONFIG, authorization("catalog")));

    for (String user : new String[] {"alice", "bob"}) {
      requests.clear();
      Table table = catalog.loadTable(context(user, basicCredentials(user)), TABLE);
      refreshCredentials(table.io());
      refreshCredentials(TestHelpers.roundTripSerialize(table.io()));
      refreshCredentials(TestHelpers.KryoHelpers.roundTripSerialize(table.io()));

      assertThat(requests)
          .containsExactly(
              Map.entry(LOAD_TABLE, authorization(user)),
              Map.entry(REFRESH_CREDENTIALS, authorization(user)),
              Map.entry(REFRESH_CREDENTIALS, authorization(user)),
              Map.entry(REFRESH_CREDENTIALS, authorization(user)));
    }
  }

  @Test
  void singleUserDoesNotNeedAContext() throws Exception {
    initialize(null);
    requests.clear();
    Table table = catalog.asCatalog(SessionContext.createEmpty()).loadTable(TABLE);
    refreshCredentials(table.io());
    refreshCredentials(TestHelpers.roundTripSerialize(table.io()));
    refreshCredentials(TestHelpers.KryoHelpers.roundTripSerialize(table.io()));

    assertThat(requests)
        .containsExactly(
            Map.entry(LOAD_TABLE, authorization("catalog")),
            Map.entry(REFRESH_CREDENTIALS, authorization("catalog")),
            Map.entry(REFRESH_CREDENTIALS, authorization("catalog")),
            Map.entry(REFRESH_CREDENTIALS, authorization("catalog")));
  }

  @Test
  void fileIOWithoutAContextAuthenticatesAsTheCatalog() throws Exception {
    initialize(null);
    Table table = catalog.loadTable(context("alice", basicCredentials("alice")), TABLE);
    requests.clear();
    refreshCredentials(TestHelpers.roundTripSerialize(table.io()));
    assertThat(requests).containsExactly(Map.entry(REFRESH_CREDENTIALS, authorization("catalog")));
  }

  @Test
  void contextWithoutCredentialsFails() {
    initialize(TestGCSFileIOSessionContext::fileIOWithContext);
    Table table = catalog.loadTable(context("alice", ImmutableMap.of()), TABLE);
    requests.clear();
    assertThatThrownBy(() -> refreshCredentials(table.io()))
        .isInstanceOf(NotAuthorizedException.class)
        .hasMessage(
            "Cannot authenticate session alice-session: "
                + "its context has no rest.auth.basic.username and rest.auth.basic.password");
    assertThat(requests).isEmpty();
  }

  private static FileIO fileIOWithContext(SessionContext context, Map<String, String> properties) {
    GCSFileIO io = new GCSFileIO();
    io.initialize(properties);
    io.setSessionContext(context);
    return io;
  }

  private void initialize(BiFunction<SessionContext, Map<String, String>, FileIO> ioBuilder) {
    this.catalog =
        new RESTSessionCatalog(config -> HTTPClient.builder(config).uri(uri()).build(), ioBuilder);
    catalog.initialize(
        "catalog",
        ImmutableMap.<String, String>builder()
            .put(CatalogProperties.URI, uri())
            .put(CatalogProperties.FILE_IO_IMPL, GCSFileIO.class.getName())
            .put(AuthProperties.AUTH_TYPE, AuthProperties.AUTH_TYPE_BASIC)
            .putAll(basicCredentials("catalog"))
            .build());
  }

  private String uri() {
    return "http://localhost:" + server.getAddress().getPort();
  }

  private static SessionContext context(String user, Map<String, String> credentials) {
    return new SessionContext(user + "-session", user, credentials, ImmutableMap.of());
  }

  private static Map<String, String> basicCredentials(String user) {
    return ImmutableMap.of(
        AuthProperties.BASIC_USERNAME, user, AuthProperties.BASIC_PASSWORD, "secret");
  }

  private static String authorization(String user) {
    return "Basic "
        + Base64.getEncoder().encodeToString((user + ":secret").getBytes(StandardCharsets.UTF_8));
  }

  private static void refreshCredentials(FileIO io) throws IOException {
    ((OAuth2Credentials) ((GCSFileIO) io).client().getOptions().getCredentials()).refresh();
  }

  private void handle(HttpExchange exchange) throws IOException {
    String path = exchange.getRequestURI().getPath();
    requests.add(Map.entry(path, exchange.getRequestHeaders().getFirst("Authorization")));
    byte[] response = response(path).getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, response.length);
    exchange.getResponseBody().write(response);
    exchange.close();
  }

  private static String response(String path) {
    Map<String, String> token =
        ImmutableMap.of(
            GCPProperties.GCS_OAUTH2_TOKEN,
            "storage-token",
            GCPProperties.GCS_OAUTH2_TOKEN_EXPIRES_AT,
            String.valueOf(System.currentTimeMillis() + 3_600_000));
    return switch (path) {
      case CONFIG -> ConfigResponseParser.toJson(ConfigResponse.builder().build());
      case LOAD_TABLE ->
          LoadTableResponseParser.toJson(
              LoadTableResponse.builder()
                  .withTableMetadata(
                      TableMetadata.newTableMetadata(
                          new Schema(Types.NestedField.required(1, "id", Types.LongType.get())),
                          PartitionSpec.unpartitioned(),
                          "gs://bucket/t",
                          ImmutableMap.of()))
                  .addAllConfig(token)
                  .addConfig(
                      GCPProperties.GCS_OAUTH2_REFRESH_CREDENTIALS_ENDPOINT,
                      REFRESH_CREDENTIALS.substring(1))
                  .build());
      case REFRESH_CREDENTIALS ->
          LoadCredentialsResponseParser.toJson(
              ImmutableLoadCredentialsResponse.builder()
                  .addCredentials(ImmutableCredential.builder().prefix("gs").config(token).build())
                  .build());
      default -> throw new IllegalArgumentException(path);
    };
  }
}
