package org.jahia.community.modules.customgpt.indexer.listener;

import javax.jcr.observation.EventIterator;
import org.jahia.community.modules.customgpt.service.Service;
import org.jahia.community.modules.customgpt.settings.Config;
import org.junit.Before;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** A closed listener, or the listener of a stopped service, does nothing with the events it receives. */
public class IndexerJCRListenerClosedTest {

    private Service service;
    private IndexerJCRListener listener;
    private EventIterator events;

    @Before
    public void setUp() {
        service = mock(Service.class);
        listener = new IndexerJCRListener(true, service, mock(Config.class));
        events = mock(EventIterator.class);
        when(events.hasNext()).thenReturn(false);
    }

    @Test
    public void newListener_isOpen() {
        assertThat(listener.isClosed()).isFalse();
    }

    @Test
    public void onEvent_onAClosedListener_readsNoEvent() throws Exception {
        listener.close();

        listener.onEvent(events);

        assertThat(listener.isClosed()).isTrue();
        verifyNoInteractions(events);
        verify(service, never()).produceAsynchronousOperations(any());
    }

    @Test
    public void onEvent_whenTheServiceIsStopped_readsNoEvent() throws Exception {
        when(service.isStopped()).thenReturn(true);

        listener.onEvent(events);

        assertThat(listener.isClosed()).isTrue();
        verifyNoInteractions(events);
        verify(service, never()).produceAsynchronousOperations(any());
    }

    @Test
    public void onEvent_onAnOpenListener_readsTheEvents() {
        listener.onEvent(events);

        verify(events).hasNext();
    }
}
