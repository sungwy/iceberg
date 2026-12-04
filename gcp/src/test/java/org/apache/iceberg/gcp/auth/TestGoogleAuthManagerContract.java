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

import static org.apache.iceberg.gcp.auth.GoogleStsServer.AUDIENCE;
import static org.apache.iceberg.gcp.auth.GoogleStsServer.USER_PROJECT;

import java.time.Duration;
import java.util.Map;
import org.apache.iceberg.catalog.SessionCatalog.SessionContext;
import org.apache.iceberg.inmemory.InMemoryCatalog;
import org.apache.iceberg.relocated.com.google.common.collect.ImmutableMap;
import org.apache.iceberg.rest.HTTPHeaders;
import org.apache.iceberg.rest.HTTPRequest;
import org.apache.iceberg.rest.auth.AuthManagerTests;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

class TestGoogleAuthManagerContract extends AuthManagerTests<GoogleAuthManager> {
  private InMemoryCatalog backend;
  private GoogleStsServer server;

  @BeforeEach
  void startServer() throws Exception {
    this.backend = new InMemoryCatalog();
    backend.initialize("backend", ImmutableMap.of());
    this.server = new GoogleStsServer(backend);
    server.federatedLifetime(Duration.ofSeconds(4));
    RedirectingTransportFactory.install(
        new RedirectingTransport(server.stsUri(), RedirectingTransport.STS_URL));
  }

  @AfterEach
  void stopServer() throws Exception {
    RedirectingTransportFactory.uninstall();
    server.close();
    backend.close();
  }

  @Override
  protected GoogleAuthManager newManager() {
    return new GoogleAuthManager("test");
  }

  @Override
  protected Map<String, String> catalogProperties() {
    return ImmutableMap.of(
        GoogleAuthManager.GCP_CREDENTIALS_JSON_PROPERTY,
        server.catalogCredentialsJson(),
        GoogleAuthManager.STS_AUDIENCE,
        AUDIENCE,
        GoogleAuthManager.STS_WORKFORCE_POOL_USER_PROJECT,
        USER_PROJECT);
  }

  @Override
  protected Map<String, String> conflictingProperties() {
    return ImmutableMap.<String, String>builder()
        .putAll(catalogProperties())
        .put(
            GoogleAuthManager.STS_SUBJECT_TOKEN, server.subjectToken("worker", Duration.ofHours(1)))
        .build();
  }

  @Override
  protected SessionContext contextWithCredential() {
    return new SessionContext(
        "alice-session",
        "alice",
        ImmutableMap.of(
            GoogleAuthManager.STS_SUBJECT_TOKEN, server.subjectToken("alice", Duration.ofHours(1))),
        ImmutableMap.of());
  }

  @Override
  protected boolean readsContextCredentials() {
    return true;
  }

  @Override
  protected String principalOf(HTTPRequest authenticated) {
    return authenticated
        .headers()
        .firstEntry("Authorization")
        .map(HTTPHeaders.HTTPHeader::value)
        .map(value -> server.principalOf(value.substring("Bearer ".length())))
        .orElse(null);
  }
}
