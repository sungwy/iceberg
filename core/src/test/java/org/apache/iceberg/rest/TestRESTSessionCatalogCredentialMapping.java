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
package org.apache.iceberg.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.apache.iceberg.CatalogProperties;
import org.apache.iceberg.Schema;
import org.apache.iceberg.Table;
import org.apache.iceberg.catalog.Namespace;
import org.apache.iceberg.catalog.SessionCatalog.SessionContext;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.inmemory.InMemoryCatalog;
import org.apache.iceberg.inmemory.InMemoryFileIO;
import org.apache.iceberg.io.FileIO;
import org.apache.iceberg.relocated.com.google.common.collect.ImmutableMap;
import org.apache.iceberg.rest.auth.AuthProperties;
import org.apache.iceberg.rest.responses.ConfigResponse;
import org.apache.iceberg.rest.responses.LoadTableResponse;
import org.apache.iceberg.types.Types;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class TestRESTSessionCatalogCredentialMapping {
  private static final Schema SCHEMA =
      new Schema(Types.NestedField.required(1, "id", Types.IntegerType.get()));
  private static final TableIdentifier TABLE = TableIdentifier.of(Namespace.of("ns"), "t");
  private static final String PROPERTY_KEY = "storage.token";
  private static final String CREDENTIAL_KEY = "user.token";
  private static final String MAPPING = AuthProperties.FILE_IO_CREDENTIAL_PREFIX + PROPERTY_KEY;
  private static final String USER_TOKEN = "user-token-value";

  private InMemoryCatalog backend;
  private final List<Map<String, String>> fileIOProperties = new CopyOnWriteArrayList<>();
  private Map<String, String> serverOverrides = ImmutableMap.of();
  private Map<String, String> tableConfig = ImmutableMap.of();

  @BeforeEach
  void before() {
    this.backend = new InMemoryCatalog();
    backend.initialize("backend", ImmutableMap.of());
    backend.createNamespace(TABLE.namespace());
    backend.createTable(TABLE, SCHEMA);
  }

  @AfterEach
  void after() throws Exception {
    backend.close();
  }

  @Test
  void mappedCredentialIsCopiedThroughIoBuilder() throws Exception {
    try (RESTSessionCatalog catalog =
        catalogWithIoBuilder(ImmutableMap.of(MAPPING, CREDENTIAL_KEY))) {
      Table table = catalog.loadTable(userContext(USER_TOKEN), TABLE);

      assertThat(table.io().properties()).containsEntry(PROPERTY_KEY, USER_TOKEN);
      assertThat(lastFileIOProperties()).containsEntry(PROPERTY_KEY, USER_TOKEN);
    }
  }

  @Test
  void mappedCredentialIsCopiedThroughLoadFileIO() throws Exception {
    try (RESTSessionCatalog catalog =
        catalogWithLoadFileIO(ImmutableMap.of(MAPPING, CREDENTIAL_KEY))) {
      Table table = catalog.loadTable(userContext(USER_TOKEN), TABLE);

      assertThat(table.io()).isInstanceOf(RecordingFileIO.class);
      assertThat(table.io().properties()).containsEntry(PROPERTY_KEY, USER_TOKEN);
    }
  }

  @Test
  void mappedCredentialOverridesTableConfig() throws Exception {
    this.tableConfig = ImmutableMap.of(PROPERTY_KEY, "table-value");
    try (RESTSessionCatalog catalog =
        catalogWithIoBuilder(ImmutableMap.of(MAPPING, CREDENTIAL_KEY))) {
      catalog.loadTable(userContext(USER_TOKEN), TABLE);

      assertThat(lastFileIOProperties()).containsEntry(PROPERTY_KEY, USER_TOKEN);
    }
  }

  @Test
  void missingCredentialIsWrittenEmpty() throws Exception {
    try (RESTSessionCatalog catalog =
        catalogWithIoBuilder(ImmutableMap.of(MAPPING, CREDENTIAL_KEY))) {
      assertThat(fileIOProperties.get(0)).as("Catalog FileIO").containsEntry(PROPERTY_KEY, "");

      SessionContext withoutCredential =
          new SessionContext("session", "alice", ImmutableMap.of("other", "value"), null);
      catalog.loadTable(withoutCredential, TABLE);
      assertThat(lastFileIOProperties()).containsEntry(PROPERTY_KEY, "");

      catalog.loadTable(SessionContext.createEmpty(), TABLE);
      assertThat(lastFileIOProperties()).containsEntry(PROPERTY_KEY, "");
    }
  }

  @Test
  void mappingInServerOrTableConfigIsIgnored() throws Exception {
    this.serverOverrides = ImmutableMap.of(MAPPING, CREDENTIAL_KEY);
    this.tableConfig = ImmutableMap.of(MAPPING, CREDENTIAL_KEY);
    try (RESTSessionCatalog catalog = catalogWithIoBuilder(ImmutableMap.of())) {
      catalog.loadTable(userContext(USER_TOKEN), TABLE);

      assertThat(fileIOProperties)
          .allSatisfy(props -> assertThat(props).doesNotContainKey(PROPERTY_KEY));
      assertThat(fileIOProperties)
          .allSatisfy(props -> assertThat(props).doesNotContainValue(USER_TOKEN));
    }
  }

  @Test
  void withoutMappingNothingIsCopied() throws Exception {
    try (RESTSessionCatalog catalog = catalogWithIoBuilder(ImmutableMap.of())) {
      catalog.loadTable(SessionContext.createEmpty(), TABLE);
      catalog.loadTable(userContext(USER_TOKEN), TABLE);

      assertThat(fileIOProperties)
          .allSatisfy(
              props -> {
                assertThat(props).doesNotContainKey(PROPERTY_KEY);
                assertThat(props).doesNotContainValue(USER_TOKEN);
              });
    }
  }

  @Test
  void catalogFileIOIsReusedWithoutMapping() throws Exception {
    try (RESTSessionCatalog catalog = catalogWithLoadFileIO(ImmutableMap.of())) {
      Table first = catalog.loadTable(SessionContext.createEmpty(), TABLE);
      Table second = catalog.loadTable(SessionContext.createEmpty(), TABLE);

      assertThat(first.io()).isSameAs(second.io());
    }
  }

  @Test
  void catalogFileIOIsNotReusedWithMapping() throws Exception {
    try (RESTSessionCatalog catalog =
        catalogWithLoadFileIO(ImmutableMap.of(MAPPING, CREDENTIAL_KEY))) {
      Table first = catalog.loadTable(userContext(USER_TOKEN), TABLE);
      Table second = catalog.loadTable(userContext("other-user-token"), TABLE);

      assertThat(first.io()).isNotSameAs(second.io());
      assertThat(second.io().properties()).containsEntry(PROPERTY_KEY, "other-user-token");
    }
  }

  @Test
  void emptyCredentialKeyInMappingFails() {
    assertThatThrownBy(() -> catalogWithIoBuilder(ImmutableMap.of(MAPPING, "")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid %s: empty context credential key", MAPPING);
  }

  @Test
  void emptyPropertyKeyInMappingFails() {
    assertThatThrownBy(
            () ->
                catalogWithIoBuilder(
                    ImmutableMap.of(AuthProperties.FILE_IO_CREDENTIAL_PREFIX, CREDENTIAL_KEY)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage(
            "Invalid %s: empty FileIO property key", AuthProperties.FILE_IO_CREDENTIAL_PREFIX);
  }

  @Test
  void parentWithContextCredentialsWarns() throws Exception {
    try (RESTSessionCatalog catalog = catalogWithIoBuilder(ImmutableMap.of())) {
      assertThatCode(() -> catalog.loadTable(userContext(USER_TOKEN), TABLE))
          .doesNotThrowAnyException();
      assertThatCode(() -> catalog.loadTable(userContext(USER_TOKEN), TABLE))
          .doesNotThrowAnyException();
    }
  }

  @ParameterizedTest
  @MethodSource("managersReturningParent")
  void parentWithContextCredentialsFails(Map<String, String> authProperties, String managerClass)
      throws Exception {
    try (RESTSessionCatalog catalog =
        catalogWithIoBuilder(
            ImmutableMap.<String, String>builder()
                .putAll(authProperties)
                .put(AuthProperties.CREDENTIAL_CONFLICT, AuthProperties.CREDENTIAL_CONFLICT_FAIL)
                .build())) {
      assertThatThrownBy(() -> catalog.loadTable(userContext(USER_TOKEN), TABLE))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Credential conflict: %s returned the catalog session for a context with"
                  + " credentials [%s]",
              managerClass, CREDENTIAL_KEY)
          .hasNoCause()
          .message()
          .doesNotContain(USER_TOKEN);
    }
  }

  private static Stream<Arguments> managersReturningParent() {
    return Stream.of(
        Arguments.of(ImmutableMap.of(), AuthProperties.AUTH_MANAGER_IMPL_NONE),
        Arguments.of(
            ImmutableMap.of(
                AuthProperties.AUTH_TYPE,
                AuthProperties.AUTH_TYPE_BASIC,
                AuthProperties.BASIC_USERNAME,
                "catalog",
                AuthProperties.BASIC_PASSWORD,
                "catalog-password"),
            AuthProperties.AUTH_MANAGER_IMPL_BASIC));
  }

  @Test
  void parentWithEmptyContextCredentialsIsNoConflict() throws Exception {
    try (RESTSessionCatalog catalog =
        catalogWithIoBuilder(
            ImmutableMap.of(
                AuthProperties.CREDENTIAL_CONFLICT, AuthProperties.CREDENTIAL_CONFLICT_FAIL))) {
      SessionContext withoutCredentials =
          new SessionContext("session", "alice", ImmutableMap.of(), null);
      assertThatCode(() -> catalog.loadTable(withoutCredentials, TABLE)).doesNotThrowAnyException();
      assertThatCode(() -> catalog.loadTable(SessionContext.createEmpty(), TABLE))
          .doesNotThrowAnyException();
    }
  }

  @Test
  void invalidCredentialConflictModeFails() {
    assertThatThrownBy(
            () ->
                catalogWithIoBuilder(ImmutableMap.of(AuthProperties.CREDENTIAL_CONFLICT, "ignore")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Invalid rest.auth.credential-conflict: ignore, expected warn or fail");
  }

  private static SessionContext userContext(String token) {
    return new SessionContext(
        "session-" + token, "alice", ImmutableMap.of(CREDENTIAL_KEY, token), null);
  }

  private Map<String, String> lastFileIOProperties() {
    return fileIOProperties.get(fileIOProperties.size() - 1);
  }

  private RESTSessionCatalog catalogWithIoBuilder(Map<String, String> properties) {
    return catalog(
        (context, props) -> {
          fileIOProperties.add(props);
          FileIO fileIO = new InMemoryFileIO();
          fileIO.initialize(props);
          return fileIO;
        },
        properties);
  }

  private RESTSessionCatalog catalogWithLoadFileIO(Map<String, String> properties) {
    return catalog(
        null,
        ImmutableMap.<String, String>builder()
            .putAll(properties)
            .put(CatalogProperties.FILE_IO_IMPL, RecordingFileIO.class.getName())
            .build());
  }

  private RESTSessionCatalog catalog(
      BiFunction<SessionContext, Map<String, String>, FileIO> ioBuilder,
      Map<String, String> properties) {
    RESTCatalogAdapter adapter =
        new RESTCatalogAdapter(backend) {
          @SuppressWarnings("unchecked")
          @Override
          public <T extends RESTResponse> T handleRequest(
              Route route,
              Map<String, String> vars,
              HTTPRequest httpRequest,
              Class<T> responseType,
              Consumer<Map<String, String>> responseHeaders) {
            T response =
                super.handleRequest(route, vars, httpRequest, responseType, responseHeaders);
            if (route == Route.CONFIG && response instanceof ConfigResponse config) {
              return (T)
                  ConfigResponse.builder()
                      .withDefaults(config.defaults())
                      .withOverrides(config.overrides())
                      .withOverrides(serverOverrides)
                      .withEndpoints(config.endpoints())
                      .build();
            }

            if (route == Route.LOAD_TABLE && response instanceof LoadTableResponse load) {
              return (T)
                  LoadTableResponse.builder()
                      .withTableMetadata(load.tableMetadata())
                      .addAllConfig(load.config())
                      .addAllConfig(tableConfig)
                      .build();
            }

            return response;
          }
        };

    RESTSessionCatalog catalog = new RESTSessionCatalog(config -> adapter, ioBuilder);
    catalog.initialize("test", properties);
    return catalog;
  }

  public static class RecordingFileIO extends InMemoryFileIO {}
}
