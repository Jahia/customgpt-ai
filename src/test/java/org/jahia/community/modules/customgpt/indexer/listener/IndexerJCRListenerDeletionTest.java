package org.jahia.community.modules.customgpt.indexer.listener;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import javax.jcr.ItemNotFoundException;
import javax.jcr.observation.Event;
import javax.jcr.observation.EventIterator;
import org.jahia.api.Constants;
import org.jahia.community.modules.customgpt.CustomGptConstants;
import org.jahia.community.modules.customgpt.service.Service;
import org.jahia.community.modules.customgpt.settings.Config;
import org.jahia.services.content.JCRCallback;
import org.jahia.services.content.JCRNodeIteratorWrapper;
import org.jahia.services.content.JCRNodeWrapper;
import org.jahia.services.content.JCRObservationManager.EventWrapper;
import org.jahia.services.content.JCRPropertyWrapper;
import org.jahia.services.content.JCRSessionWrapper;
import org.jahia.services.content.JCRTemplate;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.slf4j.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * How {@link IndexerJCRListener} turns the deletion of an indexed node in live into the removal of its recorded
 * CustomGPT page. A published deletion moves the node to {@code /trash-<uuid>/}; only the NODE_MOVED event of that
 * move carries the path the node had in its site. The edit node is already gone by then, so the page ids are read
 * from the live mapping nodes that moved to the trash with it, and the edit mapping is only a fallback.
 */
public class IndexerJCRListenerDeletionTest {

    private static final String UUID = "6f1c2a9e-0000-4000-8000-000000000001";
    private static final String SITE_PATH = "/sites/acme/home/team";
    private static final String TRASH_PATH = "/trash-5d0b/" + UUID;
    private static final String MAPPING_PATH = CustomGptConstants.buildMappingPath(SITE_PATH);
    private static final String PAGE_ID = "42";

    private Service service;
    private Logger deletionLogger;
    private IndexerJCRListener listener;
    private JCRNodeWrapper page;
    private JCRSessionWrapper liveSession;
    private JCRSessionWrapper editSession;
    private JCRNodeWrapper mappingNode;
    private MockedStatic<JCRTemplate> statics;

    @Before
    public void setUp() throws Exception {
        service = mock(Service.class);
        when(service.acceptablePathToIndex(anyString())).thenReturn(true);
        final Config config = mock(Config.class);
        when(config.getContentIndexedMainResources()).thenReturn(Collections.singleton("jnt:page"));
        when(config.getContentIndexedSubNodes()).thenReturn(new HashSet<>());
        deletionLogger = mock(Logger.class);
        listener = new IndexerJCRListener(true, service, config, deletionLogger);

        page = livePage();
        liveSession = mock(JCRSessionWrapper.class);
        when(liveSession.getNodeByIdentifier(UUID)).thenReturn(page);

        final JCRPropertyWrapper pageIdProperty = mock(JCRPropertyWrapper.class);
        when(pageIdProperty.getString()).thenReturn(PAGE_ID);
        mappingNode = mock(JCRNodeWrapper.class);
        when(mappingNode.hasProperty(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID)).thenReturn(true);
        when(mappingNode.getProperty(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID)).thenReturn(pageIdProperty);
        editSession = mock(JCRSessionWrapper.class);
        // The listener removes the mapping once queued: a second lookup finds nothing.
        when(editSession.nodeExists(MAPPING_PATH)).thenReturn(true, false);
        when(editSession.getNode(MAPPING_PATH)).thenReturn(mappingNode);

        final JCRTemplate template = mock(JCRTemplate.class);
        when(template.doExecuteWithSystemSessionAsUser(any(), any(), any(), any())).thenAnswer(invocation -> {
            final JCRSessionWrapper session = Constants.LIVE_WORKSPACE.equals(invocation.getArgument(1))
                    ? liveSession : editSession;
            return ((JCRCallback<?>) invocation.getArgument(3)).doInJCR(session);
        });
        statics = mockStatic(JCRTemplate.class);
        statics.when(JCRTemplate::getInstance).thenReturn(template);
    }

    @After
    public void tearDown() {
        statics.close();
    }

    @Test
    public void listenerSubscribesToMoveEvents() {
        assertThat(listener.getEventTypes() & Event.NODE_MOVED).isEqualTo(Event.NODE_MOVED);
    }

    @Test
    public void moveToTrashQueuesTheRecordedPageIdWithItsOwnerPath() throws Exception {
        listener.onEvent(events(moved(SITE_PATH, TRASH_PATH)));

        final List<IndexOperations.CustomGptIndexOperation> queued = queuedOperations();
        assertThat(queued).hasSize(1);
        final IndexOperations.CustomGptIndexOperation operation = queued.get(0);
        assertThat(operation.getType()).isEqualTo(IndexOperations.CustomGptOperationType.NODE_REMOVE);
        assertThat(operation.getCustomGptPageId()).isEqualTo(PAGE_ID);
        assertThat(operation.getSourcePath()).isEqualTo(SITE_PATH);
        verify(mappingNode).remove();
        verify(editSession).save();
    }

    @Test
    public void moveInsideTheSitesQueuesNothing() throws Exception {
        listener.onEvent(events(moved(SITE_PATH, "/sites/acme/home/renamed")));

        verify(service, never()).produceAsynchronousOperations(any());
        verify(editSession, never()).nodeExists(anyString());
    }

    @Test
    public void nodeAddedUnderTheTrashQueuesNothing() throws Exception {
        listener.onEvent(events(event(Event.NODE_ADDED, TRASH_PATH, new HashMap<>())));

        verify(service, never()).produceAsynchronousOperations(any());
    }

    @Test
    public void moveToTrashWithoutSourcePathQueuesNothing() throws Exception {
        final Map<String, Object> info = new HashMap<>();
        info.put("destAbsPath", TRASH_PATH);

        listener.onEvent(events(event(Event.NODE_MOVED, TRASH_PATH, info)));

        verify(service, never()).produceAsynchronousOperations(any());
    }

    @Test
    public void removalOfANodeGoneFromLiveQueuesItsRecordedPageId() throws Exception {
        when(liveSession.getNodeByIdentifier(UUID)).thenThrow(new ItemNotFoundException(UUID));

        listener.onEvent(events(event(Event.NODE_REMOVED, SITE_PATH, new HashMap<>())));

        final List<IndexOperations.CustomGptIndexOperation> queued = queuedOperations();
        assertThat(queued).hasSize(1);
        assertThat(queued.get(0).getCustomGptPageId()).isEqualTo(PAGE_ID);
        assertThat(queued.get(0).getSourcePath()).isEqualTo(SITE_PATH);
    }

    @Test
    public void removalAndMoveOfOneDeletionQueueThePageIdOnce() throws Exception {
        when(liveSession.getNodeByIdentifier(UUID)).thenThrow(new ItemNotFoundException(UUID));

        listener.onEvent(events(event(Event.NODE_REMOVED, SITE_PATH, new HashMap<>()), moved(SITE_PATH, TRASH_PATH)));

        final long withPageId = queuedOperations().stream()
                .filter(operation -> PAGE_ID.equals(operation.getCustomGptPageId()))
                .count();
        assertThat(withPageId).isEqualTo(1);
    }

    @Test
    public void moveToTrashQueuesThePageRecordedInLiveWithItsOwnerPath() throws Exception {
        recordInLive(page, "77");

        listener.onEvent(events(moved(SITE_PATH, TRASH_PATH)));

        final List<IndexOperations.CustomGptIndexOperation> queued = queuedOperations();
        assertThat(queued).hasSize(1);
        assertThat(queued.get(0).getType()).isEqualTo(IndexOperations.CustomGptOperationType.NODE_REMOVE);
        assertThat(queued.get(0).getCustomGptPageId()).isEqualTo("77");
        assertThat(queued.get(0).getSourcePath()).isEqualTo(SITE_PATH);
        assertThat(queued.get(0).getNodePath()).isNull();
        verify(editSession, never()).nodeExists(anyString());
    }

    @Test
    public void subtreeDeletionQueuesEachRecordedPageWithItsOwnerPath() throws Exception {
        final JCRNodeWrapper partners = livePage();
        final JCRNodeWrapper team = livePage();
        final JCRNodeWrapper text = livePage();
        when(partners.getName()).thenReturn("partners");
        when(team.getName()).thenReturn("team");
        when(text.getName()).thenReturn("area-main");
        recordInLive(page, "77");
        recordInLive(partners, "78", team, text);
        recordInLive(team, "79");
        addChildren(page, partners);

        listener.onEvent(events(moved(SITE_PATH, TRASH_PATH)));

        assertThat(queuedOperations())
                .extracting(IndexOperations.CustomGptIndexOperation::getCustomGptPageId,
                        IndexOperations.CustomGptIndexOperation::getSourcePath)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("77", SITE_PATH),
                        org.assertj.core.groups.Tuple.tuple("78", SITE_PATH + "/partners"),
                        org.assertj.core.groups.Tuple.tuple("79", SITE_PATH + "/partners/team"));
    }

    @Test
    public void deletionWithNoRecordedPageQueuesNothingAndSaysSo() throws Exception {
        when(editSession.nodeExists(MAPPING_PATH)).thenReturn(false);

        listener.onEvent(events(moved(SITE_PATH, TRASH_PATH)));

        verify(service, never()).produceAsynchronousOperations(any());
        verify(deletionLogger).info(contains("No CustomGPT page is recorded"), eq(SITE_PATH));
    }

    private static JCRNodeWrapper livePage() throws Exception {
        final JCRNodeWrapper node = mock(JCRNodeWrapper.class);
        when(node.isNodeType("jnt:page")).thenReturn(true);
        addChildren(node);
        return node;
    }

    /** Records {@code pageId} on {@code node} in live, the mapping being its first child before {@code others}. */
    private static void recordInLive(JCRNodeWrapper node, String pageId, JCRNodeWrapper... others) throws Exception {
        final JCRPropertyWrapper property = mock(JCRPropertyWrapper.class);
        when(property.getString()).thenReturn(pageId);
        final JCRNodeWrapper mapping = mock(JCRNodeWrapper.class);
        when(mapping.isNodeType(CustomGptConstants.NT_CUSTOM_GPT_INDEX_ENTRY)).thenReturn(true);
        when(mapping.hasProperty(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID)).thenReturn(true);
        when(mapping.getProperty(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID)).thenReturn(property);
        when(node.hasNode(CustomGptConstants.CUSTOMGPT_INDEX_NODE_NAME)).thenReturn(true);
        when(node.getNode(CustomGptConstants.CUSTOMGPT_INDEX_NODE_NAME)).thenReturn(mapping);
        final JCRNodeWrapper[] children = new JCRNodeWrapper[others.length + 1];
        children[0] = mapping;
        System.arraycopy(others, 0, children, 1, others.length);
        addChildren(node, children);
    }

    private static void addChildren(JCRNodeWrapper node, JCRNodeWrapper... children) throws Exception {
        final JCRNodeIteratorWrapper iterator = mock(JCRNodeIteratorWrapper.class);
        when(iterator.iterator()).thenAnswer(invocation -> Arrays.asList(children).iterator());
        when(node.getNodes()).thenReturn(iterator);
    }

    private List<IndexOperations.CustomGptIndexOperation> queuedOperations() throws Exception {
        final ArgumentCaptor<IndexOperations> captor = ArgumentCaptor.forClass(IndexOperations.class);
        verify(service).produceAsynchronousOperations(captor.capture());
        return Arrays.asList(captor.getValue().getOperations().toArray(new IndexOperations.CustomGptIndexOperation[0]));
    }

    private static EventWrapper moved(String source, String destination) throws Exception {
        final Map<String, Object> info = new HashMap<>();
        info.put("srcAbsPath", source);
        info.put("destAbsPath", destination);
        return event(Event.NODE_MOVED, destination, info);
    }

    private static EventWrapper event(int type, String path, Map<String, Object> info) throws Exception {
        final EventWrapper event = mock(EventWrapper.class);
        when(event.getType()).thenReturn(type);
        when(event.getPath()).thenReturn(path);
        when(event.getIdentifier()).thenReturn(UUID);
        when(event.getInfo()).thenReturn(info);
        return event;
    }

    private static EventIterator events(EventWrapper... wrappers) {
        final Iterator<EventWrapper> iterator = Arrays.asList(wrappers).iterator();
        final EventIterator events = mock(EventIterator.class);
        when(events.hasNext()).thenAnswer(invocation -> iterator.hasNext());
        when(events.nextEvent()).thenAnswer(invocation -> iterator.next());
        return events;
    }
}
