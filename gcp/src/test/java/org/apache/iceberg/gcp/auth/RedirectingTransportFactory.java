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

import com.google.api.client.http.HttpTransport;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.auth.http.HttpTransportFactory;

/**
 * The default transport of google-auth credentials in these tests, registered through {@code
 * META-INF/services}. Returns the installed {@link RedirectingTransport}, or a {@link
 * NetHttpTransport} when none is installed.
 */
public class RedirectingTransportFactory implements HttpTransportFactory {
  private static volatile HttpTransport installed;

  static void install(RedirectingTransport transport) {
    installed = transport;
  }

  static void uninstall() {
    installed = null;
  }

  @Override
  public HttpTransport create() {
    HttpTransport transport = installed;
    return transport != null ? transport : new NetHttpTransport();
  }
}
