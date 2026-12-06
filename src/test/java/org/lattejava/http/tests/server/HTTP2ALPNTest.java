/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module java.net.http;
import module org.lattejava.http;
import module org.testng;

import javax.net.ssl.SSLSocket;

import static org.testng.Assert.*;

/**
 * Verifies ALPN protocol selection for HTTP/2 over TLS.
 *
 * <p>The first test confirms that the server advertises {@code h2} by default and that the JDK client
 * negotiates HTTP/2. The second test confirms that disabling HTTP/2 on the listener causes the server to omit
 * {@code h2} from its ALPN list so the JDK client falls back to HTTP/1.1.
 *
 * @author Daniel DeGroff
 */
public class HTTP2ALPNTest extends BaseTest {
  @Test
  public void alpn_advertises_h2_when_enabled() throws Exception {
    HTTPHandler handler = (req, res) -> res.setStatus(200);
    // Default listener has http2Enabled = true.
    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
    try (var server = makeServer("https", handler, listener).start()) {
      int port = server.getActualPort();
      var sslContext = SecurityTools.clientContext(rootCertificate);
      var client = HttpClient.newBuilder()
                             .sslContext(sslContext)
                             .version(HttpClient.Version.HTTP_2)
                             .build();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/")).build(),
          HttpResponse.BodyHandlers.discarding());
      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2,
          "Server should advertise h2 via ALPN by default; JDK client silently falls back to h1.1 on ALPN failure");
    }
  }

  @Test
  public void alpn_falls_back_to_http_1_1_when_disabled() throws Exception {
    HTTPHandler handler = (req, res) -> res.setStatus(200);
    // Explicitly disable HTTP/2 on the listener.
    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate())
        .withHTTP2Enabled(false);
    try (var server = makeServer("https", handler, listener).start()) {
      int port = server.getActualPort();
      var sslContext = SecurityTools.clientContext(rootCertificate);
      // Even though the client prefers HTTP/2, ALPN negotiation should select http/1.1 because
      // the server does not advertise h2.
      var client = HttpClient.newBuilder()
                             .sslContext(sslContext)
                             .version(HttpClient.Version.HTTP_2)
                             .build();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/")).build(),
          HttpResponse.BodyHandlers.discarding());
      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_1_1,
          "Server should fall back to http/1.1 when h2 is disabled on the listener");
    }
  }

  @Test
  public void http2_preface_after_alpn_http_1_1_is_dropped() throws Exception {
    // Use case: A TLS client that negotiates HTTP/1.1 through ALPN but then sends the HTTP/2 preface is closed without
    // any response bytes and the handler never runs.
    AtomicBoolean handlerRan = new AtomicBoolean();
    HTTPHandler handler = (req, res) -> {
      handlerRan.set(true);
      res.setStatus(200);
    };
    try (var server = makeServer("https", handler, tlsListener()).start();
         var sock = alpnSocket(server.getActualPort(), "http/1.1")) {
      assertEquals(sock.getApplicationProtocol(), "http/1.1");
      // Speak HTTP/2 anyway: preface plus an empty SETTINGS.
      var out = sock.getOutputStream();
      out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      out.write(new byte[]{0, 0, 0, 0x4, 0, 0, 0, 0, 0});
      out.flush();

      assertEquals(readAllOrReset(sock), 0, "Expected the connection to close without a response");
      assertFalse(handlerRan.get(), "The handler must not run for a protocol mismatch");
    }
  }

  @Test
  public void http1_request_after_alpn_h2_is_dropped() throws Exception {
    // Use case: A TLS client that negotiates h2 through ALPN but then sends an HTTP/1.1 request is closed without any
    // response bytes and the handler never runs.
    AtomicBoolean handlerRan = new AtomicBoolean();
    HTTPHandler handler = (req, res) -> {
      handlerRan.set(true);
      res.setStatus(200);
    };
    try (var server = makeServer("https", handler, tlsListener()).start();
         var sock = alpnSocket(server.getActualPort(), "h2")) {
      assertEquals(sock.getApplicationProtocol(), "h2");
      var out = sock.getOutputStream();
      out.write("GET / HTTP/1.1\r\nHost: local.lattejava.org\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      out.flush();

      assertEquals(readAllOrReset(sock), 0, "Expected the connection to close without a response");
      assertFalse(handlerRan.get(), "The handler must not run for a protocol mismatch");
    }
  }

  /** Opens a TLS socket to the server offering only {@code protocol} through ALPN, and completes the handshake. */
  private SSLSocket alpnSocket(int port, String protocol) throws Exception {
    var sslContext = SecurityTools.clientContext(rootCertificate);
    var sock = (SSLSocket) sslContext.getSocketFactory().createSocket("127.0.0.1", port);
    var params = sock.getSSLParameters();
    params.setApplicationProtocols(new String[]{protocol});
    sock.setSSLParameters(params);
    sock.setSoTimeout(5000);
    sock.startHandshake();
    return sock;
  }

  /** Reads until the server closes and returns the number of bytes received; a reset after zero bytes counts as zero. */
  private int readAllOrReset(Socket sock) throws Exception {
    int total = 0;
    byte[] buf = new byte[256];
    try {
      int n;
      while ((n = sock.getInputStream().read(buf)) != -1) {
        total += n;
      }
    } catch (SocketException e) {
      // The server closed while our bytes were unread; the reset still proves nothing was served.
    }
    return total;
  }

  private HTTPListenerConfiguration tlsListener() {
    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    return new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
  }
}
