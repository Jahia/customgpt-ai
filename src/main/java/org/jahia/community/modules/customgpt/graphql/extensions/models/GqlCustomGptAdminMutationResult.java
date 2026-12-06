package org.jahia.community.modules.customgpt.graphql.extensions.models;

import graphql.annotations.annotationTypes.*;
import java.util.*;
import java.util.function.Supplier;
import javax.jcr.AccessDeniedException;
import javax.jcr.RepositoryException;
import org.jahia.community.modules.customgpt.CustomGptConstants;
import org.jahia.community.modules.customgpt.indexer.NodeReindexAsyncJob;
import org.jahia.community.modules.customgpt.service.Service;
import org.jahia.community.modules.customgpt.service.models.Site;
import org.jahia.community.modules.customgpt.util.SecurityUtils;
import org.jahia.modules.graphql.provider.dxm.DataFetchingException;
import org.jahia.osgi.BundleUtils;
import org.jahia.services.content.JCRNodeWrapper;
import org.jahia.services.content.JCRSessionFactory;
import org.jahia.services.content.JCRTemplate;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import org.quartz.JobDataMap;
import org.quartz.JobDetail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * GraphQL mutation resolver for the {@code admin.customGpt} namespace.
 * Contains mutations for site management, indexation triggering, settings persistence,
 * and the danger-zone purge operation. All mutations enforce the {@code customGptAdmin} permission
 * on the root path, matching the field-level {@code @GraphQLRequiresPermission("customGptAdmin")}
 * annotation so the fine-grained admin role works end-to-end. Per-site operations additionally
 * enforce the site-scoped {@code site-admin} permission.
 */
@GraphQLName("CustomGptAdminMutations")
@GraphQLDescription("Generic object with admin mutation results")
public class GqlCustomGptAdminMutationResult {

    private static final Logger LOGGER = LoggerFactory.getLogger(GqlCustomGptAdminMutationResult.class);
    private static final String CUSTOM_GPT_ADMIN = "customGptAdmin";
    private static final String CONFIG_PID = "org.jahia.community.modules.customgpt";
    private static final String PROP_API_BASE_URL = "org.jahia.community.modules.customgpt.apiBaseUrl";
    // Generic client-facing message; the underlying exception detail is logged server-side, never returned.
    private static final String ERR_OPERATION_FAILED = "The CustomGPT operation could not be completed";
    // Site keys are admin-supplied JCR node names; restrict to word chars and hyphen to avoid path traversal/injection.
    private static final java.util.regex.Pattern SITE_KEY_PATTERN = java.util.regex.Pattern.compile("^[\\w-]+$");

    /**
     * Returns the acting user's name, sanitised for log output (CR/LF stripped). Used to attribute privileged
     * admin mutations (purge, saveSettings, addSite, startIndex) in the server audit log.
     */
    private static String currentUserForAudit() {
        try {
            final org.jahia.services.usermanager.JahiaUser user = JCRSessionFactory.getInstance().getCurrentUser();
            return SecurityUtils.sanitizeForLog(user != null ? user.getUsername() : "<unknown>");
        } catch (RuntimeException e) {
            return "<unknown>";
        }
    }

    @GraphQLName("Status")
    @GraphQLDescription("Status of the site added successfully to customGPT or already added")
    public enum Status {
        @GraphQLDescription("Successful operation")
        SUCCESSFUL("Successful"),
        @GraphQLDescription("Operation did not change anything as data was already same.")
        EXISTALREADY("Exist already"),
        @GraphQLDescription("Operation did not change anything as data was already same.")
        REMOVEDALREADY("Removed already or never existed.");

        private final String value;

        Status(String value) {
            this.value = value;
        }

        public String getValue() {
            return value;
        }
    }

    public static class DefaultForce implements Supplier<Object> {

        @Override
        public Object get() {
            return false;
        }
    }

    @GraphQLField
    @GraphQLName("startIndex")
    @GraphQLDescription("Given a list of sites, trigger bulk indexing. If no sites are provided, triggers a full reindex.")
    public GqlIndexMutationResult startIndex(
            @GraphQLName("siteKeys") @GraphQLDescription("List of siteKeys to index") List<String> siteKeys,
            @GraphQLName("force")
            @GraphQLDescription("Force start indexation for when job has already been started")
            @GraphQLDefaultValue(DefaultForce.class) boolean force
    ) throws RepositoryException {
        try {
            checkAdminPermission(CustomGptConstants.PATH_DELIMITER, CUSTOM_GPT_ADMIN);
        } catch (RepositoryException e) {
            LOGGER.warn("Permission check failed for startIndex", e);
            throw new DataFetchingException(ERR_OPERATION_FAILED);
        }
        if (LOGGER.isInfoEnabled()) {
            LOGGER.info("[audit] startIndex requested by user {} for siteKeys {}", currentUserForAudit(),
                    SecurityUtils.sanitizeForLog(String.valueOf(siteKeys)));
        }
        final Service customGptService = BundleUtils.getOsgiService(Service.class, null);
        if (customGptService == null) {
            throw new DataFetchingException(new IllegalStateException("CustomGPT service is not available"));
        }
        if (siteKeys != null) {
            final Collection<Site> sites = customGptService.getIndexedSites().values();
            for (String siteKey : siteKeys) {
                if (sites.stream().noneMatch(site -> siteKey.equals(site.getSiteKey()))) {
                    throw new DataFetchingException(new RepositoryException("Site [" + siteKey + "] is not indexable. You need to add it "
                            + "in the customGPT manager to make it indexable"));
                }
            }
        }
        final List<JobDetail> jobDetailList = getJobDetailList(siteKeys, customGptService, force);

        return new GqlIndexMutationResult(transformJobDetailsToIndexingJobs(jobDetailList));
    }

    @GraphQLField
    @GraphQLName("startNodeIndex")
    @GraphQLDescription("Given a list of nodes, trigger bulk indexing of those nodes and its descendants.")
    public GqlIndexMutationResult startNodeIndex(
            @GraphQLName("nodePaths")
            @GraphQLDescription("List of node paths to index") List<String> nodePaths,
            @GraphQLName("inclDescendants")
            @GraphQLDescription("Re-index descendants (Optional; default=false)") Boolean inclDescendants
    ) throws RepositoryException {
        try {
            checkAdminPermission(CustomGptConstants.PATH_DELIMITER, CUSTOM_GPT_ADMIN);
        } catch (RepositoryException e) {
            LOGGER.warn("Permission check failed for startNodeIndex", e);
            throw new DataFetchingException(ERR_OPERATION_FAILED);
        }
        if (LOGGER.isInfoEnabled()) {
            LOGGER.info("[audit] startNodeIndex requested by user {} for nodePaths {}", currentUserForAudit(),
                    SecurityUtils.sanitizeForLog(String.valueOf(nodePaths)));
        }
        final GqlIndexingJob job = NodeReindexAsyncJob.triggerJob(nodePaths, inclDescendants != null && inclDescendants);
        return new GqlIndexMutationResult(Collections.singletonList(job));
    }

    private List<JobDetail> getJobDetailList(List<String> siteKeys,
            Service customGptService, boolean force) {
        final List<JobDetail> jobDetailList = new ArrayList<>();
        // No site keys supplied: trigger a full re-index of every indexable site (documented behaviour),
        // rather than dereferencing a null list.
        if (siteKeys == null) {
            try {
                checkSiteAdminOnIndexedSites(customGptService);
            } catch (RepositoryException e) {
                throw new DataFetchingException(e);
            }
            customGptService.reIndexUsingJob();
            return jobDetailList;
        }
        try {
            for (String siteKey : siteKeys) {
                checkAdminPermission(CustomGptConstants.PATH_SITES + siteKey, CustomGptConstants.PERM_SITE_ADMIN);
                jobDetailList.add(customGptService.reIndexUsingJob(siteKey, force));
            }
        } catch (RepositoryException e) {
            throw new DataFetchingException(e);
        }
        return jobDetailList;
    }

    private void checkAdminPermission(String path, String permission) throws RepositoryException {
        if (!JCRSessionFactory.getInstance().getCurrentUserSession().getNode(path).hasPermission(permission)) {
            throw new AccessDeniedException(permission);
        }
    }

    /** Operations that act on every indexed site require {@code site-admin} on each of them. */
    private void checkSiteAdminOnIndexedSites(Service customGptService) throws RepositoryException {
        for (String siteKey : customGptService.getIndexedSites().keySet()) {
            checkAdminPermission(CustomGptConstants.PATH_SITES + siteKey, CustomGptConstants.PERM_SITE_ADMIN);
        }
    }

    /**
     * Whether saving {@code submitted} changes the effective API base URL. A blank value stands for the default,
     * as it does when the configuration is read.
     */
    static boolean changesApiBaseUrl(java.util.Dictionary<String, Object> props, String submitted) {
        if (submitted == null) {
            return false;
        }
        final Object stored = props == null ? null : props.get(PROP_API_BASE_URL);
        return !effectiveApiBaseUrl(stored == null ? null : stored.toString()).equals(effectiveApiBaseUrl(submitted));
    }

    private static String effectiveApiBaseUrl(String value) {
        return value == null || value.trim().isEmpty()
                ? CustomGptConstants.DEFAULT_CUSTOM_GPT_API_BASE_URL
                : value.trim();
    }

    @GraphQLField
    @GraphQLName("addSite")
    @GraphQLDescription("Add site to the list of indexed sites")
    public String addSite(@GraphQLName(CustomGptConstants.PROP_SITE_KEY) @GraphQLNonNull @GraphQLDescription("Site key") String siteKey) {
        // Validate the admin-supplied site key before building a JCR path to prevent path traversal / injection.
        if (siteKey == null || !SITE_KEY_PATTERN.matcher(siteKey).matches()) {
            throw new DataFetchingException(new IllegalArgumentException("Invalid site key; expected ^[\\w-]+$"));
        }
        if (LOGGER.isInfoEnabled()) {
            LOGGER.info("[audit] addSite requested by user {} for siteKey {}", currentUserForAudit(),
                    SecurityUtils.sanitizeForLog(siteKey));
        }
        try {
            checkAdminPermission(CustomGptConstants.PATH_DELIMITER, CUSTOM_GPT_ADMIN);
            return JCRTemplate.getInstance().doExecuteWithSystemSession(session -> {
                final String path = CustomGptConstants.PATH_SITES + siteKey;
                checkAdminPermission(path, CustomGptConstants.PERM_SITE_ADMIN);
                final JCRNodeWrapper site = session.getNode(path);
                if (!site.isNodeType(CustomGptConstants.MIX_INDEXABLE_SITE)) {
                    site.addMixin(CustomGptConstants.MIX_INDEXABLE_SITE);
                    session.save();
                    return Status.SUCCESSFUL.getValue();
                }
                return Status.EXISTALREADY.getValue();
            });
        } catch (RepositoryException e) {
            LOGGER.warn("addSite failed for siteKey {}", SecurityUtils.sanitizeForLog(siteKey), e);
            throw new DataFetchingException(ERR_OPERATION_FAILED);
        }
    }

    @GraphQLField
    @GraphQLName("sweepOrphanedPages")
    @GraphQLDescription("Report pages in the CustomGPT project that no Jahia content claims; deletes only the ids passed in pageIds, since an orphan may be the only copy of its content")
    public Integer sweepOrphanedPages(@GraphQLName("dryRun") @GraphQLNonNull @GraphQLDescription("When true, only report the orphaned pages") Boolean dryRun,
            @GraphQLName("pageIds") @GraphQLDescription("The orphan ids to delete; required when dryRun is false") java.util.List<String> pageIds,
            @GraphQLName(CustomGptConstants.PROP_SITE_KEY) @GraphQLDescription("Used only to render the probable-node hint in the report; the sweep itself is project-wide") String siteKey) {
        try {
            checkAdminPermission(CustomGptConstants.PATH_DELIMITER, CUSTOM_GPT_ADMIN);
        } catch (RepositoryException e) {
            LOGGER.warn("Permission check failed for sweepOrphanedPages", e);
            throw new DataFetchingException(ERR_OPERATION_FAILED);
        }
        if (LOGGER.isWarnEnabled()) {
            LOGGER.warn("[audit] sweepOrphanedPages (dryRun={}, {} id(s)) requested by user {}", dryRun,
                    pageIds == null ? 0 : pageIds.size(), currentUserForAudit());
        }
        final Service customGptService = BundleUtils.getOsgiService(Service.class, null);
        if (customGptService == null) {
            throw new DataFetchingException(new IllegalStateException("CustomGPT service is not available"));
        }
        try {
            if (siteKey != null && !SITE_KEY_PATTERN.matcher(siteKey).matches()) {
                throw new DataFetchingException(new IllegalArgumentException("Invalid site key; expected ^[\\w-]+$"));
            }
            return customGptService.sweepOrphanedPages(pageIds, siteKey, Boolean.TRUE.equals(dryRun));
        } catch (java.io.IOException | RepositoryException e) {
            LOGGER.error("sweepOrphanedPages failed", e);
            throw new DataFetchingException(ERR_OPERATION_FAILED);
        }
    }

    @GraphQLField
    @GraphQLName("repairPageUrls")
    @GraphQLDescription("Re-write the URL metadata of indexed pages whose stored URL is missing or stale; reports only when dryRun is true")
    public Integer repairPageUrls(@GraphQLName(CustomGptConstants.PROP_SITE_KEY) @GraphQLNonNull @GraphQLDescription("Site key") String siteKey,
            @GraphQLName("dryRun") @GraphQLNonNull @GraphQLDescription("When true, only report the planned rewrites") Boolean dryRun,
            @GraphQLName("pageIds") @GraphQLDescription("Restrict the run to these CustomGPT page ids; required for large sites, which cannot be examined inside one request") java.util.List<String> pageIds) {
        // Validate the admin-supplied site key before building a JCR path to prevent path traversal / injection.
        if (siteKey == null || !SITE_KEY_PATTERN.matcher(siteKey).matches()) {
            throw new DataFetchingException(new IllegalArgumentException("Invalid site key; expected ^[\\w-]+$"));
        }
        if (LOGGER.isInfoEnabled()) {
            LOGGER.info("[audit] repairPageUrls (dryRun={}) requested by user {} for siteKey {}", dryRun,
                    currentUserForAudit(), SecurityUtils.sanitizeForLog(siteKey));
        }
        try {
            checkAdminPermission(CustomGptConstants.PATH_DELIMITER, CUSTOM_GPT_ADMIN);
            checkAdminPermission(CustomGptConstants.PATH_SITES + siteKey, CustomGptConstants.PERM_SITE_ADMIN);
        } catch (RepositoryException e) {
            LOGGER.warn("Permission check failed for repairPageUrls on siteKey {}",
                    SecurityUtils.sanitizeForLog(siteKey), e);
            throw new DataFetchingException(ERR_OPERATION_FAILED);
        }
        final Service customGptService = BundleUtils.getOsgiService(Service.class, null);
        if (customGptService == null) {
            throw new DataFetchingException(new IllegalStateException("CustomGPT service is not available"));
        }
        try {
            return customGptService.repairMissingPageUrls(siteKey, pageIds, Boolean.TRUE.equals(dryRun));
        } catch (java.io.IOException | RepositoryException e) {
            LOGGER.error("repairPageUrls failed for siteKey {}", SecurityUtils.sanitizeForLog(siteKey), e);
            throw new DataFetchingException(ERR_OPERATION_FAILED);
        }
    }

    @SuppressWarnings("java:S107")
    @GraphQLField
    @GraphQLName("saveSettings")
    @GraphQLDescription("Saves the CustomGPT configuration settings")
    public Boolean saveSettings(
            @GraphQLName("contentIndexedMainResourceTypes") @GraphQLDescription("Comma-separated list of main resource node types to index") String contentIndexedMainResourceTypes,
            @GraphQLName("contentIndexedSubNodeTypes") @GraphQLDescription("Comma-separated list of sub-node types to index") String contentIndexedSubNodeTypes,
            @GraphQLName("contentIndexedFileExtensions") @GraphQLDescription("Comma-separated list of file extensions to index") String contentIndexedFileExtensions,
            @GraphQLName("operationsBatchSize") @GraphQLDescription("Batch size for bulk operations") Integer operationsBatchSize,
            @GraphQLName("projectId") @GraphQLDescription("CustomGPT project ID") String projectId,
            @GraphQLName("token") @GraphQLDescription("CustomGPT API token") String token,
            @GraphQLName("jahiaApiToken") @GraphQLDescription("Personal API token used to render pages through GraphQL") String jahiaApiToken,
            @GraphQLName("jahiaGraphqlEndpoint") @GraphQLDescription("Jahia GraphQL endpoint the module renders through") String jahiaGraphqlEndpoint,
            @GraphQLName("dryRun") @GraphQLDescription("Dry run mode") Boolean dryRun,
            @GraphQLName("scheduleJobASAP") @GraphQLDescription("Schedule indexing jobs immediately") Boolean scheduleJobASAP,
            @GraphQLName("apiBaseUrl") @GraphQLDescription("CustomGPT API base URL") String apiBaseUrl,
            @GraphQLName("rateLimitRequestsPerSecond") @GraphQLDescription("Maximum API requests per second (token-bucket rate limit)") Integer rateLimitRequestsPerSecond,
            @GraphQLName("userAgent") @GraphQLDescription("User-Agent sent when fetching a page's rendered HTML; empty uses the HTTP client default") String userAgent,
            @GraphQLName("serverName") @GraphQLDescription("Server name all sites are indexed under; empty means each site's own sitemapIndexURL") String serverName,
            @GraphQLName("siteServerNames") @GraphQLDescription("Per-site server names, one 'siteKey=serverName' per line; wins over serverName") String siteServerNames) {
        try {
            checkAdminPermission(CustomGptConstants.PATH_DELIMITER, CUSTOM_GPT_ADMIN);
        } catch (RepositoryException e) {
            LOGGER.warn("Permission check failed for saveSettings", e);
            throw new DataFetchingException(ERR_OPERATION_FAILED);
        }
        if (LOGGER.isInfoEnabled()) {
            LOGGER.info("[audit] saveSettings requested by user {}", currentUserForAudit());
        }
        // The base URL travels with the Bearer token on every API call; reject anything that is not https to
        // prevent the token from being exfiltrated over cleartext or to a non-HTTP scheme.
        if (apiBaseUrl != null && !apiBaseUrl.isEmpty() && !SecurityUtils.isHttpsUrl(apiBaseUrl)) {
            throw new DataFetchingException(new IllegalArgumentException("apiBaseUrl must be a valid https:// URL"));
        }
        try {
            final ConfigurationAdmin configAdmin = BundleUtils.getOsgiService(ConfigurationAdmin.class, null);
            if (configAdmin == null) {
                return Boolean.FALSE;
            }
            final Configuration config = configAdmin.getConfiguration(CONFIG_PID, null);
            java.util.Dictionary<String, Object> props = config.getProperties();
            if (props == null) {
                props = new java.util.Hashtable<>();
            }
            if (Boolean.TRUE.equals(scheduleJobASAP) || changesApiBaseUrl(props, apiBaseUrl)) {
                checkSiteAdminOnIndexedSites(requireService());
            }
            putIfNotNull(props, "org.jahia.community.modules.customgpt.content.indexedMainResourceTypes", contentIndexedMainResourceTypes);
            putIfNotNull(props, "org.jahia.community.modules.customgpt.content.indexedSubNodeTypes", contentIndexedSubNodeTypes);
            putIfNotNull(props, "org.jahia.community.modules.customgpt.content.indexedFileExtensions", contentIndexedFileExtensions);
            if (operationsBatchSize != null) {
                props.put("org.jahia.community.modules.customgpt.operations.batch.size", operationsBatchSize);
            }
            putIfNotNull(props, "org.jahia.community.modules.customgpt.projectId", projectId);
            // Secrets: persist only when the admin actually supplied a new value. A blank or the masking
            // placeholder echoed back from the settings query leaves the stored secret untouched.
            putSecretIfChanged(props, "org.jahia.community.modules.customgpt.token", token);
            // The token is write-only, like the CustomGPT one: the settings query returns a placeholder,
            // and echoing that placeback back must leave the stored value untouched.
            putSecretIfChanged(props, "org.jahia.community.modules.customgpt.jahia.apiToken", jahiaApiToken);
            putIfNotNull(props, "org.jahia.community.modules.customgpt.jahia.graphqlEndpoint", jahiaGraphqlEndpoint);
            if (dryRun != null) {
                props.put("org.jahia.community.modules.customgpt.dryRun", dryRun);
            }
            if (scheduleJobASAP != null) {
                props.put("org.jahia.community.modules.customgpt.scheduleJobASAP", scheduleJobASAP);
            }
            putIfNotNull(props, "org.jahia.community.modules.customgpt.apiBaseUrl", apiBaseUrl);
            if (rateLimitRequestsPerSecond != null) {
                props.put("org.jahia.community.modules.customgpt.rateLimit.requestsPerSecond", rateLimitRequestsPerSecond);
            }
            putIfNotNull(props, "org.jahia.community.modules.customgpt.userAgent", userAgent);
            putIfNotNull(props, "org.jahia.community.modules.customgpt.serverName", serverName);
            applySiteServerNames(props, siteServerNames);
            config.update(props);
            return Boolean.TRUE;
        } catch (RepositoryException e) {
            LOGGER.warn("Permission check failed for saveSettings", e);
            throw new DataFetchingException(ERR_OPERATION_FAILED);
        } catch (java.io.IOException e) {
            LOGGER.error("Failed to save CustomGPT settings", e);
            return Boolean.FALSE;
        }
    }

    private static Service requireService() {
        final Service customGptService = BundleUtils.getOsgiService(Service.class, null);
        if (customGptService == null) {
            throw new DataFetchingException(new IllegalStateException("CustomGPT service is not available"));
        }
        return customGptService;
    }

    @GraphQLField
    @GraphQLName("purgeAllPages")
    @GraphQLDescription("Delete all pages from the CustomGPT project and return the number of pages deleted")
    public Integer purgeAllPages() {
        try {
            checkAdminPermission(CustomGptConstants.PATH_DELIMITER, CUSTOM_GPT_ADMIN);
        } catch (RepositoryException e) {
            LOGGER.warn("Permission check failed for purgeAllPages", e);
            throw new DataFetchingException(ERR_OPERATION_FAILED);
        }
        if (LOGGER.isWarnEnabled()) {
            LOGGER.warn("[audit] purgeAllPages (danger zone) requested by user {}", currentUserForAudit());
        }
        final Service customGptService = BundleUtils.getOsgiService(Service.class, null);
        if (customGptService == null) {
            throw new DataFetchingException(new IllegalStateException("CustomGPT service is not available"));
        }
        try {
            return customGptService.purgeAllPages();
        } catch (java.io.IOException e) {
            LOGGER.error("purgeAllPages failed", e);
            throw new DataFetchingException(ERR_OPERATION_FAILED);
        }
    }

    private void putIfNotNull(java.util.Dictionary<String, Object> props, String key, String value) {
        if (value != null) {
            props.put(key, value);
        }
    }

    /**
     * Persists a secret unless the caller did not really change it. {@code null} (field omitted) and the masking
     * placeholder (see {@link org.jahia.community.modules.customgpt.util.SecurityUtils#SECRET_PLACEHOLDER}, echoed
     * back unchanged by the UI) both leave the stored secret untouched. An explicit empty string is persisted so a
     * secret can still be cleared.
     */
    private void putSecretIfChanged(java.util.Dictionary<String, Object> props, String key, String value) {
        if (value != null && !SecurityUtils.isMaskedPlaceholder(value)) {
            props.put(key, value);
        }
    }

    private List<GqlIndexingJob> transformJobDetailsToIndexingJobs(List<JobDetail> jobDetails) {
        final List<GqlIndexingJob> indexingJobs = new ArrayList<>();
        jobDetails.forEach(jobDetail -> {
            final JobDataMap jobDataMap = jobDetail.getJobDataMap();
            final GqlProjectInfo info = new GqlProjectInfo(jobDataMap.get(CustomGptConstants.PROP_SITE_KEY) != null ? jobDataMap.get(CustomGptConstants.PROP_SITE_KEY).toString() : "all sites");
            indexingJobs.add(new GqlIndexingJob(jobDetail.getName(), info, GqlIndexingJob.JobStatus.STARTED));
        });
        return indexingJobs;
    }


    /**
     * Replaces every {@code .site.<siteKey>.serverName} entry with the submitted set.
     *
     * <p>Replaced, not merged: the panel always submits the complete list, so a row the admin deleted has to
     * disappear from the configuration. Merging would make removal impossible through the UI - the entry would
     * survive every save and keep retargeting a site nobody could see listed.
     *
     * <p>A null argument means "not submitted" (an older client, or a partial save such as the one the test
     * harness issues) and leaves the stored overrides untouched.
     *
     * @param props the configuration being built
     * @param siteServerNames one {@code siteKey=serverName} per line, blank lines ignored
     */
    static void applySiteServerNames(java.util.Dictionary<String, Object> props, String siteServerNames) {
        if (siteServerNames == null) {
            return;
        }
        final java.util.List<String> stale = new java.util.ArrayList<>();
        final java.util.Enumeration<String> keys = props.keys();
        while (keys.hasMoreElements()) {
            final String key = keys.nextElement();
            final String lower = key == null ? "" : key.toLowerCase(java.util.Locale.ROOT);
            if (lower.startsWith("org.jahia.community.modules.customgpt.site.") && lower.endsWith(".servername")) {
                stale.add(key);
            }
        }
        stale.forEach(props::remove);

        for (String line : siteServerNames.split("\n")) {
            final String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            final int eq = trimmed.indexOf('=');
            if (eq <= 0 || eq == trimmed.length() - 1) {
                LOGGER.warn("Ignoring malformed per-site server name entry (expected 'siteKey=serverName')");
                continue;
            }
            final String siteKey = trimmed.substring(0, eq).trim();
            final String value = trimmed.substring(eq + 1).trim();
            // Config validates and normalises the value on the way back in; the key is checked here because it
            // becomes part of a property name.
            if (siteKey.isEmpty() || value.isEmpty() || !SITE_KEY_PATTERN.matcher(siteKey).matches()) {
                LOGGER.warn("Ignoring per-site server name entry with an unusable site key");
                continue;
            }
            props.put("org.jahia.community.modules.customgpt.site." + siteKey + ".serverName", value);
        }
    }
}
