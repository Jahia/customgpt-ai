# AGENTS.md — Architectural guide for AI coding agents

This document captures the contracts, patterns, and pitfalls needed to generate correct code for this codebase. Read it before writing any Java, GraphQL, or React code.

---

## Project overview

`customgpt-ai` is an OSGi/Jahia module (Java 11, OSGi Declarative Services). It:
1. Integrates with the CustomGPT.ai REST API (`https://app.customgpt.ai/api/v1/`) via OkHttp3.
2. Exposes a GraphQL API through `graphql-dxm-provider` (annotation-driven, not SDL).
3. Provides a React 18 admin settings panel registered as a Jahia `systemComponent`.

---

## Technology stack

| Layer | Technology |
|---|---|
| Build | Maven 3 + `frontend-maven-plugin` (Node, Yarn 4 through `.yarnrc.yml` `yarnPath`, Vite + `@jahia/vite-federation-plugin`) |
| Backend | Java 11, OSGi DS (`@Component`, `@Reference`), Jahia 8.2+ |
| HTTP client | OkHttp3 4.12 (`customGptClient` with Bearer `Authenticator` + `RateLimitInterceptor`) |
| GraphQL | `graphql-dxm-provider` 3.4 — annotation-driven (`@GraphQLField`, `@GraphQLName`, etc.) |
| Frontend | React 18, i18next, CSS Modules (SCSS), Apollo Client |
| Testing | Cypress + TypeScript |

---

## Key source locations

```
src/main/java/org/jahia/community/modules/customgpt/
  service/Service.java                        # Central service: CustomGPT API calls, indexing
  settings/Config.java                        # OSGi ManagedService — reads .cfg properties
  graphql/extensions/
    GqlAdminQuery.java                        # @GraphQLField entry under admin.customGpt
    GqlCustomGptAdminMutation.java            # @GraphQLField entry under admin.customGpt (mutations)
    models/GqlCustomGptAdminMutationResult.java  # Mutation implementations
    models/GqlSettings.java                   # Settings DTO returned by getSettings query
    query/AdminQueries.java                   # Query implementations

src/javascript/CustomGptSettings/
  CustomGptSettings.jsx                       # Main React component
  CustomGptSettings.gql.js                   # GQL queries/mutations (Apollo gql tag)
  CustomGptSettings.module.scss               # CSS Modules SCSS

src/main/resources/
  javascript/locales/{en,fr,de}.json          # i18next locale files (nested JSON)
  javascript/apps/                            # Vite output (DO NOT edit manually)
  resources/customgpt-ai_{en,fr,de}.properties  # Jahia server-side i18n (NOT used by React)
  META-INF/configurations/org.jahia.community.modules.customgpt.cfg  # Default OSGi config
```

---

## OSGi / service patterns

### Config (`Config.java`)

- PID: `org.jahia.community.modules.customgpt`
- Implements `ManagedService`; `updated(Dictionary)` is called on every config change
- Properties use full-path keys: `org.jahia.community.modules.customgpt.projectId`, etc.
- Inject via `@Reference` in `Service.java`

### Service (`Service.java`)

- `@Component(service = Service.class, immediate = true)`
- Holds and manages the OkHttp3 client (`customGptClient`) with Bearer token `Authenticator` and `RateLimitInterceptor`
- `RateLimitInterceptor` is constructed with `config.getRateLimitRequestsPerSecond()` at `init()` time and is **not rebuilt** on subsequent config updates — changing the rate requires a module restart
- Has a shared `ExecutorService` (`indexingExecutor`); purge creates a dedicated `batchExecutor` (capped to `min(batchSize, requestsPerSecond)` threads) and shuts it down in `finally`
- `shutdownAndAwaitTermination(executor)` helper must be used for all executor shutdowns
- `resetScheduleJobASAP()` writes `scheduleJobASAP=false` back via `ConfigurationAdmin` — this will re-fire `Config.updated()` but with `false`, so it is safe (no infinite loop)

### Writing OSGi config programmatically

```java
// Always use ConfigurationAdmin, never write to files directly
@Reference
private ConfigurationAdmin configurationAdmin;

Configuration cfg = configurationAdmin.getConfiguration("org.jahia.community.modules.customgpt", null);
Dictionary<String, Object> props = cfg.getProperties();
props.put("org.jahia.community.modules.customgpt.scheduleJobASAP", "false");
cfg.update(props);
```

---

## GraphQL patterns

### Package structure

All GraphQL types must be in `graphql/extensions/` or sub-packages listed in `DXGraphQLProvider.java`'s `getQueries()` / `getMutations()` return lists.

### Annotations

Use `graphql-java-annotations` annotations:
- `@GraphQLField`, `@GraphQLName("camelCase")`, `@GraphQLDescription("...")`
- `@GraphQLNonNull` for mandatory fields
- Permission check: `GqlJahiaAdminMutation.requireAdminPermission(environment)` before any mutation side effect

### Admin permission check pattern

```java
if (!GqlJahiaAdminMutation.requireAdminPermission(environment)) {
    throw new GqlJahiaAdminMutationException("Insufficient permission");
}
```

### Accessing `Service` from a GQL model class

`BundleUtils` is the correct way (these classes are not OSGi components):
```java
Service customGptService = BundleUtils.getOsgiService(Service.class, null);
```

### Return types

- Boolean mutations: return `Boolean` (boxed)
- Count mutations (e.g., `purgeAllPages`): return `Integer` (boxed); throw checked exceptions wrapped in `RuntimeException` for GraphQL error propagation

---

## CustomGPT API patterns

All calls go through the `customGptClient` OkHttp3 instance (has Bearer auth header injected automatically).

### Base URL normalization

```java
String baseUrl = customGptConfig.getApiBaseUrl();
if (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
```

### Pagination (`data.pages.data` / `next_page_url`)

The CustomGPT API response shape for page lists:
```
data.pages.data[]         — array of page objects, each with an .id (long)
data.pages.next_page_url  — next page URL string, or null/JSONObject.NULL
```

Parse with `optJSONObject` / `optJSONArray` so missing fields return `null` rather than throwing.

### Purge: streaming-batch pattern (do NOT follow `next_page_url`)

The purge loop **always re-fetches from the first page URL** after each deletion round. Following `next_page_url` would silently skip items because CustomGPT uses offset-based pagination — after deleting page 1's items, page 2 shifts into page 1, so the cursor lands on what was previously page 3.

```java
final String firstPageUrl = baseUrl + "/projects/" + projectId + "/pages";
while (true) {
    List<Long> ids = fetchOnePage(firstPageUrl);   // GET first page, parse data.pages.data[]
    if (ids.isEmpty()) break;
    deleteAllPages(ids, baseUrl, projectId, batchSize);  // concurrent DELETE per id
}
```

### Batch concurrent deletion

Thread pool size is capped to `min(batchSize, requestsPerSecond)` so the number of concurrent threads never exceeds the token-bucket supply:

```java
int threadCount = Math.min(batchSize, config.getRateLimitRequestsPerSecond());
ExecutorService batchExecutor = Executors.newFixedThreadPool(threadCount);
try {
    for (int i = 0; i < total; i += batchSize) {
        List<Long> batch = pageIds.subList(i, Math.min(i + batchSize, total));
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (Long pageId : batch) {
            futures.add(CompletableFuture.runAsync(() -> {
                // DELETE /projects/{projectId}/pages/{pageId}
            }, batchExecutor));
        }
        CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
    }
} finally {
    shutdownAndAwaitTermination(batchExecutor);
}
```

Use `AtomicInteger` for counters shared across `CompletableFuture` lambdas.

---

## Frontend patterns

### i18n — two separate systems

| System | Location | Used by |
|---|---|---|
| i18next (React) | `src/main/resources/javascript/locales/{en,fr,de}.json` | React UI (`useTranslation`) |
| Jahia i18n | `src/main/resources/resources/customgpt-ai_{en,fr,de}.properties` | Jahia server-side rendering |

**Never add React UI keys to `.properties` files.** Always add them to the nested JSON locale files.

JSON locale structure (nested under `"label"`):
```json
{
  "label": {
    "existingKey": "...",
    "newKey": "New label"
  }
}
```

### CSS Modules

SCSS file is `CustomGptSettings.module.scss`. All classes are accessed via `styles.cgpt_*`. The container must have:
```scss
.cgpt_container {
    height: 100%;
    overflow-y: auto;
    box-sizing: border-box;
}
```
to allow vertical scrolling in the admin panel.

### GQL hooks

Queries and mutations are defined in `CustomGptSettings.gql.js` using the `gql` tag and imported into the component. Apollo `useMutation` / `useQuery` hooks are used with `onCompleted` and `onError` callbacks.

### Admin registration

The admin UI entry is registered via `src/javascript/init.js` using `registry.add('adminRoute', ...)`. The route path is `customgptAiSettings`.

---

## Build

```bash
mvn install                         # full build including JS
mvn install -DskipTests             # skip tests
```

The `frontend-maven-plugin` (v1.15.0) runs three executions at `generate-resources`:
1. `install-node-and-yarn` — downloads Node v22.6.0 and Yarn v1.22.21 into `node/`
2. `yarn install` — installs JS dependencies
3. `yarn build` — runs Vite, outputs to `src/main/resources/javascript/apps/`

The following generated artefacts are gitignored — **never commit them**:
- `node/` — Node.js runtime downloaded at build time
- `src/main/resources/javascript/apps/*.js` and `*.js.map`, `assets/`, `.vite/` and `mf-*.json` — Vite bundle outputs
- `src/main/resources/javascript/apps/bom/` and `.well-known/` — SBOM outputs
- `tests/artifacts/*.jar` — test artifact JARs

---

## Testing

Cypress tests are in `tests/cypress/e2e/`. They require environment variables in `tests/.env`:
- `CUSTOMGPT_PROJECT_ID`, `CUSTOMGPT_TOKEN` — CustomGPT credentials (tests skip if absent)
- `JAHIA_SITE_KEY`, `SUPER_USER_PASSWORD` — Jahia credentials
- `CUSTOMGPT_API_BASE_URL` — CustomGPT API base URL

Tests use `cy.apollo(...)` for GraphQL calls. GraphQL fixture files are in `tests/cypress/fixtures/graphql/`.

---

## Common pitfalls

1. **Never edit `src/main/resources/javascript/apps/` directly** — it is Vite output.
2. **`.properties` files are NOT i18next** — React UI translations belong in JSON locale files only.
3. **`GqlSettings` uses a Builder** — construct it with `GqlSettings.builder().<setters>.build()`. All 17 fields have a corresponding fluent setter. The GraphQL schema is unaffected (schema reflects getters, not the constructor).
4. **OkHttp response bodies must be closed** — always use try-with-resources or explicit `close()` on `Response`.
5. **`scheduleJobASAP` self-reset** — resetting via ConfigurationAdmin re-fires `Config.updated()` with `scheduleJobASAP=false`, which is safe because the event listener checks the value before re-indexing.
6. **Base URL trailing slash** — always strip before appending path segments to avoid double slashes.
7. **`rateLimit.requestsPerSecond` requires restart** — `RateLimitInterceptor` is instantiated once during `init()` with the config value at that moment. Updating the OSGi config at runtime does not rebuild the interceptor; a module restart is required for the new rate to take effect.
8. **Never follow `next_page_url` in the purge loop** — CustomGPT pagination is offset-based. Always re-query the first-page URL after each deletion round; see the "Purge: streaming-batch pattern" section above.

---

## Security invariants (do not regress)

These were hardened in SECURITY-746. `SecurityUtils` (pure, unit-tested) is the single source of truth.

1. **Secrets are write-only.** `token` and `jahiaApiToken` must **never** be returned to the client. `AdminQueries.getSettings` returns `SecurityUtils.maskSecretForDisplay(...)` (the `********` placeholder when set, `""` when not). `saveSettings` persists a secret only via `putSecretIfChanged`, which skips a blank value or the placeholder echoed back unchanged — so the existing stored secret is preserved. Do **not** switch these back to `putIfNotNull` or surface the raw getter in the GraphQL schema.
2. **`apiBaseUrl` must be https.** It travels with the Bearer token on every API call. `saveSettings` rejects any non-`https://` value via `SecurityUtils.isHttpsUrl`. Validate with `java.net.URI` (never `URL`) so the check itself cannot trigger DNS/SSRF.
3. **Basic auth only over HTTPS.** `CustomGptIndexerNodeHandler.getJahiaPageContent` attaches the Jahia password only when the rendering URL (derived from the site's `sitemapIndexURL` property, which may be `http://`) is HTTPS; otherwise it logs and skips.
4. **`customGptClient` does not follow redirects** (`followRedirects(false)` / `followSslRedirects(false)`) so the Authorization header is never forwarded to a redirect target. The `jahiaClient` may still redirect (page rendering), which is why its Basic auth is HTTPS-gated per point 3.
5. **Secrets at rest** live in the OSGi `.cfg` in cleartext (inherent to ConfigurationAdmin) — keep `digital-factory-data/karaf/etc/*.cfg` filesystem-protected; this is a deployment, not a code, control.
