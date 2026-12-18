package com.rockmkd.pgentra;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.postgresql.plugin.AuthenticationPlugin;
import org.postgresql.plugin.AuthenticationRequestType;
import org.postgresql.util.PSQLException;
import org.postgresql.util.PSQLState;

/**
 * Zero-dependency PostgreSQL JDBC AuthenticationPlugin that fetches and caches
 * Microsoft Entra ID access tokens via the local Azure CLI (`az login`).
 *
 * <p>Configure on the PostgreSQL JDBC driver or Data Source:
 * <ul>
 *   <li>{@code authenticationPluginClassName=com.rockmkd.pgentra.AzCliAuthPlugin}</li>
 *   <li>{@code sslmode=require} (or {@code verify-full})</li>
 *   <li>Optional: {@code azureTenantId=<tenant-id>}</li>
 *   <li>Optional: {@code azureCliPath=/opt/homebrew/bin/az}</li>
 *   <li>Optional: {@code azureResource=https://ossrdbms-aad.database.windows.net}</li>
 * </ul>
 */
public class AzCliAuthPlugin implements AuthenticationPlugin {

  public static final String PROP_TENANT_ID = "azureTenantId";
  public static final String PROP_CLI_PATH = "azureCliPath";
  public static final String PROP_RESOURCE = "azureResource";

  static final String DEFAULT_RESOURCE = "https://ossrdbms-aad.database.windows.net";
  private static final long REFRESH_BUFFER_MILLIS = TimeUnit.MINUTES.toMillis(5);
  private static final long FALLBACK_TTL_MILLIS = TimeUnit.MINUTES.toMillis(50);
  private static final long CLI_TIMEOUT_SECONDS = 30;

  private static final Pattern EXPIRES_ON_EPOCH_PATTERN =
      Pattern.compile("\"expires_on\"\\s*:\\s*\"?(\\d+)\"?");

  private static final DateTimeFormatter AZ_LOCAL_TIME_FMT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss[.SSSSSS][.SSS]");

  private static final ConcurrentHashMap<CacheKey, CachedToken> TOKEN_CACHE =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<CacheKey, Object> FETCH_LOCKS =
      new ConcurrentHashMap<>();

  private final String tenantId;
  private final String explicitCliPath;
  private final String resource;

  public AzCliAuthPlugin() {
    this(new Properties());
  }

  public AzCliAuthPlugin(Properties info) {
    Properties props = (info != null) ? info : new Properties();
    this.tenantId = trimToNull(props.getProperty(PROP_TENANT_ID));
    this.explicitCliPath = trimToNull(props.getProperty(PROP_CLI_PATH));
    String configuredResource = trimToNull(props.getProperty(PROP_RESOURCE));
    this.resource = (configuredResource != null) ? configuredResource : DEFAULT_RESOURCE;
  }

  @Override
  public char[] getPassword(AuthenticationRequestType type) throws PSQLException {
    String token = getAccessToken();
    // Always return a fresh char[] because pgjdbc wipes the returned array with '\0'.
    return token.toCharArray();
  }

  String getAccessToken() throws PSQLException {
    String cliPath = resolveAzCliPath(explicitCliPath);
    CacheKey key = new CacheKey(cliPath, tenantId, resource);

    long now = System.currentTimeMillis();
    CachedToken cached = TOKEN_CACHE.get(key);
    if (isValid(cached, now)) {
      return cached.accessToken;
    }

    Object lock = FETCH_LOCKS.computeIfAbsent(key, k -> new Object());
    synchronized (lock) {
      now = System.currentTimeMillis();
      cached = TOKEN_CACHE.get(key);
      if (isValid(cached, now)) {
        return cached.accessToken;
      }

      CachedToken fresh = fetchTokenFromAzCli(cliPath, tenantId, resource);
      TOKEN_CACHE.put(key, fresh);
      return fresh.accessToken;
    }
  }

  static void clearCache() {
    TOKEN_CACHE.clear();
    FETCH_LOCKS.clear();
  }

  private static boolean isValid(CachedToken token, long nowMillis) {
    return token != null && (token.expiresAtMillis - REFRESH_BUFFER_MILLIS) > nowMillis;
  }

  static String resolveAzCliPath(String explicitPath) {
    if (explicitPath != null) {
      return explicitPath;
    }

    String sysProp = trimToNull(System.getProperty("pg.entra.az.path"));
    if (sysProp != null) {
      return sysProp;
    }

    String envPath = trimToNull(System.getenv("AZ_CLI_PATH"));
    if (envPath != null) {
      return envPath;
    }

    if (isWindows()) {
      String[] winCandidates = {
        "C:\\Program Files\\Microsoft SDKs\\Azure\\CLI2\\wbin\\az.cmd",
        "C:\\Program Files (x86)\\Microsoft SDKs\\Azure\\CLI2\\wbin\\az.cmd"
      };
      for (String candidate : winCandidates) {
        if (new File(candidate).isFile()) {
          return candidate;
        }
      }
      return "az.cmd";
    }

    // macOS GUI apps (IntelliJ, DbVisualizer, DBeaver) often omit Homebrew directories from PATH.
    String home = System.getProperty("user.home", "");
    String[] unixCandidates = {
      "/opt/homebrew/bin/az",
      "/usr/local/bin/az",
      "/usr/bin/az",
      home + "/.local/bin/az"
    };
    for (String candidate : unixCandidates) {
      File f = new File(candidate);
      if (f.isFile() && f.canExecute()) {
        return candidate;
      }
    }

    return "az";
  }

  private static CachedToken fetchTokenFromAzCli(
      String cliPath, String tenantId, String resource) throws PSQLException {
    List<String> command = new ArrayList<>();
    if (isWindows() && cliPath.toLowerCase(Locale.ROOT).endsWith(".cmd")) {
      command.add("cmd.exe");
      command.add("/c");
      command.add(cliPath);
    } else {
      command.add(cliPath);
    }
    command.add("account");
    command.add("get-access-token");
    command.add("--resource");
    command.add(resource);
    if (tenantId != null) {
      command.add("--tenant");
      command.add(tenantId);
    }
    command.add("--output");
    command.add("json");

    ProcessBuilder pb = new ProcessBuilder(command);
    if (!isWindows()) {
      Map<String, String> env = pb.environment();
      String existingPath = env.getOrDefault("PATH", "");
      String extra = "/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin";
      env.put("PATH", existingPath.isEmpty() ? extra : existingPath + ":" + extra);
    }

    Process process;
    try {
      process = pb.start();
    } catch (IOException e) {
      throw new PSQLException(
          "Failed to launch Azure CLI ('"
              + cliPath
              + "'). Ensure Azure CLI is installed (e.g. `brew install azure-cli`) or set "
              + PROP_CLI_PATH
              + ".",
          PSQLState.CONNECTION_REJECTED,
          e);
    }

    ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
    ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();
    Thread outReader = startDrainThread(process.getInputStream(), stdoutBuf);
    Thread errReader = startDrainThread(process.getErrorStream(), stderrBuf);

    boolean finished;
    try {
      finished = process.waitFor(CLI_TIMEOUT_SECONDS, TimeUnit.SECONDS);
      if (!finished) {
        process.destroyForcibly();
        throw new PSQLException(
            "Timed out waiting for Azure CLI (`az account get-access-token`) after "
                + CLI_TIMEOUT_SECONDS
                + "s.",
            PSQLState.CONNECTION_REJECTED);
      }
      outReader.join(5000);
      errReader.join(5000);
    } catch (InterruptedException e) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
      throw new PSQLException(
          "Interrupted while fetching Azure Entra ID token from Azure CLI.",
          PSQLState.CONNECTION_REJECTED,
          e);
    }

    String stdout = stdoutBuf.toString(StandardCharsets.UTF_8);
    String stderr = stderrBuf.toString(StandardCharsets.UTF_8).trim();
    int exitCode = process.exitValue();
    if (exitCode != 0) {
      String details = stderr.isEmpty() ? stdout.trim() : stderr;
      throw new PSQLException(
          "Azure CLI failed (exit "
              + exitCode
              + "). Run `az login` in your terminal and retry. Details: "
              + details,
          PSQLState.CONNECTION_REJECTED);
    }

    return parseTokenJson(stdout, System.currentTimeMillis());
  }

  static CachedToken parseTokenJson(String json, long nowMillis) throws PSQLException {
    if (json == null || json.isBlank()) {
      throw new PSQLException(
          "Azure CLI returned empty output instead of a token JSON.",
          PSQLState.CONNECTION_REJECTED);
    }

    String accessToken = extractJsonStringField(json, "accessToken");
    if (accessToken == null) {
      throw new PSQLException(
          "Could not find `accessToken` in Azure CLI output.",
          PSQLState.CONNECTION_REJECTED);
    }
    if (accessToken.isEmpty()) {
      throw new PSQLException(
          "Azure CLI returned an empty `accessToken`.",
          PSQLState.CONNECTION_REJECTED);
    }

    long expiresAtMillis = parseExpiryMillis(json, nowMillis);
    return new CachedToken(accessToken, expiresAtMillis);
  }

  static long parseExpiryMillis(String json, long nowMillis) {
    Matcher epochMatcher = EXPIRES_ON_EPOCH_PATTERN.matcher(json);
    if (epochMatcher.find()) {
      try {
        long seconds = Long.parseLong(epochMatcher.group(1));
        if (seconds > 0) {
          return seconds * 1000L;
        }
      } catch (NumberFormatException ignored) {
        // Fall through to expiresOn string parsing.
      }
    }

    String raw = extractJsonStringField(json, "expiresOn");
    if (raw != null) {
      raw = raw.trim();
      try {
        return Instant.parse(raw).toEpochMilli();
      } catch (DateTimeParseException ignored) {
        // Azure CLI `expiresOn` is typically local time: "2026-12-18 23:45:12.000000"
      }
      try {
        LocalDateTime ldt = LocalDateTime.parse(raw, AZ_LOCAL_TIME_FMT);
        return ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
      } catch (DateTimeParseException ignored) {
        // Fall back below.
      }
    }

    return nowMillis + FALLBACK_TTL_MILLIS;
  }

  /**
   * Iterative, constant-stack JSON string field extractor.
   * Avoids Java regex alternation-quantifier StackOverflowError on long JWT tokens.
   */
  static String extractJsonStringField(String json, String fieldName) {
    String needle = "\"" + fieldName + "\"";
    int searchFrom = 0;
    int len = json.length();

    while (searchFrom < len) {
      int keyPos = json.indexOf(needle, searchFrom);
      if (keyPos < 0) {
        return null;
      }
      int i = keyPos + needle.length();
      while (i < len && Character.isWhitespace(json.charAt(i))) {
        i++;
      }
      if (i >= len || json.charAt(i) != ':') {
        searchFrom = keyPos + needle.length();
        continue;
      }
      i++; // skip ':'
      while (i < len && Character.isWhitespace(json.charAt(i))) {
        i++;
      }
      if (i >= len || json.charAt(i) != '"') {
        searchFrom = i;
        continue;
      }
      i++; // skip opening '"'

      StringBuilder sb = new StringBuilder();
      while (i < len) {
        char c = json.charAt(i++);
        if (c == '"') {
          return sb.toString();
        }
        if (c == '\\' && i < len) {
          char next = json.charAt(i++);
          switch (next) {
            case '"':
            case '\\':
            case '/':
              sb.append(next);
              break;
            case 'n':
              sb.append('\n');
              break;
            case 'r':
              sb.append('\r');
              break;
            case 't':
              sb.append('\t');
              break;
            default:
              sb.append(next);
              break;
          }
        } else {
          sb.append(c);
        }
      }
      return null;
    }
    return null;
  }

  private static Thread startDrainThread(InputStream in, ByteArrayOutputStream out) {
    Thread t =
        new Thread(
            () -> {
              byte[] buf = new byte[4096];
              try (InputStream stream = in) {
                int read;
                while ((read = stream.read(buf)) != -1) {
                  out.write(buf, 0, read);
                }
              } catch (IOException ignored) {
                // Process closed or destroyed.
              }
            });
    t.setDaemon(true);
    t.start();
    return t;
  }

  private static boolean isWindows() {
    String os = System.getProperty("os.name", "");
    return os.toLowerCase(Locale.ROOT).contains("win");
  }

  private static String trimToNull(String s) {
    if (s == null) {
      return null;
    }
    String trimmed = s.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  static final class CachedToken {
    final String accessToken;
    final long expiresAtMillis;

    CachedToken(String accessToken, long expiresAtMillis) {
      this.accessToken = accessToken;
      this.expiresAtMillis = expiresAtMillis;
    }
  }

  private static final class CacheKey {
    final String cliPath;
    final String tenantId;
    final String resource;

    CacheKey(String cliPath, String tenantId, String resource) {
      this.cliPath = cliPath;
      this.tenantId = tenantId;
      this.resource = resource;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (!(o instanceof CacheKey)) return false;
      CacheKey that = (CacheKey) o;
      return Objects.equals(cliPath, that.cliPath)
          && Objects.equals(tenantId, that.tenantId)
          && Objects.equals(resource, that.resource);
    }

    @Override
    public int hashCode() {
      return Objects.hash(cliPath, tenantId, resource);
    }
  }
}
