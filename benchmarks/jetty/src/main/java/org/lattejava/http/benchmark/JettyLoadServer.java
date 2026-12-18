/*
 * Copyright (c) 2025-2026, FusionAuth, All Rights Reserved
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
package org.lattejava.http.benchmark;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

import org.eclipse.jetty.alpn.server.ALPNServerConnectionFactory;
import org.eclipse.jetty.http2.server.HTTP2CServerConnectionFactory;
import org.eclipse.jetty.http2.server.HTTP2ServerConnectionFactory;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.SecureRequestCustomizer;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.SslConnectionFactory;
import org.eclipse.jetty.util.Blocker;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.ssl.SslContextFactory;

public class JettyLoadServer {
  private static final Map<Integer, byte[]> Blobs = new HashMap<>();

  public static void main(String[] args) throws Exception {
    Server server = new Server();

    // Port 8080: HTTP/1.1 + h2c (cleartext) — used by wrk and h2load h2c scenarios.
    HttpConfiguration httpConfig = new HttpConfiguration();
    HttpConnectionFactory http1 = new HttpConnectionFactory(httpConfig);
    HTTP2CServerConnectionFactory h2c = new HTTP2CServerConnectionFactory(httpConfig);
    ServerConnector connector = new ServerConnector(server, http1, h2c);
    connector.setPort(8080);
    connector.setAcceptQueueSize(200);
    server.addConnector(connector);

    // Port 8443: TLS + ALPN negotiating h2 or http/1.1 — used by h2load TLS scenarios.
    // Loads the fixed self-signed benchmark cert from benchmarks/certs/.
    // start.sh runs from build/dist, so we walk up: dist → build → jetty → benchmarks → certs.
    SslContextFactory.Server sslContextFactory = new SslContextFactory.Server();
    sslContextFactory.setKeyStorePath("../../../certs/keystore.p12");
    sslContextFactory.setKeyStorePassword("benchmark");
    sslContextFactory.setKeyStoreType("PKCS12");

    HttpConfiguration httpsConfig = new HttpConfiguration(httpConfig);
    httpsConfig.addCustomizer(new SecureRequestCustomizer());

    // ALPN negotiation: advertises h2 (preferred) and http/1.1.
    ALPNServerConnectionFactory alpn = new ALPNServerConnectionFactory();
    alpn.setDefaultProtocol("h2");

    HTTP2ServerConnectionFactory h2 = new HTTP2ServerConnectionFactory(httpsConfig);
    HttpConnectionFactory https1 = new HttpConnectionFactory(httpsConfig);
    SslConnectionFactory ssl = new SslConnectionFactory(sslContextFactory, alpn.getProtocol());

    ServerConnector tlsConnector = new ServerConnector(server, ssl, alpn, h2, https1);
    tlsConnector.setPort(8443);
    tlsConnector.setAcceptQueueSize(200);
    server.addConnector(tlsConnector);

    server.setHandler(new LoadHandler());
    server.start();
    System.out.println("Jetty server started on port 8080 (h2c) and port 8443 (TLS+ALPN h2)");
    server.join();
  }

  private static byte[] readRequestBody(Request request) throws Exception {
    try (InputStream is = Content.Source.asInputStream(request)) {
      return is.readAllBytes();
    }
  }

  static class LoadHandler extends Handler.Abstract {
    @Override
    public boolean handle(Request request, Response response, Callback callback) throws Exception {
      String path = Request.getPathInContext(request);
      try {
        switch (path) {
          case "/" -> handleNoOp(request, response, callback);
          case "/no-read" -> handleNoRead(request, response, callback);
          case "/hello" -> handleHello(request, response, callback);
          case "/file" -> handleFile(request, response, callback);
          case "/load" -> handleLoad(request, response, callback);
          case "/compute" -> handleCompute(request, response, callback);
          case "/io" -> handleIO(request, response, callback);
          case "/large-response" -> handleLargeResponse(request, response, callback);
          case "/stream" -> handleStream(request, response, callback);
          default -> handleFailure(request, response, path, callback);
        }
      } catch (Exception e) {
        response.setStatus(500);
        callback.succeeded();
      }
      return true;
    }

    private void handleCompute(Request request, Response response, Callback callback) throws Exception {
      int rounds = 5000;
      String roundsParam = queryParam(request, "rounds");
      if (roundsParam != null) {
        rounds = Integer.parseInt(roundsParam);
      }
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] hash = new byte[32];
      for (int i = 0; i < rounds; i++) {
        hash = md.digest(hash);
      }
      byte[] body = HexFormat.of().formatHex(hash).getBytes(StandardCharsets.UTF_8);
      response.setStatus(200);
      response.getHeaders().put("Content-Type", "text/plain");
      response.write(true, ByteBuffer.wrap(body), callback);
    }

    private void handleFailure(Request request, Response response, String path, Callback callback) throws Exception {
      readRequestBody(request);
      byte[] body = ("Invalid path [" + path + "]. Supported paths include [/, /no-read, /hello, /file, /load, /compute, /io, /stream].").getBytes(StandardCharsets.UTF_8);
      response.setStatus(400);
      response.getHeaders().put("Content-Type", "text/plain");
      response.write(true, ByteBuffer.wrap(body), callback);
    }

    private void handleFile(Request request, Response response, Callback callback) throws Exception {
      readRequestBody(request);

      int size = 1024 * 1024;
      String query = request.getHttpURI().getQuery();
      if (query != null) {
        for (String param : query.split("&")) {
          String[] kv = param.split("=", 2);
          if (kv.length == 2 && kv[0].equals("size")) {
            size = Integer.parseInt(kv[1]);
          }
        }
      }

      byte[] blob = Blobs.get(size);
      if (blob == null) {
        synchronized (Blobs) {
          blob = Blobs.get(size);
          if (blob == null) {
            System.out.println("Build file with size : " + size);
            String s = "Lorem ipsum dolor sit amet";
            String body = s.repeat((size + s.length() - 1) / s.length()).substring(0, size);
            assert body.length() == size;
            Blobs.put(size, body.getBytes(StandardCharsets.UTF_8));
            blob = Blobs.get(size);
            assert blob != null;
          }
        }
      }

      response.setStatus(200);
      response.getHeaders().put("Content-Type", "application/octet-stream");
      response.write(true, ByteBuffer.wrap(blob), callback);
    }

    private void handleHello(Request request, Response response, Callback callback) throws Exception {
      readRequestBody(request);
      byte[] body = "Hello world".getBytes(StandardCharsets.UTF_8);
      response.setStatus(200);
      response.getHeaders().put("Content-Type", "text/plain");
      response.write(true, ByteBuffer.wrap(body), callback);
    }

    private void handleIO(Request request, Response response, Callback callback) throws Exception {
      int ms = 10;
      String msParam = queryParam(request, "ms");
      if (msParam != null) {
        ms = Integer.parseInt(msParam);
      }
      Thread.sleep(ms);
      byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
      response.setStatus(200);
      response.getHeaders().put("Content-Type", "text/plain");
      response.write(true, ByteBuffer.wrap(body), callback);
    }

    private void handleLargeResponse(Request request, Response response, Callback callback) throws Exception {
      // Single-shot write; contrast with /stream which writes per-chunk with explicit completion-per-chunk.
      int size = 131072;
      String sizeParam = queryParam(request, "size");
      if (sizeParam != null) {
        size = Integer.parseInt(sizeParam);
      }

      byte[] blob = Blobs.get(size);
      if (blob == null) {
        synchronized (Blobs) {
          blob = Blobs.get(size);
          if (blob == null) {
            String s = "Lorem ipsum dolor sit amet";
            String body = s.repeat((size + s.length() - 1) / s.length()).substring(0, size);
            Blobs.put(size, body.getBytes(StandardCharsets.UTF_8));
            blob = Blobs.get(size);
          }
        }
      }

      response.setStatus(200);
      response.getHeaders().put("Content-Type", "application/octet-stream");
      response.write(true, ByteBuffer.wrap(blob), callback);
    }

    private void handleLoad(Request request, Response response, Callback callback) throws Exception {
      // Note that this should be mostly the same between all load tests.
      // - See benchmarks/self
      byte[] body = readRequestBody(request);
      byte[] result = Base64.getEncoder().encode(body);
      response.setStatus(200);
      response.getHeaders().put("Content-Type", "text/plain");
      response.write(true, ByteBuffer.wrap(result), callback);
    }

    private void handleNoOp(Request request, Response response, Callback callback) throws Exception {
      readRequestBody(request);
      response.setStatus(200);
      callback.succeeded();
    }

    private void handleNoRead(Request request, Response response, Callback callback) {
      response.setStatus(200);
      callback.succeeded();
    }

    private void handleStream(Request request, Response response, Callback callback) throws Exception {
      int size = 131072;
      String sizeParam = queryParam(request, "size");
      if (sizeParam != null) {
        size = Integer.parseInt(sizeParam);
      }

      byte[] blob = Blobs.get(size);
      if (blob == null) {
        synchronized (Blobs) {
          blob = Blobs.get(size);
          if (blob == null) {
            String s = "Lorem ipsum dolor sit amet";
            String body = s.repeat((size + s.length() - 1) / s.length()).substring(0, size);
            Blobs.put(size, body.getBytes(StandardCharsets.UTF_8));
            blob = Blobs.get(size);
          }
        }
      }

      response.setStatus(200);
      response.getHeaders().put("Content-Type", "application/octet-stream");

      int chunkSize = 8192;
      int offset = 0;
      while (offset < blob.length) {
        int len = Math.min(chunkSize, blob.length - offset);
        ByteBuffer chunk = ByteBuffer.wrap(blob, offset, len);
        offset += len;
        if (offset == blob.length) {
          response.write(true, chunk, callback);
        } else {
          // Jetty allows one pending write at a time, so wait for each chunk before writing the next.
          try (Blocker.Callback blocker = Blocker.callback()) {
            response.write(false, chunk, blocker);
            blocker.block();
          }
        }
      }
    }

    private static String queryParam(Request request, String name) {
      String query = request.getHttpURI().getQuery();
      if (query == null) {
        return null;
      }
      for (String param : query.split("&")) {
        String[] kv = param.split("=", 2);
        if (kv.length == 2 && kv[0].equals(name)) {
          return kv[1];
        }
      }
      return null;
    }
  }
}
