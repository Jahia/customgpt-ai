package org.jahia.community.modules.customgpt.service;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import org.jahia.api.settings.SettingsBean;
import org.jahia.api.templates.JahiaTemplateManagerService;
import org.jahia.community.modules.customgpt.CustomGptConstants;
import org.jahia.community.modules.customgpt.indexer.listener.IndexerJCRListener;
import org.jahia.community.modules.customgpt.settings.Config;
import org.jahia.services.templates.TemplatePackageRegistry;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.osgi.framework.BundleContext;
import org.osgi.framework.ServiceRegistration;
import org.osgi.service.event.Event;
import org.osgi.service.event.EventHandler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Lifecycle of one {@link Service} instance: what {@code activate} registers, what {@code deactivate} removes,
 * and what a stopped instance does with the events it still receives.
 *
 * <p>The instance is driven through its public activate and deactivate methods with a mocked
 * {@link BundleContext}, so the event handler registration and the JCR listener registration are both observable.
 */
public class ServiceLifecycleTest {

    private Service service;
    private BundleContext bundleContext;
    private ServiceRegistration<EventHandler> eventHandlerRegistration;
    private TemplatePackageRegistry templatePackageRegistry;
    private IndexService indexService;
    private Config config;

    @Before
    @SuppressWarnings("unchecked")
    public void setUp() throws Exception {
        service = Service.class.getDeclaredConstructor().newInstance();

        final SettingsBean settingsBean = mock(SettingsBean.class);
        when(settingsBean.isProcessingServer()).thenReturn(true);

        templatePackageRegistry = mock(TemplatePackageRegistry.class);
        final JahiaTemplateManagerService templateManager = mock(JahiaTemplateManagerService.class);
        when(templateManager.getTemplatePackageRegistry()).thenReturn(templatePackageRegistry);

        indexService = mock(IndexService.class);
        when(indexService.getIndexedMainResourceNodeTypes()).thenReturn(Collections.singleton("jnt:page"));
        when(indexService.getIndexedSubNodeTypes()).thenReturn(Collections.emptySet());

        config = mock(Config.class);
        when(config.getRateLimitRequestsPerSecond()).thenReturn(1);
        when(config.isConfigured()).thenReturn(true);

        eventHandlerRegistration = mock(ServiceRegistration.class);
        bundleContext = mock(BundleContext.class);
        when(bundleContext.registerService(eq(EventHandler.class), any(EventHandler.class), any()))
                .thenReturn(eventHandlerRegistration);

        set("settingsBean", settingsBean);
        set("jahiaTemplateManagerService", templateManager);
        set("indexService", indexService);
        set("customGptConfig", config);
        set("journalEventReaderEnabled", false);
    }

    @After
    public void tearDown() {
        // Releases the thread pools of an instance that a test left running.
        service.stop();
    }

    private void set(String fieldName, Object value) throws Exception {
        final Field field = Service.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(service, value);
    }

    private IndexerJCRListener registeredListener() {
        final ArgumentCaptor<IndexerJCRListener> captor = ArgumentCaptor.forClass(IndexerJCRListener.class);
        verify(templatePackageRegistry).handleJCREventListener(captor.capture(), eq(true));
        return captor.getValue();
    }

    private static Event event(String type) {
        return new Event(CustomGptConstants.EVENT_TOPIC, Collections.singletonMap("type", type));
    }

    @Test
    public void activate_thenDeactivate_removesTheEventHandlerAndTheListener() {
        service.activate(bundleContext);
        final IndexerJCRListener listener = registeredListener();

        service.deactivate();

        verify(eventHandlerRegistration).unregister();
        verify(templatePackageRegistry).handleJCREventListener(listener, false);
        assertThat(listener.isClosed()).isTrue();
        assertThat(service.isStopped()).isTrue();
    }

    @Test
    public void activate_calledTwice_keepsOneEventHandlerAndOneListener() {
        service.activate(bundleContext);
        service.activate(bundleContext);

        verify(bundleContext, times(1)).registerService(eq(EventHandler.class), any(EventHandler.class), any());
        verify(templatePackageRegistry, times(1)).handleJCREventListener(any(), eq(true));
    }

    /**
     * A configuration that cannot start the service yet must not make activate throw: the framework never
     * deactivates such an instance, so whatever it registered would stay next to the next instance.
     */
    @Test
    public void activate_withAnInvalidRateLimit_returnsAndStartsOnTheNextConfigurationEvent() {
        when(config.getRateLimitRequestsPerSecond()).thenReturn(0);

        assertThatCode(() -> service.activate(bundleContext)).doesNotThrowAnyException();
        verify(templatePackageRegistry, never()).handleJCREventListener(any(), eq(true));

        when(config.getRateLimitRequestsPerSecond()).thenReturn(1);
        service.handleEvent(event(CustomGptConstants.EVENT_TYPE_CONFIG_UPDATED));
        final IndexerJCRListener listener = registeredListener();

        service.deactivate();

        verify(eventHandlerRegistration).unregister();
        verify(templatePackageRegistry).handleJCREventListener(listener, false);
    }

    @Test
    public void activate_failingUnexpectedly_removesWhatItRegisteredBeforeRethrowing() {
        doThrow(new NoClassDefFoundError("org/example/Missing"))
                .when(templatePackageRegistry).handleJCREventListener(any(), eq(true));

        assertThatThrownBy(() -> service.activate(bundleContext)).isInstanceOf(NoClassDefFoundError.class);

        verify(eventHandlerRegistration).unregister();
        verify(templatePackageRegistry).handleJCREventListener(any(), eq(false));
        assertThat(service.isStopped()).isTrue();
    }

    @Test
    public void handleEvent_afterDeactivate_registersNothing() {
        service.activate(bundleContext);
        service.deactivate();
        clearInvocations(templatePackageRegistry, bundleContext, config);

        service.handleEvent(event(CustomGptConstants.EVENT_TYPE_CONFIG_UPDATED));
        service.handleEvent(event(CustomGptConstants.EVENT_TYPE_CONFIG_UPDATED_REQUIRE_REINDEX));

        verify(templatePackageRegistry, never()).handleJCREventListener(any(), eq(true));
        verify(bundleContext, never()).registerService(eq(EventHandler.class), any(EventHandler.class), any());
        verify(config, never()).isConfigured();
    }

    @Test
    public void activate_afterDeactivate_registersNothing() {
        service.activate(bundleContext);
        service.deactivate();
        clearInvocations(templatePackageRegistry, bundleContext);

        service.activate(bundleContext);

        verify(bundleContext, never()).registerService(eq(EventHandler.class), any(EventHandler.class), any());
        verify(templatePackageRegistry, never()).handleJCREventListener(any(), eq(true));
    }

    @Test
    public void refreshJcrListeners_closesTheListenerItReplaces() throws Exception {
        service.activate(bundleContext);
        final IndexerJCRListener first = registeredListener();
        clearInvocations(templatePackageRegistry);

        doReturn(new LinkedHashSet<>(Arrays.asList("jnt:page", "jnt:file")))
                .when(indexService).getIndexedMainResourceNodeTypes();
        service.refreshJcrListeners();

        verify(templatePackageRegistry).handleJCREventListener(first, false);
        assertThat(first.isClosed()).isTrue();
        assertThat(registeredListener().isClosed()).isFalse();
    }
}
