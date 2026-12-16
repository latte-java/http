/*
 * Copyright (c) 2022-2026, FusionAuth, All Rights Reserved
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
package org.lattejava.http.util;

import module java.base;
import module org.lattejava.http;

import java.lang.System.Logger.Level;

import org.lattejava.http.ParseException;
import org.lattejava.http.io.PushbackInputStream;

public final class HTTPTools {
  private static final System.Logger logger = System.getLogger(HTTPTools.class.getName());

  private static final boolean[] HOST_CHARS = buildHostCharTable();
  private static final boolean[] TOKEN_CHARS = buildTokenCharTable();

  /**
   * Lowercases an HTTP header-name-style string with no allocation when the input is already lowercase ASCII.
   * {@link String#toLowerCase(Locale)} always copies, even when no transformation is needed; this scan-once helper
   * returns the input unchanged in the common case.
   *
   * <p>Falls back to {@code String.toLowerCase(Locale.ROOT)} when any uppercase ASCII or non-ASCII
   * character is present, so observable behavior is identical to the existing code for both well-formed and malformed
   * inputs.
   *
   * @param s The header name (or any ASCII-token string) to lowercase.
   * @return {@code s} unchanged when it is already lowercase ASCII; otherwise the lowercased form.
   */
  public static String asciiLowerCase(String s) {
    int len = s.length();
    for (int i = 0; i < len; i++) {
      char c = s.charAt(i);
      if ((c >= 'A' && c <= 'Z') || c > 0x7F) {
        return s.toLowerCase(Locale.ROOT);
      }
    }
    return s;
  }

  /**
   * Return the maximum request body size for the requested content type.
   *
   * @param contentType        the content-type of the request
   * @param maxRequestBodySize the maximum request size configuration
   * @return the maximum request size, or -1 if no limit should be enforced.
   */
  public static long getMaxRequestBodySize(String contentType, Map<String, Long> maxRequestBodySize) {
    if (contentType == null) {
      return maxRequestBodySize.get("*");
    }

    // Exact match
    contentType = contentType.toLowerCase(Locale.ROOT);
    Long maximumSize = maxRequestBodySize.get(contentType);
    if (maximumSize != null) {
      return maximumSize;
    }

    // Ignore subtype by replacing it with '*'. RFC 1341 says a subtype is required which means each Content-Type must contain a /.
    // - But be more defensive, and account for a case where no subtype has been defined.
    int index = contentType.indexOf('/');
    if (index != -1) {
      maximumSize = maxRequestBodySize.get(contentType.substring(0, index) + "/*");
    }

    // RFC 1341 indicates subtypes cannot be nested. So if we do not yet have a match, use the default key '*'.
    return maximumSize != null
        ? maximumSize
        : maxRequestBodySize.get("*");
  }

  /**
   * @param ch The character as a since HTTP is ASCII
   * @return True if the character is an ASCII control character.
   */
  public static boolean isControlCharacter(byte ch) {
    return ch >= 0 && ch <= 31;
  }

  /**
   * Determines if the given character (byte) is a digit (i.e. 0-9)
   *
   * @param ch The character as a byte since HTTP is ASCII.
   * @return True if the character is a digit.
   */
  public static boolean isDigitCharacter(byte ch) {
    return ch >= '0' && ch <= '9';
  }

  /**
   * Determines if the given character (byte) is an allowed hexadecimal character (i.e. 0-9a-zA-Z)
   *
   * @param ch The character as a byte since HTTP is ASCII.
   * @return True if the character is a hexadecimal character.
   */
  public static boolean isHexadecimalCharacter(byte ch) {
    return (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f') || (ch >= 'A' && ch <= 'F');
  }

  /**
   * Determines if the given character (byte) is an allowed HTTP token character (header field names, methods, etc).
   * <p>
   * Covered by <a
   * href="https://www.rfc-editor.org/rfc/rfc9110.html#name-fields">https://www.rfc-editor.org/rfc/rfc9110.html#name-fields</a>
   *
   * @param ch The character as a byte since HTTP is ASCII.
   * @return True if the character is a token character.
   */
  public static boolean isTokenCharacter(byte ch) {
    return ch == '!' || ch == '#' || ch == '$' || ch == '%' || ch == '&' || ch == '\'' || ch == '*' || ch == '+' || ch == '-' || ch == '.' ||
        ch == '^' || ch == '_' || ch == '`' || ch == '|' || ch == '~' || (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') ||
        (ch >= '0' && ch <= '9');
  }

  /**
   * Naively determines if the given character (byte) is an allowed URI character.
   *
   * @param ch The character as a byte since URIs are ASCII.
   * @return True if the character is a URI character.
   */
  public static boolean isURICharacter(byte ch) {
    return ch >= '!' && ch <= '~';
  }

  /**
   * Determines if the given value is a valid {@code Host} header or {@code :authority} value, which is
   * {@code uri-host [ ":" port ]} (RFC 9110 §7.2) with the host grammar of RFC 3986 §3.2.2. The host is a registered
   * name, which covers IPv4 addresses, or an IP literal in square brackets: an IPv6 address with an optional zone
   * identifier, or an address of a future IP version. User information, a path, whitespace and anything but digits in
   * the port make the value invalid.
   * <p>
   * This is stricter than the grammar in two places. The host can't be empty, because an {@code http} URI with an
   * empty host is invalid (RFC 9110 §4.2.1), and the port can't be above 65535. A registered name can hold a comma, so
   * a value with one is a single host name.
   * <p>
   * An IPv6 address is checked for its characters only, not for its structure. The value is scanned once and nothing
   * is allocated.
   *
   * @param value The field value, without surrounding whitespace.
   * @return True if the value is a host with an optional port.
   */
  public static boolean isValidHost(String value) {
    int length = value.length();
    int index = 0;
    if (length > 1 && value.charAt(0) == '[' && (value.charAt(1) == 'v' || value.charAt(1) == 'V')) {
      // IPvFuture = "v" 1*HEXDIG "." 1*( unreserved / sub-delims / ":" )
      index = 2;
      while (index < length && isHexadecimalCharacter(value.charAt(index))) {
        index++;
      }

      if (index == 2 || index == length || value.charAt(index) != '.') {
        return false;
      }

      int address = ++index;
      while (index < length && (value.charAt(index) == ':' || isHostCharacter(value.charAt(index)))) {
        index++;
      }

      if (index == address || index == length || value.charAt(index) != ']') {
        return false;
      }

      index++;
    } else if (length > 0 && value.charAt(0) == '[') {
      index = 1;
      while (index < length && isIPv6Character(value.charAt(index))) {
        index++;
      }

      if (index == 1) {
        return false;
      }

      // A zone identifier, as in [fe80::1%eth0]. It is sent both with and without the percent sign encoded.
      if (index < length && value.charAt(index) == '%') {
        int zone = ++index;
        while (index < length && (value.charAt(index) == '%' || isUnreservedCharacter(value.charAt(index)))) {
          index++;
        }

        if (index == zone) {
          return false;
        }
      }

      if (index == length || value.charAt(index) != ']') {
        return false;
      }

      index++;
    } else {
      while (index < length) {
        char c = value.charAt(index);
        if (c == ':') {
          break;
        } else if (c == '%') {
          // pct-encoded = "%" HEXDIG HEXDIG
          if (index + 2 >= length || !isHexadecimalCharacter(value.charAt(index + 1)) || !isHexadecimalCharacter(value.charAt(index + 2))) {
            return false;
          }

          index += 3;
        } else if (isHostCharacter(c)) {
          index++;
        } else {
          return false;
        }
      }

      if (index == 0) {
        return false;
      }
    }

    if (index == length) {
      return true;
    }

    if (value.charAt(index) != ':') {
      return false;
    }

    // port = *DIGIT, so nothing after the colon is valid.
    int port = 0;
    for (index++; index < length; index++) {
      char c = value.charAt(index);
      if (c < '0' || c > '9') {
        return false;
      }

      port = port * 10 + (c - '0');
      if (port > 65_535) {
        return false;
      }
    }

    return true;
  }

  // RFC 9110 §5.5 field-content = field-vchar [ 1*( SP / HTAB / field-vchar ) field-vchar ], where field-vchar = VCHAR / obs-text. Bare
  // CR and bare LF are excluded — accepting LF here would let an attacker splice a second header into a field value, and a front-end proxy
  // that splits on LF would disagree with us on header boundaries. See docs/design/2026-04-20-audit.md Vuln 3.
  public static boolean isValueCharacter(byte ch) {
    int intVal = ch & 0xFF;  // Convert the value into an integer without extending the sign bit.
    return isURICharacter(ch) || intVal == ' ' || intVal == '\t' || intVal >= 0x80;
  }

  /**
   * Build a {@link ParseException} that can be thrown.
   *
   * @param b     the byte that caused the exception
   * @param state the current parser state
   * @return a throwable exception
   */
  public static ParseException makeParseException(byte b, Enum<? extends Enum<?>> state) {
    // Trying to print a control characters can mess up the logging format.
    var hex = HexFormat.of().withUpperCase().formatHex(new byte[]{b});
    String message = HTTPTools.isControlCharacter(b)
        ? "Unexpected character. Dec [" + b + "] Hex [" + hex + "]"
        : "Unexpected character. Dec [" + b + "] Hex [" + hex + "] Symbol [" + ((char) b) + "]";
    return new ParseException(message + " Parse state [" + state + "]", state.name());
  }

  /**
   * Parses a Content-Length field value. RFC 9110 §8.6 only allows {@code 1*DIGIT}, so signs, whitespace, and non-ASCII
   * digits are rejected even though {@link Long#parseLong(String)} accepts some of them.
   *
   * @param value The field value.
   * @return The content length.
   * @throws NumberFormatException If the value is empty, contains anything other than ASCII digits, or overflows a
   *                               long.
   */
  public static long parseContentLength(String value) {
    if (value == null || value.isEmpty()) {
      throw new NumberFormatException("Empty Content-Length");
    }

    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c < '0' || c > '9') {
        throw new NumberFormatException("Invalid Content-Length [" + value + "]");
      }
    }

    return Long.parseLong(value);
  }

  /**
   * Parse an Accept-Encoding header value into the list of encodings ordered by RFC 9110 priority — q-value descending,
   * original-position ascending for ties. A coding with a q-value of zero is not acceptable and is left out. Walks the
   * input with indexOf() instead of {@link String#split(String)} + {@link java.util.TreeSet} + a stream pipeline. The
   * previous implementation showed up at ~17% of CPU and was the top single-source allocator in JFR profiling. Browsers
   * send 1–4 entries with no q-values in the common case; for that path the insertion sort is O(N) over already-sorted
   * weights.
   * <p>
   * A {@code q} parameter counts only when it is a qvalue as RFC 9110 section 12.4.2 defines it: {@code 0} or {@code 1},
   * optionally followed by a decimal point and up to three digits, which must all be zero after {@code 1}. Anything else
   * (a sign, a value above one, more digits, an exponent, {@code NaN}) is ignored, and the coding gets the default weight
   * of one as if it had no {@code q} parameter.
   * <p>
   * {@code x-gzip} is returned as {@code gzip} (RFC 9110 section 8.4.1.3).
   *
   * @param value the raw header value, e.g. {@code "gzip, deflate, br;q=0.5"}
   * @return the acceptable encodings in priority order, never null
   */
  public static List<String> parseAcceptEncoding(String value) {
    return parseAcceptEncoding(value, null);
  }

  /**
   * Parse an Accept-Encoding header value the same way as {@link #parseAcceptEncoding(String)}, and also collect the
   * codings the client marked as not acceptable with a q-value of zero, with {@code x-gzip} given as {@code gzip} there
   * too. A caller needs these to work out what {@code *} stands for and whether a response with no content coding is
   * acceptable.
   * <p>
   * A coding named more than once, such as {@code gzip, gzip;q=0}, is acceptable if any of its entries has a q-value above
   * zero, and it is then not collected as not acceptable. Names are compared without regard to case.
   *
   * @param value         the raw header value, e.g. {@code "*, gzip;q=0"}
   * @param notAcceptable receives the codings with a q-value of zero in the order sent, may be {@code null}
   * @return the acceptable encodings in priority order, never null
   */
  public static List<String> parseAcceptEncoding(String value, List<String> notAcceptable) {
    int cap = 4;
    String[] encodings = new String[cap];
    double[] weights = new double[cap];
    int count = 0;
    int len = value.length();
    int from = 0;
    int firstNotAcceptable = notAcceptable != null ? notAcceptable.size() : 0;

    while (from < len) {
      int comma = value.indexOf(',', from);
      int segmentEnd = comma < 0 ? len : comma;

      // Trim OWS (RFC 9110 §5.6.3 allows space and HTAB) from both ends of the segment.
      int start = from;
      while (start < segmentEnd && (value.charAt(start) == ' ' || value.charAt(start) == '\t')) {
        start++;
      }
      int end = segmentEnd;
      while (end > start && (value.charAt(end - 1) == ' ' || value.charAt(end - 1) == '\t')) {
        end--;
      }

      if (start < end) {
        // Locate the optional ';q=...' parameter. Other parameters (rare for Accept-Encoding) are skipped over.
        int semi = value.indexOf(';', start);
        if (semi < 0 || semi >= end) {
          semi = -1;
        }

        double weight = 1.0;
        int encEnd = end;
        if (semi >= 0) {
          encEnd = semi;
          while (encEnd > start && (value.charAt(encEnd - 1) == ' ' || value.charAt(encEnd - 1) == '\t')) {
            encEnd--;
          }

          int p = semi + 1;
          while (p < end) {
            while (p < end && (value.charAt(p) == ' ' || value.charAt(p) == '\t')) {
              p++;
            }
            if (p + 1 < end && (value.charAt(p) == 'q' || value.charAt(p) == 'Q') && value.charAt(p + 1) == '=') {
              int qStart = p + 2;
              int qEnd = value.indexOf(';', qStart);
              if (qEnd < 0 || qEnd > end) {
                qEnd = end;
              }
              weight = parseQValue(value, qStart, qEnd);
              break;
            }
            int next = value.indexOf(';', p);
            if (next < 0 || next >= end) {
              break;
            }
            p = next + 1;
          }
        }

        // Recipients should treat x-gzip as gzip (RFC 9110 section 8.4.1.3), whether the client accepts it or refuses it.
        String encoding = value.substring(start, encEnd);
        if (encoding.equalsIgnoreCase(HTTPValues.ContentEncodings.XGzip)) {
          encoding = HTTPValues.ContentEncodings.Gzip;
        }

        // A weight of zero means the coding is not acceptable (RFC 9110 section 12.4.2), so it is left out.
        if (weight > 0) {
          if (count == cap) {
            cap *= 2;
            encodings = Arrays.copyOf(encodings, cap);
            weights = Arrays.copyOf(weights, cap);
          }
          encodings[count] = encoding;
          weights[count] = weight;
          count++;
        } else if (notAcceptable != null) {
          notAcceptable.add(encoding);
        }
      }

      if (comma < 0) {
        break;
      }
      from = comma + 1;
    }

    if (count == 0) {
      return new ArrayList<>(0);
    }

    // A coding named more than once is acceptable if any of its entries has a weight above zero. RFC 9110 doesn't say what
    // conflicting entries mean, so this takes the reading that never withholds something the client said it accepts, and
    // that doesn't depend on the order of the entries. A set keeps this linear when a client sends thousands of entries.
    if (notAcceptable != null && notAcceptable.size() > firstNotAcceptable) {
      Set<String> accepted = HashSet.newHashSet(count);
      for (int i = 0; i < count; i++) {
        accepted.add(encodings[i].toLowerCase(Locale.ROOT));
      }

      notAcceptable.subList(firstNotAcceptable, notAcceptable.size())
                   .removeIf(refused -> accepted.contains(refused.toLowerCase(Locale.ROOT)));
    }

    // Insertion sort: weight DESC, original index ASC. Stable on equal weights because we only swap on strict less-than. O(N) on the common
    // browser case where every weight is 1.0 and the input is already in priority order.
    for (int i = 1; i < count; i++) {
      String e = encodings[i];
      double w = weights[i];
      int j = i - 1;
      while (j >= 0 && weights[j] < w) {
        encodings[j + 1] = encodings[j];
        weights[j + 1] = weights[j];
        j--;
      }
      encodings[j + 1] = e;
      weights[j + 1] = w;
    }

    List<String> result = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      result.add(encodings[i]);
    }
    return result;
  }

  /**
   * Parses URL encoded data either from a URL parameter list in the query string or the form body.
   *
   * @param data    The data as a character array.
   * @param start   The start index to start parsing from.
   * @param length  The length to parse.
   * @param charset The charset used to decode the key and value. May be null, and will default to UTF-8.
   * @param result  The result Map to put the value into.
   */
  public static void parseEncodedData(byte[] data, int start, int length, Charset charset, Map<String, List<String>> result) {
    // Default to UTF-8
    if (charset == null) {
      charset = StandardCharsets.UTF_8;
    }

    boolean inName = true;
    String name = null;
    String value;
    for (int i = start; i < length; i++) {
      if (data[i] == '=' && inName) {
        // Names can't start with an equal sign
        if (i == start) {
          start++;
          continue;
        }

        inName = false;

        try {
          name = URLDecoder.decode(new String(data, start, i - start, charset), charset);
        } catch (Exception e) {
          name = null; // Malformed
        }

        start = i + 1;
      } else if (data[i] == '&' && !inName) {
        inName = true;

        if (name == null || start > i) {
          continue; // Malformed
        }

        //noinspection DuplicatedCode
        try {
          if (start < i) {
            value = URLDecoder.decode(new String(data, start, i - start, charset), charset);
          } else {
            value = "";
          }

          result.computeIfAbsent(name, key -> new LinkedList<>()).add(value);
        } catch (Exception ignore) {
          // Ignore
        }

        start = i + 1;
        name = null;
      }
    }

    if (name != null && !inName) {
      //noinspection DuplicatedCode
      try {
        if (start < length) {
          value = URLDecoder.decode(new String(data, start, length - start, charset), charset);
        } else {
          value = "";
        }

        result.computeIfAbsent(name, key -> new LinkedList<>()).add(value);
      } catch (Exception ignore) {
        // Ignore
      }
    }
  }

  /**
   * Parses URL encoded data either from a URL parameter list in the query string or the form body. Assumes the values
   * are UTF-8 encoded.
   *
   * @param data   The data as a character array.
   * @param start  The start index to start parsing from.
   * @param length The length to parse.
   * @param result The result Map to put the value into.
   */
  public static void parseEncodedData(byte[] data, int start, int length, Map<String, List<String>> result) {
    parseEncodedData(data, start, length, StandardCharsets.UTF_8, result);
  }

  /**
   * Finds the host an {@code X-Forwarded-Host} header names, which is its first comma-separated entry without
   * surrounding whitespace.
   *
   * @param value The header value, or null if the request has no such header.
   * @return The host with its optional port, or null if there is no header or its first entry is not a valid host
   *     according to {@link #isValidHost(String)}.
   */
  public static String parseForwardedHost(String value) {
    if (value == null) {
      return null;
    }

    int comma = value.indexOf(',');
    String host = (comma == -1 ? value : value.substring(0, comma)).trim();
    return isValidHost(host) ? host : null;
  }

  /**
   * Parses an HTTP header value that is a standard semicolon-separated list of values.
   *
   * @param value The header value.
   * @return The HeaderValue record.
   */
  public static HeaderValue parseHeaderValue(String value) {
    String headerValue = null;
    Map<String, String> parameters = null;
    char[] chars = value.toCharArray();
    boolean inQuote = false;
    int start = 0;
    for (int i = 0; i < chars.length; i++) {
      char c = chars[i];
      if (!inQuote && c == ';') {
        if (headerValue == null) {
          headerValue = new String(chars, start, i - start);
        } else if (start != -1) {
          // RFC 9110 section 5.6.6 allows an empty parameter between two semicolons, and there is nothing to parse.
          if (parameters == null) {
            parameters = new HashMap<>();
          }

          parseHeaderParameter(chars, start, i, parameters);
        }

        start = -1;
      } else if (!inQuote && !Character.isWhitespace(c) && start == -1) {
        start = i;
      } else if (!inQuote && c == '"') {
        inQuote = true;
      } else if (inQuote && c == '\\' && i < chars.length - 2 && chars[i + 1] == '"') {
        i++; // Skip the next quote character since it is escaped
      } else if (inQuote && c == '"') {
        inQuote = false;
      }
    }

    // Add any final part
    if (start != -1) {
      if (headerValue == null) {
        headerValue = new String(chars, start, chars.length - start);
      } else {
        if (parameters == null) {
          parameters = new HashMap<>();
        }

        parseHeaderParameter(chars, start, chars.length, parameters);
      }
    }

    if (parameters == null) {
      parameters = Map.of();
    }

    return new HeaderValue(headerValue, parameters);
  }

  /**
   * Parses the request preamble directly from the given InputStream.
   * <p>
   * The HTTP request is made up of the request line, headers and an optional body. The request preamble comprises the
   * Request line and the Headers. All that remains after the preamble is the optional body.
   *
   * @param inputStream          The input stream to read the preamble from.
   * @param maxRequestHeaderSize The maximum number of bytes to read for the header. If exceed throw an exception.
   * @param request              The HTTP request to populate.
   * @param requestBuffer        A buffer used for reading to help reduce memory thrashing.
   * @param readObserver         An observer that is called once one byte has been read.
   * @throws IOException If the read fails.
   */
  public static void parseRequestPreamble(PushbackInputStream inputStream, int maxRequestHeaderSize, HTTPRequest request,
                                          byte[] requestBuffer, Runnable readObserver)
      throws IOException {
    RequestPreambleState state = RequestPreambleState.RequestMethodStart;
    // Local byte[]+int for the request-line tokens (method, path, protocol). The header block is accumulated separately
    // by the HTTPFieldParser below.
    byte[] valueBuffer = new byte[512];
    int valueLen = 0;

    HTTPFieldParser fieldParser = null;
    FieldConsumer consumer = new FieldConsumer() {
      @Override
      public void emptyField(String name) {
        // RFC 9110 §8.6 and RFC 9112 §6.1 — Content-Length is 1*DIGIT and Transfer-Encoding needs at least one coding, so
        // an empty one is invalid framing and must not be read as the header being absent. Keep it, with an empty value,
        // so that the preamble validation rejects the request. Every other empty header is dropped.
        if (name.equalsIgnoreCase(HTTPValues.Headers.ContentLength) || name.equalsIgnoreCase(HTTPValues.Headers.TransferEncoding)) {
          request.addHeader(name, "");
        }
      }

      @Override
      public void field(String name, String value) {
        request.addHeader(name, value);
      }
    };

    int read = 0;
    int index = 0;
    int preambleLength = 0;

    while (fieldParser == null || !fieldParser.isComplete()) {
      long start = System.currentTimeMillis();
      read = inputStream.read(requestBuffer);

      // We have not yet reached the end of the preamble. If there are no more bytes to read, the connection must have been closed by the client.
      if (read < 0) {
        long waited = System.currentTimeMillis() - start;
        throw new ConnectionClosedException(String.format("Read returned [%d] after waiting [%d] ms", read, waited));
      }

      logger.log(Level.TRACE, "Read [{0}] from client for preamble.", read);

      // Tell the callback that we've read at least one byte
      if (preambleLength == 0) {
        readObserver.run();
      }

      index = 0;

      // Phase 1: the request line. Drive RequestPreambleState until the request-line CRLF has been consumed
      // (state == RequestLF), storing the method, path, and protocol as each token ends.
      if (fieldParser == null) {
        for (; index < read && state != RequestPreambleState.RequestLF; index++) {
          byte ch = requestBuffer[index];
          RequestPreambleState nextState = state.next(ch);
          if (nextState != state) {
            switch (state) {
              case RequestMethod ->
                  request.setMethod(HTTPMethod.of(new String(valueBuffer, 0, valueLen, StandardCharsets.UTF_8)));
              case RequestPath -> request.setPath(new String(valueBuffer, 0, valueLen, StandardCharsets.UTF_8));
              case RequestProtocol -> request.setProtocol(new String(valueBuffer, 0, valueLen, StandardCharsets.UTF_8));
              default -> {
                // Non-storing request-line states (the SP and CR states) have nothing to flush.
              }
            }

            if (nextState.store()) {
              valueLen = 0;
              valueBuffer[valueLen++] = ch;
            }
          } else if (state.store()) {
            if (valueLen == valueBuffer.length) {
              valueBuffer = Arrays.copyOf(valueBuffer, valueBuffer.length * 2);
            }
            valueBuffer[valueLen++] = ch;
          }

          state = nextState;
        }

        // The request line is done once we reach RequestLF; hand the header block to the shared field parser.
        if (state == RequestPreambleState.RequestLF) {
          fieldParser = new HTTPFieldParser();
        }
      }

      // Phase 2: the header field block.
      if (fieldParser != null) {
        index += fieldParser.feed(requestBuffer, index, read - index, consumer);
      }

      // index is the number of bytes we processed as part of the preamble this iteration.
      preambleLength += index;
      if (maxRequestHeaderSize != -1 && preambleLength > maxRequestHeaderSize) {
        throw new RequestHeadersTooLargeException(maxRequestHeaderSize, "The maximum size of the request header has been exceeded. The maximum size is [" + maxRequestHeaderSize + "] bytes.");
      }
    }

    // Push back the leftover bytes (the start of the body, or the next pipelined request).
    if (index < read) {
      inputStream.push(requestBuffer, index, read - index);
    }
  }

  /**
   * Validates every attacker-influenceable surface of a response head — status message, header names and values, and
   * cookie names, values, domains, and paths. This is the single choke point for the HTTP response-splitting defense
   * (see docs/design/2026-04-20-audit.md Vuln 4), shared by the HTTP/1.1 preamble writer
   * ({@link #writeResponsePreamble}) and the HTTP/2 HEADERS emission
   * ({@code HTTP2OutputProtocol.commitHeaders}). Validation is concentrated here rather than in the setters so that
   * direct mutation of the internal header map (via {@code getHeadersMap()}) or a Cookie's public fields cannot bypass
   * it. On HTTP/2 the status message is validated even though h2 never emits a reason phrase — one shared method,
   * fail-fast, identical handler-visible behavior across protocols.
   *
   * @param response The response to validate.
   * @throws IllegalArgumentException If any field contains a character that would enable header injection (CR, LF,
   *                                  NUL, and additionally {@code ;} in cookie attributes).
   */
  public static void validateResponse(HTTPResponse response) {
    validateResponseFieldValue(response.getStatusMessage(), "status message");
    for (var entry : response.getHeadersMap().entrySet()) {
      String name = entry.getKey();
      validateResponseHeaderName(name);
      for (String value : entry.getValue()) {
        validateResponseFieldValue(value, "value of response header [" + name + "]");
      }
    }

    for (var cookie : response.getCookies()) {
      validateResponseHeaderName(cookie.name);
      validateResponseCookieAttribute(cookie.value, "value of cookie [" + cookie.name + "]");
      validateResponseCookieAttribute(cookie.domain, "domain of cookie [" + cookie.name + "]");
      validateResponseCookieAttribute(cookie.path, "path of cookie [" + cookie.name + "]");
    }
  }

  /**
   * Validates that a cookie value, domain, or path contains no CR, LF, NUL, or {@code ;}. The first three split the
   * HTTP response; a semicolon would inject an additional cookie attribute (e.g., {@code Secure},
   * {@code Domain=attacker.example}).
   *
   * @param value     The value to validate.
   * @param fieldName A human-readable description of the field, used in the exception message.
   * @throws IllegalArgumentException If the value contains CR, LF, NUL, or {@code ;}.
   */
  public static void validateResponseCookieAttribute(String value, String fieldName) {
    if (value == null) {
      return;
    }

    // String.indexOf(char) is a HotSpot intrinsic (vectorized on compact strings), materially faster than a per-char charAt loop on the
    // common path where no bad chars are present.
    int cr = value.indexOf('\r');
    int lf = value.indexOf('\n');
    int nul = value.indexOf('\0');
    int sc = value.indexOf(';');
    if (cr < 0 && lf < 0 && nul < 0 && sc < 0) {
      return;
    }

    int badIdx = firstNonNegativeMin(cr, lf, nul, sc);
    throw makeInvalidFieldCharException(value.charAt(badIdx), badIdx, fieldName);
  }

  /**
   * Validates that a string intended for a response field value (header value, status message, redirect URI) contains
   * no CR, LF, or NUL. Any of these would split the HTTP response and allow an attacker to forge headers or additional
   * responses.
   *
   * @param value     The value to validate.
   * @param fieldName A human-readable description of the field, used in the exception message.
   * @throws IllegalArgumentException If the value contains CR, LF, or NUL.
   */
  public static void validateResponseFieldValue(String value, String fieldName) {
    if (value == null) {
      return;
    }

    int cr = value.indexOf('\r');
    int lf = value.indexOf('\n');
    int nul = value.indexOf('\0');
    if (cr < 0 && lf < 0 && nul < 0) {
      return;
    }

    int badIdx = firstNonNegativeMin(cr, lf, nul);
    throw makeInvalidFieldCharException(value.charAt(badIdx), badIdx, fieldName);
  }

  /**
   * Validates that a response header name contains only RFC 7230 tchar characters, rejecting CR, LF, NUL, colon,
   * whitespace, and any non-ASCII byte. A caller-supplied name that bypasses this check would enable HTTP response
   * header injection.
   *
   * @param name The header name to validate.
   * @throws IllegalArgumentException If the name is empty or contains any non-token character.
   */
  public static void validateResponseHeaderName(String name) {
    if (name == null) {
      return;
    }

    if (name.isEmpty()) {
      throw new IllegalArgumentException("Response header name must not be empty.");
    }

    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      if (c >= 128 || !TOKEN_CHARS[c]) {
        throw new IllegalArgumentException("Invalid character [0x" + String.format("%02X", (int) c) + "] at index [" + i + "] in response header name.");
      }
    }
  }

  /**
   * Writes the HTTP response head section (status line, headers, etc).
   *
   * @param response     The response.
   * @param outputStream The output stream to write the preamble to.
   * @throws IOException If the stream threw an exception.
   */
  public static void writeResponsePreamble(HTTPResponse response, OutputStream outputStream) throws IOException {
    // Response-splitting choke point — validate before any byte is written. If a bad value is found, the IAE
    // propagates to the worker's catch-all, which resets the response and returns a clean 500, rather than flushing a
    // partially-written (and splittable) preamble.
    validateResponse(response);

    writeStatusLine(response, outputStream);

    // Explicit UTF-8 instead of platform-default getBytes(): same bytes on a UTF-8-default JVM (the dominant case) but portable across
    // non-UTF-8 defaults. For ASCII-only header tokens — the dominant traffic — HotSpot takes the compact-string fast path and skips the
    // encoder loop. Preserves existing behavior for non-ASCII header values, which is asserted by the utf8HeaderValues test.
    for (var headers : response.getHeadersMap().entrySet()) {
      String name = headers.getKey();
      for (String value : headers.getValue()) {
        outputStream.write(name.getBytes(StandardCharsets.UTF_8));
        outputStream.write(HTTPValues.ControlBytes.ColonSpace);
        outputStream.write(value.getBytes(StandardCharsets.UTF_8));
        outputStream.write(HTTPValues.ControlBytes.CRLF);
      }
    }

    for (var cookie : response.getCookies()) {
      outputStream.write(HTTPValues.HeaderBytes.SetCookie);
      outputStream.write(HTTPValues.ControlBytes.ColonSpace);
      outputStream.write(cookie.toResponseHeader().getBytes(StandardCharsets.UTF_8));
      outputStream.write(HTTPValues.ControlBytes.CRLF);
    }

    outputStream.write(HTTPValues.ControlBytes.CRLF);
  }

  /**
   * Builds the table of characters a registered name can hold besides a percent-encoded octet:
   * {@code unreserved / sub-delims} (RFC 3986 §3.2.2).
   */
  private static boolean[] buildHostCharTable() {
    boolean[] table = new boolean[128];
    for (char c = 0; c < 128; c++) {
      table[c] = isUnreservedCharacter(c);
    }

    for (char c : "!$&'()*+,;=".toCharArray()) {
      table[c] = true;
    }

    return table;
  }

  private static boolean[] buildTokenCharTable() {
    boolean[] table = new boolean[128];
    for (int c = 0; c < 128; c++) {
      table[c] = isTokenCharacter((byte) c);
    }
    return table;
  }

  private static int firstNonNegativeMin(int... values) {
    int min = Integer.MAX_VALUE;
    for (int v : values) {
      if (v >= 0 && v < min) {
        min = v;
      }
    }
    return min;
  }

  private static boolean isHexadecimalCharacter(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
  }

  private static boolean isHostCharacter(char c) {
    return c < HOST_CHARS.length && HOST_CHARS[c];
  }

  private static boolean isIPv6Character(char c) {
    return isHexadecimalCharacter(c) || c == ':' || c == '.';
  }

  /**
   * @param c The character.
   * @return True if the character is {@code unreserved = ALPHA / DIGIT / "-" / "." / "_" / "~"} (RFC 3986 §2.3).
   */
  private static boolean isUnreservedCharacter(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_' || c == '~';
  }

  private static IllegalArgumentException makeInvalidFieldCharException(char c, int index, String fieldName) {
    return new IllegalArgumentException("Invalid character [0x" + String.format("%02X", (int) c) + "] at index [" + index + "] in " + fieldName + ".");
  }

  /**
   * Handles header parameters, which might be encoded. Some examples:
   * <p>
   * <pre>
   * - Content-Disposition: attachment; filename*=UTF-8''%E2%82%AC%20rates.pdf - parses and decodes `filename`
   * - Content-Disposition: attachment; filename="invoice.pdf" - parses `filename` but doesn't decode without `*`
   * - Accept: text/html; q=0.9, application/xhtml+xml; q=0.8 - parses the `q` parameters
   * - Content-Type: text/html; charset=UTF-8 - parses `charset`
   * </pre>
   * <p>
   * Only the extended form of RFC 8187 ({@code name*=charset'language'value}) is percent-decoded. Every other value is
   * taken as written, so a percent sign in a file name stays a percent sign. A malformed parameter never fails the
   * header: an extended value that can't be decoded is ignored, as RFC 8187 section 3.2.1 allows, and a value with a
   * quote that is never closed ends where the parameter does.
   *
   * @param chars      The character array from the header value.
   * @param start      The start index that starts the parameters.
   * @param end        The end value that is the end of the parameters.
   * @param parameters A Map to put the key-value pairs in.
   */
  private static void parseHeaderParameter(char[] chars, int start, int end, Map<String, String> parameters) {
    boolean encoded = false;
    Charset charset = null;
    String name = null;
    for (int i = start; i < end; i++) {
      if (name == null && chars[i] == '*') {
        encoded = true;
        name = HTTPTools.asciiLowerCase(new String(chars, start, i - start));
        start = i + 2;
      } else if (name == null && chars[i] == '=') {
        name = HTTPTools.asciiLowerCase(new String(chars, start, i - start));
        start = i + 1;
      } else if (name != null && encoded && charset == null && chars[i] == '\'' && i >= start) {
        String charsetName = new String(chars, start, i - start);
        try {
          charset = Charset.forName(charsetName);
        } catch (IllegalArgumentException e) {
          // Covers both IllegalCharsetNameException and UnsupportedCharsetException.
          charset = StandardCharsets.UTF_8; // Fallback to UTF-8
        }
        start = i + 1;
      } else if (name != null && encoded && charset != null && chars[i] == '\'') {
        start = i + 1;
      }
    }

    // This is an invalid parameter, but we won't fail here
    if (start >= end) {
      if (name != null) {
        parameters.put(name, "");
      }

      return;
    }

    if (chars[start] == '"') {
      start++;
    }

    if (end > start && chars[end - 1] == '"') {
      end--;
    }

    String value = new String(chars, start, end - start);
    if (encoded) {
      try {
        value = URLDecoder.decode(value, Objects.requireNonNullElse(charset, StandardCharsets.UTF_8));
      } catch (IllegalArgumentException e) {
        return;
      }
    }

    if (name == null) {
      name = value;
      value = "";
    }

    // Prefer the encoded version
    if (!parameters.containsKey(name) || encoded) {
      parameters.put(name, value);
    }
  }

  /**
   * Parses a qvalue (RFC 9110 section 12.4.2), ignoring whitespace around it.
   *
   * <pre>
   *   qvalue = ( "0" [ "." 0*3DIGIT ] ) / ( "1" [ "." 0*3("0") ] )
   * </pre>
   *
   * @param value the string that holds the qvalue
   * @param start the index of its first character
   * @param end   the index after its last character
   * @return the weight, or the default weight of one if the characters are not a qvalue
   */
  private static double parseQValue(String value, int start, int end) {
    while (start < end && (value.charAt(start) == ' ' || value.charAt(start) == '\t')) {
      start++;
    }
    while (end > start && (value.charAt(end - 1) == ' ' || value.charAt(end - 1) == '\t')) {
      end--;
    }

    // At most a digit, a decimal point and three more digits
    int length = end - start;
    if (length < 1 || length > 5) {
      return 1.0;
    }

    char first = value.charAt(start);
    if ((first != '0' && first != '1') || (length > 1 && value.charAt(start + 1) != '.')) {
      return 1.0;
    }

    int thousandths = 0;
    int place = 100;
    for (int i = start + 2; i < end; i++) {
      char c = value.charAt(i);
      if (c < '0' || c > '9' || (first == '1' && c != '0')) {
        return 1.0;
      }

      thousandths += (c - '0') * place;
      place /= 10;
    }

    return first == '1' ? 1.0 : thousandths / 1000.0;
  }

  /**
   * Writes out the status line to the given OutputStream.
   *
   * @param response The response to pull the status information from.
   * @param out      The OutputStream.
   * @throws IOException If the stream threw an exception.
   */
  private static void writeStatusLine(HTTPResponse response, OutputStream out) throws IOException {
    out.write(HTTPValues.ProtocolBytes.HTTTP1_1);
    out.write(' ');
    out.write(Integer.toString(response.getStatus()).getBytes(StandardCharsets.UTF_8));
    out.write(' ');
    if (response.getStatusMessage() != null) {
      out.write(response.getStatusMessage().getBytes(StandardCharsets.UTF_8));
    }
    out.write(HTTPValues.ControlBytes.CRLF);
  }

  /**
   * A record that stores a parameterized header value.
   *
   * @param value      The initial value of the header.
   * @param parameters The parameters.
   */
  public record HeaderValue(String value, Map<String, String> parameters) {
  }
}
