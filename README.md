# pg-entra-jdbc-plugin

Zero-dependency PostgreSQL JDBC `AuthenticationPlugin` JAR that authenticates to **Azure Database for PostgreSQL** using **Microsoft Entra ID** via your local Azure CLI session (`az login`).

- **100% transparent URLs:** keep your real Azure PostgreSQL hostnames and ports directly in IntelliJ IDEA, DataGrip, DbVisualizer, or DBeaver.
- **Zero background processes:** no local proxy or port mappings.
- **Multi-database friendly:** one static in-memory token cache (with single-flight concurrency protection) is shared across all 10+ Azure PostgreSQL connections and auto-refreshes 5 minutes before expiry.
- **Private VNet / Azure VPN compatible:** PostgreSQL JDBC connects directly over verified TLS through your Azure VPN.

---

## Prerequisites

1. Install Azure CLI (if not already installed):
   ```bash
   brew install azure-cli
   ```
2. Sign in with your Microsoft Entra ID account:
   ```bash
   az login
   ```
   Verify token retrieval works:
   ```bash
   az account get-access-token --resource https://ossrdbms-aad.database.windows.net --output json
   ```

---

## Build & Test

```bash
chmod +x build.sh
./build.sh
```

Output JAR: `dist/pg-entra-jdbc-plugin.jar` (~6 KB, Java 11+ bytecode, zero runtime dependencies).

---

## Setup Guide

### 1. JetBrains IntelliJ IDEA / DataGrip (Recommended: Dedicated Driver)

Creating a copy of the PostgreSQL driver keeps your non-Azure/local Postgres connections untouched while making every Azure Postgres connection 1-click:

1. Open **Database** tool window → **Data Sources and Drivers** → **Drivers** tab.
2. Select **PostgreSQL** and click **Duplicate** (rename it to `PostgreSQL (Azure Entra ID)`).
3. Under **Driver Files**, click **`+` → Custom JARs…** and select:
   ```
   /path/to/pg-entra-jdbc-plugin/dist/pg-entra-jdbc-plugin.jar
   ```
   *(Make sure the PostgreSQL JDBC driver version is `42.6.0` or higher.)*
4. Open the **Advanced** tab on that driver and add:
   - `authenticationPluginClassName` = `com.rockmkd.pgentra.AzCliAuthPlugin`
   - `sslmode` = `require` *(or `verify-full`)*
   - *(Optional)* `azureTenantId` = `<your-tenant-id>`
   - *(Optional)* `azureCliPath` = `/opt/homebrew/bin/az` *(auto-detected on macOS, only needed for custom locations)*
5. Click **Apply**.
6. For each of your 10+ Azure databases, add a Data Source using **PostgreSQL (Azure Entra ID)**:
   - **Host:** `<your-server>.postgres.database.azure.com`
   - **Port:** `5432`
   - **Authentication:** `User & Password` with **Password left blank** (or `No auth` if `user` is set in URL/Advanced — in IntelliJ, **User & Password** with empty password and **Save: Never** or **Authentication: User only** passes `user` cleanly without prompting).
   - **User:** your Entra ID username/UPN (e.g. `you@company.com`)
   - **Database:** `<your-db-name>`
   - Click **Test Connection**.

> **Tip for IntelliJ:** If IntelliJ prompts for a password when the Password field is blank, set **Password** to any dummy placeholder (or switch **Authentication** to `No auth` and pass `?user=you@company.com` in the URL) — `pgjdbc` always calls `AzCliAuthPlugin` instead of sending the static password field whenever `authenticationPluginClassName` is set.

---

### 2. DbVisualizer Free

1. Open **Tools → Driver Manager** → select **PostgreSQL** (or duplicate it).
2. Under **Driver artifacts and jar files**, add `dist/pg-entra-jdbc-plugin.jar`.
3. On each connection (or driver template), open **Properties → Driver Properties**:
   - `authenticationPluginClassName` = `com.rockmkd.pgentra.AzCliAuthPlugin`
   - `sslmode` = `require`
4. Enter your real Azure **Server**, **Port (`5432`)**, **Database**, and Entra ID **Database Userid**, leave password empty, and click **Connect**.

---

### 3. DBeaver Community

1. Open **Database → Driver Manager → PostgreSQL → Edit** (or **Copy** to make an Azure Entra ID driver).
2. Under **Libraries**, click **Add File** and select `dist/pg-entra-jdbc-plugin.jar`.
3. Under **Driver properties**, add:
   - `authenticationPluginClassName` = `com.rockmkd.pgentra.AzCliAuthPlugin`
   - `sslmode` = `require`
4. Create connections with your real Azure host/port/database and Entra ID username.

---

## Optional Connection Properties

| Property | Default | Description |
| :--- | :--- | :--- |
| `authenticationPluginClassName` | *(required)* | `com.rockmkd.pgentra.AzCliAuthPlugin` |
| `sslmode` | `require` | Required by Azure Database for PostgreSQL |
| `azureTenantId` | *(none)* | Passed as `--tenant <id>` to `az account get-access-token` |
| `azureCliPath` | Auto-detected | Explicit path to `az` (checks `/opt/homebrew/bin/az`, `/usr/local/bin/az`, `/usr/bin/az`, `$HOME/.local/bin/az`, `PATH`) |
| `azureResource` | `https://ossrdbms-aad.database.windows.net` | OAuth2 resource URI for Azure Database for PostgreSQL |
