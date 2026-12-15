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
package org.apache.iceberg.io;

import org.apache.iceberg.catalog.SessionCatalog.SessionContext;

/**
 * This interface is intended as an extension for {@link FileIO} implementations that send requests
 * to the catalog, such as requests to refresh credentials or to sign, as the user of a session.
 *
 * <p>Implementations must keep the context when they are serialized and authenticate every request
 * to the catalog with it. They must not expose it in {@link FileIO#properties()}, because it
 * contains credentials. Implementations that send no requests to the catalog can ignore it.
 *
 * <p>The context should contain only the credentials that the auth manager needs, because it is
 * sent to other nodes. Prefer short-lived tokens, or references to credentials that are available
 * on every node, such as token files. References must come from the engine, not from the user.
 *
 * <p>The context is optional. Without it, requests are authenticated with the credentials in {@link
 * FileIO#properties()}, which are the catalog's own identity.
 */
public interface SupportsSessionContext {

  /** Sets the context of the user. Called before the {@link FileIO} is first used. */
  void setSessionContext(SessionContext context);

  /** Returns the context of the user, or null if it was not set or is ignored. */
  SessionContext sessionContext();
}
