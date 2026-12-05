package org.jahia.community.modules.customgpt.graphql.extensions.models;

import java.util.Dictionary;
import java.util.Hashtable;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jahia.community.modules.customgpt.service.Service;
import org.jahia.community.modules.customgpt.service.models.Site;
import org.jahia.modules.graphql.provider.dxm.DataFetchingException;
import org.jahia.osgi.BundleUtils;
import org.jahia.services.content.JCRNodeWrapper;
import org.jahia.services.content.JCRSessionFactory;
import org.jahia.services.content.JCRSessionWrapper;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Operations that act on every indexed site - a full re-index, an immediate re-index on save, a new API base URL -
 * follow the same per-site rule as the operations on one site.
 */
public class AllSitesOperationScopeTest {

    private static final String API_BASE_URL_KEY = "org.jahia.community.modules.customgpt.apiBaseUrl";

    private MockedStatic<JCRSessionFactory> sessionFactoryStatic;
    private MockedStatic<BundleUtils> bundleUtilsStatic;
    private JCRSessionWrapper session;
    private Service service;
    private Configuration configuration;
    private Dictionary<String, Object> stored;

    @Before
    public void setUp() throws Exception {
        session = mock(JCRSessionWrapper.class);
        final JCRSessionFactory factory = mock(JCRSessionFactory.class);
        when(factory.getCurrentUserSession()).thenReturn(session);
        sessionFactoryStatic = mockStatic(JCRSessionFactory.class);
        sessionFactoryStatic.when(JCRSessionFactory::getInstance).thenReturn(factory);

        service = mock(Service.class);
        final Map<String, Site> sites = new LinkedHashMap<>();
        sites.put("academy", new Site("academy", "/sites/academy"));
        sites.put("digitall", new Site("digitall", "/sites/digitall"));
        when(service.getIndexedSites()).thenReturn(sites);

        stored = new Hashtable<>();
        stored.put(API_BASE_URL_KEY, "https://app.customgpt.ai/api/v1");
        configuration = mock(Configuration.class);
        when(configuration.getProperties()).thenReturn(stored);
        final ConfigurationAdmin configAdmin = mock(ConfigurationAdmin.class);
        when(configAdmin.getConfiguration(anyString(), isNull())).thenReturn(configuration);

        bundleUtilsStatic = mockStatic(BundleUtils.class);
        bundleUtilsStatic.when(() -> BundleUtils.getOsgiService(Service.class, null)).thenReturn(service);
        bundleUtilsStatic.when(() -> BundleUtils.getOsgiService(ConfigurationAdmin.class, null)).thenReturn(configAdmin);

        grant("/", "customGptAdmin", true);
    }

    @After
    public void tearDown() {
        bundleUtilsStatic.close();
        sessionFactoryStatic.close();
    }

    private void grant(String path, String permission, boolean granted) throws Exception {
        JCRNodeWrapper node;
        try {
            node = session.getNode(path);
        } catch (RuntimeException e) {
            node = null;
        }
        if (node == null) {
            node = mock(JCRNodeWrapper.class);
            when(session.getNode(path)).thenReturn(node);
        }
        when(node.hasPermission(permission)).thenReturn(granted);
    }

    private void siteAdminOn(boolean academy, boolean digitall) throws Exception {
        grant("/sites/academy", "site-admin", academy);
        grant("/sites/digitall", "site-admin", digitall);
    }

    private Boolean save(Boolean scheduleJobASAP, String apiBaseUrl) {
        return new GqlCustomGptAdminMutationResult().saveSettings(null, null, null, null, null, null, null, null,
                null, scheduleJobASAP, apiBaseUrl, null, null, null, null);
    }

    @Test
    public void fullReindexRunsForASiteAdminOfEveryIndexedSite() throws Exception {
        siteAdminOn(true, true);

        new GqlCustomGptAdminMutationResult().startIndex(null, false);

        verify(service).reIndexUsingJob();
    }

    @Test
    public void fullReindexFollowsTheSiteAdminRuleOfEachIndexedSite() throws Exception {
        siteAdminOn(true, false);

        assertThatThrownBy(() -> new GqlCustomGptAdminMutationResult().startIndex(null, false))
                .isInstanceOf(DataFetchingException.class);
        verify(service, never()).reIndexUsingJob();
    }

    @Test
    public void settingsSaveWithoutAnImmediateReindexNeedsNoSiteRole() throws Exception {
        siteAdminOn(false, false);

        assertThat(save(false, "https://app.customgpt.ai/api/v1")).isTrue();
        assertThat(save(null, null)).isTrue();
        verify(configuration, org.mockito.Mockito.times(2)).update(any());
    }

    @Test
    public void immediateReindexOnSaveFollowsTheSiteAdminRuleOfEachIndexedSite() throws Exception {
        siteAdminOn(true, false);

        assertThatThrownBy(() -> save(true, null)).isInstanceOf(DataFetchingException.class);
        verify(configuration, never()).update(any());
    }

    @Test
    public void immediateReindexOnSaveRunsForASiteAdminOfEveryIndexedSite() throws Exception {
        siteAdminOn(true, true);

        assertThat(save(true, null)).isTrue();
        verify(configuration).update(any());
    }

    @Test
    public void newApiBaseUrlFollowsTheSiteAdminRuleOfEachIndexedSite() throws Exception {
        siteAdminOn(false, true);

        assertThatThrownBy(() -> save(false, "https://api.example.org/v1")).isInstanceOf(DataFetchingException.class);
        verify(configuration, never()).update(any());
        assertThat(stored.get(API_BASE_URL_KEY)).isEqualTo("https://app.customgpt.ai/api/v1");
    }

    @Test
    public void newApiBaseUrlIsSavedForASiteAdminOfEveryIndexedSite() throws Exception {
        siteAdminOn(true, true);

        assertThat(save(false, "https://api.example.org/v1")).isTrue();
        assertThat(stored.get(API_BASE_URL_KEY)).isEqualTo("https://api.example.org/v1");
    }

    @Test
    public void changesApiBaseUrlComparesEffectiveValues() {
        final Dictionary<String, Object> none = new Hashtable<>();
        assertThat(GqlCustomGptAdminMutationResult.changesApiBaseUrl(none, null)).isFalse();
        assertThat(GqlCustomGptAdminMutationResult.changesApiBaseUrl(none, "")).isFalse();
        assertThat(GqlCustomGptAdminMutationResult.changesApiBaseUrl(none, "https://app.customgpt.ai/api/v1")).isFalse();
        assertThat(GqlCustomGptAdminMutationResult.changesApiBaseUrl(stored, " https://app.customgpt.ai/api/v1 ")).isFalse();
        assertThat(GqlCustomGptAdminMutationResult.changesApiBaseUrl(stored, "https://api.example.org/v1")).isTrue();
        assertThat(GqlCustomGptAdminMutationResult.changesApiBaseUrl(none, "https://api.example.org/v1")).isTrue();
    }
}
