/*
 * Copyright (c) 2022-2025, FusionAuth, All Rights Reserved
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific
 * language governing permissions and limitations under the License.
 */
package org.lattejava.http;

/**
 * An exception that is thrown when an HTTP message fails to parse correctly due to an invalid character or similar
 * issue. The message came from the client, so the server answers with a {@code 400 Bad Request} on every protocol.
 *
 * @author Brian Pontarelli
 */
public class ParseException extends HTTPProcessingException {
  private final String state;

  private Integer index;

  public ParseException(String message) {
    super(400, "Bad Request", message);
    this.state = null;
  }

  public ParseException(String message, String state) {
    super(400, "Bad Request", message);
    this.state = state;
  }

  public int getIndex() {
    return index;
  }

  public void setIndex(int index) {
    this.index = index;
  }

  public String getMessage() {
    var message = super.getMessage();
    if (index != null) {
      message += " Occurred at index [" + index + "]";
    }
    return message;
  }

  public String getState() {
    return state;
  }
}
