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
package org.apache.iceberg.rest.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.net.URI;
import java.util.List;
import java.util.Map;
import org.apache.iceberg.catalog.SessionCatalog.SessionContext;
import org.apache.iceberg.relocated.com.google.common.collect.ImmutableMap;
import org.apache.iceberg.relocated.com.google.common.collect.Lists;
import org.apache.iceberg.rest.HTTPHeaders;
import org.apache.iceberg.rest.HTTPRequest;
import org.apache.iceberg.rest.ImmutableHTTPRequest;
import org.apache.iceberg.rest.RESTClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Contract tests every {@link AuthManager} passes: two credentials in the inputs are reported as
 * {@link AuthProperties#CREDENTIAL_CONFLICT} selects, a context with a credential never yields the
 * parent session from a manager that reads context credentials, and a renewed session keeps its
 * credential.
 *
 * @param <M> the manager under test.
 */
public abstract class AuthManagerTests<M extends AuthManager> {
  private static final HTTPRequest REQUEST =
      ImmutableHTTPRequest.builder()
          .baseUri(URI.create("http://localhost/catalog"))
          .method(HTTPRequest.HTTPMethod.GET)
          .path("v1/config")
          .build();

  private final List<AutoCloseable> closeables = Lists.newArrayList();

  /** Returns a new, uninitialized manager. */
  protected abstract M newManager();

  /** Returns catalog properties with one credential the manager uses. */
  protected abstract Map<String, String> catalogProperties();

  /**
   * Returns catalog properties with two credentials the manager would use, or null when the manager
   * reads only one credential from its properties.
   */
  protected abstract Map<String, String> conflictingProperties();

  /** Returns a context carrying a credential. */
  protected abstract SessionContext contextWithCredential();

  /** Returns whether the manager authenticates contexts with their own credentials. */
  protected abstract boolean readsContextCredentials();

  /** Returns the client passed to {@link AuthManager#catalogSession}. */
  protected RESTClient client() {
    return null;
  }

  /** Forces the session to renew its credential before the next request. */
  protected void renew(AuthSession session) {}

  /** Returns the principal that an authenticated request acts as. */
  protected String principalOf(HTTPRequest authenticated) {
    return authenticated
        .headers()
        .firstEntry("Authorization")
        .map(HTTPHeaders.HTTPHeader::value)
        .orElse(null);
  }

  @AfterEach
  void closeManagers() throws Exception {
    for (AutoCloseable closeable : Lists.reverse(closeables)) {
      closeable.close();
    }

    closeables.clear();
  }

  @Test
  void twoCredentialsReportConflict() {
    Map<String, String> conflicting = conflictingProperties();
    assumeThat(conflicting).as("Manager reads two credentials from its properties").isNotNull();

    Map<String, String> failing =
        ImmutableMap.<String, String>builder()
            .putAll(conflicting)
            .put(AuthProperties.CREDENTIAL_CONFLICT, AuthProperties.CREDENTIAL_CONFLICT_FAIL)
            .buildKeepingLast();
    M failingManager = track(newManager());
    assertThatThrownBy(() -> failingManager.catalogSession(client(), failing))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("Credential conflict: ");

    Map<String, String> warning =
        ImmutableMap.<String, String>builder()
            .putAll(conflicting)
            .put(AuthProperties.CREDENTIAL_CONFLICT, AuthProperties.CREDENTIAL_CONFLICT_WARN)
            .buildKeepingLast();
    M warningManager = track(newManager());
    assertThatCode(() -> track(warningManager.catalogSession(client(), warning)))
        .doesNotThrowAnyException();
  }

  @Test
  void contextWithCredentialNeverYieldsParent() {
    M manager = track(newManager());
    AuthSession parent = track(manager.catalogSession(client(), catalogProperties()));
    AuthSession session = manager.contextualSession(contextWithCredential(), parent);

    if (readsContextCredentials()) {
      assertThat(session).isNotSameAs(parent);
      assertThat(principalOf(session.authenticate(REQUEST)))
          .isNotEqualTo(principalOf(parent.authenticate(REQUEST)));
    } else {
      assertThat(session)
          .as("RESTSessionCatalog reports a parent returned for a context with credentials")
          .isSameAs(parent);
    }
  }

  @Test
  void refreshedChildSessionKeepsItsCredential() {
    M manager = track(newManager());
    AuthSession parent = track(manager.catalogSession(client(), catalogProperties()));
    AuthSession session =
        readsContextCredentials()
            ? manager.contextualSession(contextWithCredential(), parent)
            : parent;

    String before = principalOf(session.authenticate(REQUEST));
    renew(session);
    String after = principalOf(session.authenticate(REQUEST));

    assertThat(after).isEqualTo(before);
  }

  private <T extends AutoCloseable> T track(T closeable) {
    closeables.add(closeable);
    return closeable;
  }
}
