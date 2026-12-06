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
package org.lattejava.http.tests.security;

import module java.base;
import module java.net.http;
import module org.lattejava.http;
import module org.testng;
import java.nio.file.Files;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;

import org.lattejava.http.tests.server.*;

import static org.testng.Assert.*;

/**
 * Tests parsing of certificate chains and keys.
 *
 * @author Mark Manes
 */
public class SecurityToolsTest extends BaseTest {
  private static Path projectDir;

  @BeforeClass
  public static void setUp() {
    projectDir = Path.of("");
  }

  @Test
  public void securityContextMangling() throws Exception {
    // Use case: Building client and server SSL contexts and serving HTTPS leaves the JVM's default SSL context and
    // HTTPS socket factory untouched, so code relying on the defaults does not start trusting the test CA.
    var defaultContext = SSLContext.getDefault();
    var defaultHttpsSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory();

    var clientContext = SecurityTools.clientContext(rootCertificate);
    SecurityTools.serverContext(certificate, keyPair.getPrivate());
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0,
        new Certificate[]{certificate, intermediateCertificate}, keyPair.getPrivate());
    try (var server = new HTTPServer().withHandler((_, res) -> res.setStatus(200)).withListener(listener).start()) {
      URI uri = URI.create("https://local.lattejava.org:" + server.getActualPort() + "/");

      // A client built from the test CA trusts the server.
      try (var client = HttpClient.newBuilder().sslContext(clientContext).version(HttpClient.Version.HTTP_1_1).build()) {
        var response = client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(response.statusCode(), 200);
      }

      // A client on the JVM defaults still rejects the test CA.
      try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
        var e = expectThrows(IOException.class, () -> client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.discarding()));
        assertTrue(hasCause(e, SSLHandshakeException.class), "Expected a TLS handshake failure, got: " + e);
      }
    }

    assertSame(SSLContext.getDefault(), defaultContext);
    assertSame(HttpsURLConnection.getDefaultSSLSocketFactory(), defaultHttpsSocketFactory);
  }

  @Test
  public void parseCertificatesEmpty() {
    // Use case: Parsing PEM text that contains no certificates is rejected rather than returning an empty chain.
    var e = expectThrows(IllegalArgumentException.class, () -> SecurityTools.parseCertificates(""));
    assertEquals(e.getMessage(), "Empty certificate list");
  }

  @Test
  public void parseCertificatesMissingIssuer() throws Exception {
    // Use case: A chain whose leaf's issuer is absent from the PEM text is rejected with an error naming that issuer.
    String pem = toPEM(certificate) + toPEM(rootCertificate);
    var e = expectThrows(IllegalArgumentException.class, () -> SecurityTools.parseCertificates(pem));
    assertEquals(e.getMessage(), "Missing issuer cert for " + ((X509Certificate) certificate).getIssuerX500Principal());
  }

  @DataProvider
  public Object[][] pemDelimiters() {
    return new Object[][]{
        {SecurityTools.P8_KEY_START},
        {SecurityTools.P8_KEY_END}
    };
  }

  @Test(dataProvider = "pemDelimiters")
  public void parseDERFromPEMMissingDelimiter(String missingDelimiter) {
    // Use case: PEM text missing its BEGIN or its END delimiter is rejected as an invalid PEM format.
    String pem = toPEM(keyPair.getPrivate()).replace(missingDelimiter, "");

    var e = expectThrows(IllegalArgumentException.class,
        () -> SecurityTools.parseDERFromPEM(pem, SecurityTools.P8_KEY_START, SecurityTools.P8_KEY_END));
    assertEquals(e.getMessage(), "Invalid PEM format");
  }

  @Test
  public void parsePrivateKeyRoundTrip() throws Exception {
    // Use case: A generated RSA private key written as PKCS#8 PEM parses back to an equivalent RSA key.
    KeyPair generated = generateNewRSAKeyPair();
    var original = (RSAPrivateKey) generated.getPrivate();

    RSAPrivateKey parsed = SecurityTools.parsePrivateKey(toPEM(original));
    assertEquals(parsed.getModulus(), original.getModulus());
    assertEquals(parsed.getPrivateExponent(), original.getPrivateExponent());
    assertEquals(parsed.getEncoded(), original.getEncoded());
  }

  @Test
  public void pemStringListenerServesHTTPS() throws Exception {
    // Use case: A listener configured from PEM strings, with the chain given issuer-first, reorders the chain and
    // serves HTTPS that a client trusting only the root CA accepts.
    String chainPEM = toPEM(intermediateCertificate) + toPEM(certificate);
    String keyPEM = toPEM(keyPair.getPrivate());

    // Both PEM-string constructors parse the chain leaf-first.
    var portOnly = new HTTPListenerConfiguration(4242, chainPEM, keyPEM);
    assertEquals(portOnly.getCertificateChain(), new Certificate[]{certificate, intermediateCertificate});
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, chainPEM, keyPEM);
    assertEquals(listener.getCertificateChain(), new Certificate[]{certificate, intermediateCertificate});
    assertEquals(listener.getPrivateKey().getEncoded(), keyPair.getPrivate().getEncoded());

    // Serve a request over TLS.
    try (var server = new HTTPServer().withHandler((req, res) -> {
                                        res.setStatus(200);
                                        res.getOutputStream().write(req.getScheme().getBytes(StandardCharsets.UTF_8));
                                      })
                                      .withListener(listener)
                                      .start();
         var client = HttpClient.newBuilder()
                                .sslContext(SecurityTools.clientContext(rootCertificate))
                                .version(HttpClient.Version.HTTP_1_1)
                                .build()) {
      URI uri = URI.create("https://local.lattejava.org:" + server.getActualPort() + "/");
      var response = client.send(HttpRequest.newBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), "https");
    }
  }

  @Test
  public void testParseCertificateChain() throws Exception {
    // Test that a combined server and intermediate certificate parse from the same file
    var combinedPem = Files.readString(projectDir.resolve("src/test/resources/test-intermediate-server-combined.pem"));
    var rootPem = Files.readString(projectDir.resolve("src/test/resources/test-root-ca.pem"));

    var certs = SecurityTools.parseCertificates(combinedPem);
    var rootCert = SecurityTools.parseCertificate(rootPem);
    assertEquals(certs.length, 3);

    // Ensure that the combined server certificate chain validate up to the root. This will throw an exception on validation failure.
    validateCertPath(rootCert, certs);
  }

  @Test
  public void parseCertificatesWithoutLeaf() throws Exception {
    // Use case: A chain where every certificate issues another certificate in the chain has no leaf and is rejected
    // with an explanation.
    var rootPem = Files.readString(projectDir.resolve("src/test/resources/test-root-ca.pem"));

    var e = expectThrows(IllegalArgumentException.class, () -> SecurityTools.parseCertificates(rootPem + "\n" + rootPem));
    assertEquals(e.getMessage(), "Unable to find the leaf certificate in the certificate chain. Every certificate in the chain is the issuer of a certificate in the chain.");
  }

  private static boolean hasCause(Throwable t, Class<? extends Throwable> type) {
    for (Throwable cause = t; cause != null; cause = cause.getCause()) {
      if (type.isInstance(cause)) {
        return true;
      }
    }
    return false;
  }

  private static String toPEM(Certificate certificate) throws CertificateEncodingException {
    return "-----BEGIN CERTIFICATE-----\n"
        + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(certificate.getEncoded())
        + "\n-----END CERTIFICATE-----\n";
  }

  private static String toPEM(PrivateKey privateKey) {
    return "-----BEGIN PRIVATE KEY-----\n"
        + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(privateKey.getEncoded())
        + "\n-----END PRIVATE KEY-----\n";
  }
}
