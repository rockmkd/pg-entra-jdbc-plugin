package com.rockmkd.pgentra;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.postgresql.plugin.AuthenticationPlugin;
import org.postgresql.plugin.AuthenticationRequestType;
import org.postgresql.util.ObjectFactory;
import org.postgresql.util.PSQLException;

public class AzCliAuthPluginTest {

  private static int passed = 0;

  public static void main(String[] args) throws Exception {
    testParseTokenWithEpoch();
    testParseTokenWithLocalTimestamp();
    testCachingAndCharArrayWipingSafety();
    testConcurrentSingleFlightFetch();
    testRefreshWhenNearExpiry();
    testTenantAndResourceArgsPassed();
    testCliFailureProducesClearPSQLException();
    testPgjdbcObjectFactoryInstantiation();
    testVeryLongJwtTokenDoesNotStackOverflow();

    System.out.println("ALL " + passed + " TESTS PASSED");
  }

  private static void testParseTokenWithEpoch() throws Exception {
    long futureEpoch = (System.currentTimeMillis() / 1000L) + 3600;
    String json =
        "{\"accessToken\": \"eyJ.test.token\", \"expires_on\": "
            + futureEpoch
            + ", \"tokenType\": \"Bearer\"}";
    AzCliAuthPlugin.CachedToken tok =
        AzCliAuthPlugin.parseTokenJson(json, System.currentTimeMillis());
    assertEquals("eyJ.test.token", tok.accessToken, "accessToken parsed");
    assertEquals(futureEpoch * 1000L, tok.expiresAtMillis, "expires_on epoch parsed");
    pass("testParseTokenWithEpoch");
  }

  private static void testParseTokenWithLocalTimestamp() throws Exception {
    String json =
        "{\"accessToken\": \"tok-local\", \"expiresOn\": \"2099-01-02 03:04:05.000000\"}";
    AzCliAuthPlugin.CachedToken tok =
        AzCliAuthPlugin.parseTokenJson(json, System.currentTimeMillis());
    assertEquals("tok-local", tok.accessToken, "accessToken parsed");
    assertTrue(tok.expiresAtMillis > System.currentTimeMillis(), "future local expiresOn parsed");
    pass("testParseTokenWithLocalTimestamp");
  }

  private static void testCachingAndCharArrayWipingSafety() throws Exception {
    AzCliAuthPlugin.clearCache();
    Path tempDir = Files.createTempDirectory("pg-entra-test-cache");
    Path counterFile = tempDir.resolve("count.txt");
    long futureEpoch = (System.currentTimeMillis() / 1000L) + 3600;

    Path fakeAz =
        writeFakeAzScript(
            tempDir,
            "#!/bin/sh\n"
                + "echo x >> \""
                + counterFile
                + "\"\n"
                + "echo '{\"accessToken\":\"shared-token-123\",\"expires_on\":"
                + futureEpoch
                + "}'\n");

    Properties props = new Properties();
    props.setProperty(AzCliAuthPlugin.PROP_CLI_PATH, fakeAz.toString());

    // Simulate pgjdbc instantiating a new plugin per connection and wiping char[] after each call
    AzCliAuthPlugin p1 = new AzCliAuthPlugin(props);
    char[] pwd1 = p1.getPassword(AuthenticationRequestType.CLEARTEXT_PASSWORD);
    assertEquals("shared-token-123", new String(pwd1), "first call returns token");
    Arrays.fill(pwd1, '\0');

    AzCliAuthPlugin p2 = new AzCliAuthPlugin(props);
    char[] pwd2 = p2.getPassword(AuthenticationRequestType.CLEARTEXT_PASSWORD);
    assertEquals("shared-token-123", new String(pwd2), "second call unaffected by char[] wipe");
    Arrays.fill(pwd2, '\0');

    List<String> lines = Files.readAllLines(counterFile);
    assertEquals(1, lines.size(), "az CLI invoked exactly once across two plugin instances");
    pass("testCachingAndCharArrayWipingSafety");
  }

  private static void testConcurrentSingleFlightFetch() throws Exception {
    AzCliAuthPlugin.clearCache();
    Path tempDir = Files.createTempDirectory("pg-entra-test-concurrent");
    Path counterFile = tempDir.resolve("count.txt");
    long futureEpoch = (System.currentTimeMillis() / 1000L) + 3600;

    Path fakeAz =
        writeFakeAzScript(
            tempDir,
            "#!/bin/sh\n"
                + "sleep 0.2\n"
                + "echo x >> \""
                + counterFile
                + "\"\n"
                + "echo '{\"accessToken\":\"concurrent-token\",\"expires_on\":"
                + futureEpoch
                + "}'\n");

    Properties props = new Properties();
    props.setProperty(AzCliAuthPlugin.PROP_CLI_PATH, fakeAz.toString());

    ExecutorService pool = Executors.newFixedThreadPool(10);
    try {
      List<Callable<String>> tasks = new ArrayList<>();
      for (int i = 0; i < 10; i++) {
        tasks.add(
            () -> {
              AzCliAuthPlugin plugin = new AzCliAuthPlugin(props);
              char[] pwd = plugin.getPassword(AuthenticationRequestType.CLEARTEXT_PASSWORD);
              return new String(pwd);
            });
      }
      List<Future<String>> futures = pool.invokeAll(tasks);
      for (Future<String> f : futures) {
        assertEquals("concurrent-token", f.get(), "all 10 concurrent connections get token");
      }
    } finally {
      pool.shutdownNow();
    }

    List<String> lines = Files.readAllLines(counterFile);
    assertEquals(1, lines.size(), "10 concurrent DB connections invoke az only once");
    pass("testConcurrentSingleFlightFetch");
  }

  private static void testRefreshWhenNearExpiry() throws Exception {
    AzCliAuthPlugin.clearCache();
    Path tempDir = Files.createTempDirectory("pg-entra-test-refresh");
    Path counterFile = tempDir.resolve("count.txt");
    // Expires in 2 minutes -> inside the 5-minute refresh buffer -> must re-fetch on next call
    long nearExpiryEpoch = (System.currentTimeMillis() / 1000L) + 120;

    Path fakeAz =
        writeFakeAzScript(
            tempDir,
            "#!/bin/sh\n"
                + "echo x >> \""
                + counterFile
                + "\"\n"
                + "n=$(wc -l < \""
                + counterFile
                + "\" | tr -d ' ')\n"
                + "echo \"{\\\"accessToken\\\":\\\"token-$n\\\",\\\"expires_on\\\":"
                + nearExpiryEpoch
                + "}\"\n");

    Properties props = new Properties();
    props.setProperty(AzCliAuthPlugin.PROP_CLI_PATH, fakeAz.toString());

    String t1 = new String(new AzCliAuthPlugin(props).getPassword(AuthenticationRequestType.CLEARTEXT_PASSWORD));
    String t2 = new String(new AzCliAuthPlugin(props).getPassword(AuthenticationRequestType.CLEARTEXT_PASSWORD));
    assertEquals("token-1", t1, "first near-expiry token");
    assertEquals("token-2", t2, "second call refreshes near-expiry token");
    pass("testRefreshWhenNearExpiry");
  }

  private static void testTenantAndResourceArgsPassed() throws Exception {
    AzCliAuthPlugin.clearCache();
    Path tempDir = Files.createTempDirectory("pg-entra-test-args");
    Path argsFile = tempDir.resolve("args.txt");
    long futureEpoch = (System.currentTimeMillis() / 1000L) + 3600;

    Path fakeAz =
        writeFakeAzScript(
            tempDir,
            "#!/bin/sh\n"
                + "printf '%s\\n' \"$@\" > \""
                + argsFile
                + "\"\n"
                + "echo '{\"accessToken\":\"tenant-token\",\"expires_on\":"
                + futureEpoch
                + "}'\n");

    Properties props = new Properties();
    props.setProperty(AzCliAuthPlugin.PROP_CLI_PATH, fakeAz.toString());
    props.setProperty(AzCliAuthPlugin.PROP_TENANT_ID, "my-tenant-uuid");

    String tok =
        new String(
            new AzCliAuthPlugin(props).getPassword(AuthenticationRequestType.CLEARTEXT_PASSWORD));
    assertEquals("tenant-token", tok, "tenant token fetched");

    List<String> capturedArgs = Files.readAllLines(argsFile);
    assertEquals(
        Arrays.asList(
            "account",
            "get-access-token",
            "--resource",
            AzCliAuthPlugin.DEFAULT_RESOURCE,
            "--tenant",
            "my-tenant-uuid",
            "--output",
            "json"),
        capturedArgs,
        "exact CLI args passed");
    pass("testTenantAndResourceArgsPassed");
  }

  private static void testCliFailureProducesClearPSQLException() throws Exception {
    AzCliAuthPlugin.clearCache();
    Path tempDir = Files.createTempDirectory("pg-entra-test-fail");
    Path fakeAz =
        writeFakeAzScript(
            tempDir,
            "#!/bin/sh\n"
                + "echo 'ERROR: Please run az login to setup account.' >&2\n"
                + "exit 1\n");

    Properties props = new Properties();
    props.setProperty(AzCliAuthPlugin.PROP_CLI_PATH, fakeAz.toString());

    try {
      new AzCliAuthPlugin(props).getPassword(AuthenticationRequestType.CLEARTEXT_PASSWORD);
      throw new AssertionError("Expected PSQLException on CLI failure");
    } catch (PSQLException e) {
      assertTrue(
          e.getMessage().contains("az login"),
          "error message should mention az login: " + e.getMessage());
    }
    pass("testCliFailureProducesClearPSQLException");
  }

  private static void testPgjdbcObjectFactoryInstantiation() throws Exception {
    AzCliAuthPlugin.clearCache();
    Path tempDir = Files.createTempDirectory("pg-entra-test-factory");
    long futureEpoch = (System.currentTimeMillis() / 1000L) + 3600;
    Path fakeAz =
        writeFakeAzScript(
            tempDir,
            "#!/bin/sh\n"
                + "echo '{\"accessToken\":\"factory-token\",\"expires_on\":"
                + futureEpoch
                + "}'\n");

    Properties props = new Properties();
    props.setProperty(AzCliAuthPlugin.PROP_CLI_PATH, fakeAz.toString());

    AuthenticationPlugin plugin =
        ObjectFactory.instantiate(
            AuthenticationPlugin.class,
            AzCliAuthPlugin.class.getName(),
            props,
            false,
            null);
    char[] pwd = plugin.getPassword(AuthenticationRequestType.CLEARTEXT_PASSWORD);
    assertEquals("factory-token", new String(pwd), "ObjectFactory instantiated plugin works");
    pass("testPgjdbcObjectFactoryInstantiation");
  }

  private static void testVeryLongJwtTokenDoesNotStackOverflow() throws Exception {
    StringBuilder longJwt = new StringBuilder(20000);
    for (int i = 0; i < 20000; i++) {
      longJwt.append((char) ('a' + (i % 26)));
    }
    long futureEpoch = (System.currentTimeMillis() / 1000L) + 3600;
    String json =
        "{\"accessToken\": \""
            + longJwt
            + "\", \"expires_on\": "
            + futureEpoch
            + ", \"expiresOn\": \"2099-01-02 03:04:05.000000\"}";
    AzCliAuthPlugin.CachedToken tok =
        AzCliAuthPlugin.parseTokenJson(json, System.currentTimeMillis());
    assertEquals(longJwt.toString(), tok.accessToken, "20,000-char JWT parsed without StackOverflowError");
    pass("testVeryLongJwtTokenDoesNotStackOverflow");
  }

  private static Path writeFakeAzScript(Path dir, String content) throws Exception {
    Path script = dir.resolve("az");
    Files.writeString(script, content, StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(
        script,
        EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE,
            PosixFilePermission.OWNER_EXECUTE));
    return script;
  }

  private static void assertEquals(Object expected, Object actual, String msg) {
    if (!expected.equals(actual)) {
      throw new AssertionError(msg + " — expected: <" + expected + "> but was: <" + actual + ">");
    }
  }

  private static void assertTrue(boolean condition, String msg) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + msg);
    }
  }

  private static void pass(String name) {
    passed++;
    System.out.println("PASS: " + name);
  }
}
