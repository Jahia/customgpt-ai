package org.jahia.community.modules.customgpt.indexer;

import javax.jcr.RepositoryException;
import org.jahia.api.Constants;
import org.jahia.community.modules.customgpt.CustomGptConstants;
import org.jahia.services.content.JCRCallback;
import org.jahia.services.content.JCRNodeWrapper;
import org.jahia.services.content.JCRSessionWrapper;
import org.jahia.services.content.JCRTemplate;
import org.jahia.services.usermanager.JahiaUser;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The page id of an indexed node is recorded in the edit workspace, which indexation reads, and in the live
 * workspace, where the live listener reads it when the node's deletion is published.
 */
public class CustomGptIndexerNodeHandlerMappingTest {

    private static final String NODE_PATH = "/sites/acme/home/team";
    private static final String MAPPING_PATH = CustomGptConstants.buildMappingPath(NODE_PATH);
    private static final String PAGE_ID = "42";

    private final JahiaUser rootUser = mock(JahiaUser.class);
    private JCRSessionWrapper editSession;
    private JCRSessionWrapper liveSession;
    private JCRNodeWrapper editMapping;
    private JCRNodeWrapper liveMapping;
    private JCRTemplate template;
    private MockedStatic<JCRTemplate> statics;

    @Before
    public void setUp() throws Exception {
        editMapping = mock(JCRNodeWrapper.class);
        editSession = sessionWithNode(editMapping);
        liveMapping = mock(JCRNodeWrapper.class);
        liveSession = sessionWithNode(liveMapping);

        template = mock(JCRTemplate.class);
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
    public void indexingRecordsThePageIdInEditAndInLive() throws Exception {
        CustomGptIndexerNodeHandler.writeMappingNode(rootUser, NODE_PATH, PAGE_ID);

        verify(editMapping).setProperty(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID, PAGE_ID);
        verify(editSession).save();
        verify(liveMapping).setProperty(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID, PAGE_ID);
        verify(liveSession).save();
    }

    @Test
    public void indexingRecordsNothingInLiveWhenTheNodeIsNoLongerPublished() throws Exception {
        when(liveSession.nodeExists(NODE_PATH)).thenReturn(false);

        CustomGptIndexerNodeHandler.writeMappingNode(rootUser, NODE_PATH, PAGE_ID);

        verify(editMapping).setProperty(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID, PAGE_ID);
        verify(liveMapping, never()).setProperty(anyString(), anyString());
        verify(liveSession, never()).save();
    }

    @Test
    public void aFailedLiveRecordDoesNotFailTheIndexation() throws Exception {
        // doThrow/when: when/thenThrow would call the answer already stubbed in setUp with null arguments.
        doThrow(new RepositoryException("live workspace unavailable"))
                .when(template).doExecuteWithSystemSessionAsUser(any(), eq(Constants.LIVE_WORKSPACE), any(), any());

        assertThatCode(() -> CustomGptIndexerNodeHandler.writeMappingNode(rootUser, NODE_PATH, PAGE_ID))
                .doesNotThrowAnyException();
        verify(editMapping).setProperty(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID, PAGE_ID);
    }

    /** A session holding the indexed node, which has no mapping yet: writing one creates {@code mapping}. */
    private static JCRSessionWrapper sessionWithNode(JCRNodeWrapper mapping) throws Exception {
        final JCRNodeWrapper node = mock(JCRNodeWrapper.class);
        when(node.addNode(CustomGptConstants.CUSTOMGPT_INDEX_NODE_NAME, CustomGptConstants.NT_CUSTOM_GPT_INDEX_ENTRY))
                .thenReturn(mapping);
        final JCRSessionWrapper session = mock(JCRSessionWrapper.class);
        when(session.nodeExists(NODE_PATH)).thenReturn(true);
        when(session.nodeExists(MAPPING_PATH)).thenReturn(false);
        when(session.getNode(NODE_PATH)).thenReturn(node);
        return session;
    }
}
