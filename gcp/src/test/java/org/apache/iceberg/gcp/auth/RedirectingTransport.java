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
import com.google.api.client.http.LowLevelHttpRequest;
import com.google.api.client.http.LowLevelHttpResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.iceberg.relocated.com.google.common.collect.ImmutableSet;
import org.apache.iceberg.relocated.com.google.common.collect.Lists;
import org.apache.iceberg.relocated.com.google.common.collect.Maps;

/**
 * Sends requests for the given Security Token Service URLs to a local stub, passes requests for the
 * stub's own host through, and fails every other request. Records every URL that is not on the
 * stub's host.
 */
class RedirectingTransport extends HttpTransport {
  static final String STS_URL = "https://sts.googleapis.com/v1/token";
  private static final HttpClient CLIENT = HttpClient.newHttpClient();
  private static final Set<String> RESTRICTED =
      ImmutableSet.of("content-length", "host", "connection", "expect", "upgrade");

  private final URI stub;
  private final Set<String> stsUrls;
  private final List<String> requestedUrls = new CopyOnWriteArrayList<>();

  RedirectingTransport(URI stub) {
    this(stub, STS_URL);
  }

  RedirectingTransport(URI stub, String... stsUrls) {
    this.stub = stub;
    this.stsUrls = ImmutableSet.copyOf(stsUrls);
  }

  List<String> requestedUrls() {
    return requestedUrls;
  }

  @Override
  protected LowLevelHttpRequest buildRequest(String method, String url) throws IOException {
    URI target = URI.create(url);
    if (stub.getAuthority().equals(target.getAuthority())) {
      return new Request(method, target);
    }

    requestedUrls.add(url);
    if (!stsUrls.contains(url)) {
      throw new IOException("Unexpected request to " + url);
    }

    return new Request(method, stub);
  }

  private static class Request extends LowLevelHttpRequest {
    private final String method;
    private final URI uri;
    private final Map<String, String> headers = Maps.newLinkedHashMap();

    Request(String method, URI uri) {
      this.method = method;
      this.uri = uri;
    }

    @Override
    public void addHeader(String name, String value) {
      headers.put(name, value);
    }

    @Override
    public LowLevelHttpResponse execute() throws IOException {
      ByteArrayOutputStream body = new ByteArrayOutputStream();
      if (getStreamingContent() != null) {
        getStreamingContent().writeTo(body);
      }

      HttpRequest.Builder builder =
          HttpRequest.newBuilder(uri)
              .method(method, HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()));
      headers.forEach(
          (name, value) -> {
            if (!RESTRICTED.contains(name.toLowerCase(Locale.ROOT))) {
              builder.header(name, value);
            }
          });
      if (getContentType() != null) {
        builder.setHeader("Content-Type", getContentType());
      }

      try {
        return new Response(CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray()));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException(e);
      }
    }
  }

  private static class Response extends LowLevelHttpResponse {
    private final HttpResponse<byte[]> response;
    private final List<String[]> headers = Lists.newArrayList();

    Response(HttpResponse<byte[]> response) {
      this.response = response;
      response
          .headers()
          .map()
          .forEach(
              (name, values) -> values.forEach(value -> headers.add(new String[] {name, value})));
    }

    @Override
    public InputStream getContent() {
      return new ByteArrayInputStream(response.body());
    }

    @Override
    public String getContentEncoding() {
      return response.headers().firstValue("Content-Encoding").orElse(null);
    }

    @Override
    public long getContentLength() {
      return response.body().length;
    }

    @Override
    public String getContentType() {
      return response.headers().firstValue("Content-Type").orElse(null);
    }

    @Override
    public String getStatusLine() {
      return "HTTP/1.1 " + response.statusCode();
    }

    @Override
    public int getStatusCode() {
      return response.statusCode();
    }

    @Override
    public String getReasonPhrase() {
      return null;
    }

    @Override
    public int getHeaderCount() {
      return headers.size();
    }

    @Override
    public String getHeaderName(int index) {
      return headers.get(index)[0];
    }

    @Override
    public String getHeaderValue(int index) {
      return headers.get(index)[1];
    }
  }
}
