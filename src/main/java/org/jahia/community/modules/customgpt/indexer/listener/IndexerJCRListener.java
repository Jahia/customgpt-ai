package org.jahia.community.modules.customgpt.indexer.listener;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import javax.jcr.ItemNotFoundException;
import javax.jcr.RepositoryException;
import javax.jcr.observation.Event;
import javax.jcr.observation.EventIterator;
import org.jahia.api.Constants;
import org.jahia.community.modules.customgpt.CustomGptConstants;
import org.jahia.community.modules.customgpt.service.Service;
import org.jahia.community.modules.customgpt.settings.Config;
import org.jahia.community.modules.customgpt.settings.NotConfiguredException;
import org.jahia.services.content.*;
import org.jahia.services.content.JCRObservationManager.EventWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * JCR observation listener registered on the live workspace.
 * Listens to node add/remove/move and property change events; a {@code j:lastPublished} property change
 * is the trigger for an index operation, while a move to the trash (or a NODE_REMOVED event of a node that is
 * gone from live) triggers a delete.
 * Nodes carrying {@code jmix:skipCustomGptIndexation} are excluded.
 */
public class IndexerJCRListener extends DefaultEventListener {

    private static final Logger LOGGER = LoggerFactory.getLogger(IndexerJCRListener.class);
    private static final int PROPERTY_EVENTS = Event.PROPERTY_CHANGED + Event.PROPERTY_ADDED + Event.PROPERTY_REMOVED;
    private static final String TRASH_PREFIX = "/trash-";
    private static final String SRC_ABS_PATH = "srcAbsPath";
    private static final String DEST_ABS_PATH = "destAbsPath";
    private final Config customGptConfig;
    private final Service service;
    /** Where a deletion whose page cannot be found is reported; injectable so the report can be tested. */
    private final Logger deletionLogger;
    /**
     * The node types this listener filters on, resolved ONCE at construction.
     *
     * <p>It has to be a snapshot. Jahia calls {@link #getNodeTypes()} itself when registering, independently of
     * any check the caller makes, and stores the result in the {@code EventConsumer}. Resolving it live would mean
     * the array that was validated is not necessarily the array that gets registered - and an empty one registers
     * a listener that matches no event at all, for the life of the component.
     */
    private final String[] nodeTypes;
    /** Set by {@link #close()}; a closed listener ignores every event. */
    private volatile boolean closed;

    public IndexerJCRListener(boolean availableDuringPublish, Service customGptService, Config customGptConfig) {
        this(availableDuringPublish, customGptService, customGptConfig, LOGGER);
    }

    IndexerJCRListener(boolean availableDuringPublish, Service customGptService, Config customGptConfig,
            Logger deletionLogger) {
        super();
        this.deletionLogger = deletionLogger;
        this.customGptConfig = customGptConfig;
        this.availableDuringPublish = availableDuringPublish;
        this.service = customGptService;
        this.nodeTypes = resolveNodeTypes(customGptService);
        propertiesToIgnore.add(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID);
        propertiesToIgnore.add(Constants.JCR_MIXINTYPES);
        setWorkspace(Constants.LIVE_WORKSPACE);

    }

    private static String[] resolveNodeTypes(Service service) {
        final Set<String> types = new HashSet<>();
        try {
            types.addAll(service.getIndexedMainResourceNodeTypes());
            types.addAll(service.getIndexedSubNodeTypes());
        } catch (NotConfiguredException ex) {
            // Returning nothing here is not harmless: Jahia's checkNodeTypeNames rejects every event when the
            // filter array is empty but non-null, so registering with it produces a listener that is registered,
            // reported healthy, and permanently deaf. Service refuses to register in that case.
            LOGGER.error("Cannot resolve the node types to index because the module is not configured yet;"
                    + " the CustomGPT JCR listener cannot be registered until it is", ex);
        }
        return types.toArray(new String[0]);
    }

    @Override
    public String[] getNodeTypes() {
        return nodeTypes.clone();
    }

    /** Whether this listener would match anything at all; an empty filter matches no event in Jahia. */
    public boolean hasNodeTypeFilter() {
        return nodeTypes.length > 0;
    }

    /**
     * Closes this listener: every later call to {@link #onEvent} returns without doing anything. The service
     * closes a listener before it asks Jahia to detach it, so the listener stays inert even if Jahia keeps it.
     */
    public void close() {
        closed = true;
    }

    /** Whether this listener has been closed, or belongs to a service that has been stopped. */
    public boolean isClosed() {
        return closed || service.isStopped();
    }

    @Override
    public int getEventTypes() {
        return Event.NODE_ADDED + Event.NODE_REMOVED + Event.NODE_MOVED + PROPERTY_EVENTS;
    }

    /**
     * Entry point called by {@code JCRObservationManager.consume}, which runs listeners inline inside
     * {@code JCRSessionWrapper.save()}.
     *
     * <p>Jahia wraps this call in {@code catch (Exception)} and logs a WARN, so an ordinary exception is already
     * contained by the platform. An {@link Error} is <em>not</em>: it propagates out of {@code consume} and aborts
     * the caller's save - a publication, an import, an editor's content change - for a failure that has nothing to
     * do with the content being saved. That is how a {@link NoClassDefFoundError} from a stale listener killed a
     * {@code PublicationJob} in JAHIACOM-1675, and it is why {@link LinkageError} is caught below.
     *
     * <p>The {@link RuntimeException} arm is not load-bearing for the save - the platform would have swallowed it
     * anyway - but it lets this module log the failure with its own context instead of a context-free core WARN.
     */
    @Override
    public void onEvent(EventIterator events) {
        // Checked before anything else, so an inert listener loads no class of this bundle.
        if (isClosed()) {
            LOGGER.debug("Ignoring JCR events: this CustomGPT listener is closed");
            return;
        }
        try {
            final IndexOperations customGptIndexOperations = new IndexOperations();
            while (events.hasNext()) {
                final EventWrapper event = (EventWrapper) events.nextEvent();
                if (!service.acceptablePathToIndex(event.getPath())) {
                    continue;
                }
                handleSingleEvent(event, customGptIndexOperations);
            }
            if (!customGptIndexOperations.getOperations().isEmpty()) {
                LOGGER.debug("Triggering {} index operation(s)", customGptIndexOperations.getOperations().size());
                service.produceAsynchronousOperations(customGptIndexOperations);
            }
        } catch (RepositoryException ex) {
            LOGGER.error("Error processing events in the customGpt listener", ex);
        } catch (RuntimeException ex) {
            LOGGER.error("Unexpected error processing events in the customGpt listener", ex);
        } catch (LinkageError err) {
            // The load-bearing arm. A LinkageError naming a class this bundle owns usually means this listener has
            // outlived its bundle classloader; one naming someone else's class is a different problem. Either way
            // it must not escape, because Jahia does not contain Errors and this one would abort the caller's save.
            // We deliberately do NOT disable the listener on this: deciding "my classloader is dead" from a message
            // string is unreliable in both directions, and a permanent, restart-only off switch is too costly to
            // hang off an unreliable signal.
            LOGGER.error("Error processing events in the customGpt listener: could not load {}. If that class"
                    + " belongs to customgpt-ai, this listener has most likely outlived its bundle classloader"
                    + " (the module was updated, refreshed or uninstalled without the listener being"
                    + " unregistered) and the node needs restarting.", err.getMessage(), err);
        }
    }

    private void handleSingleEvent(EventWrapper event, IndexOperations customGptIndexOperations) throws RepositoryException {
        final String path = event.getPath();
        final String nodePath = computeNodePath(path, event.getType());

        if (event.getType() == Event.NODE_MOVED) {
            handleMoveEvent(event, customGptIndexOperations);
        } else if (path.startsWith(TRASH_PREFIX)) {
            // The node added under the trash and the later purge of the trash carry no original path: the
            // NODE_MOVED event of the same deletion is the one that queues the removal.
            LOGGER.debug("Ignoring event {} under the trash", path);
        } else if (isSkipIndexMixinChange(event)) {
            handleSkipIndexMixinEvent(event, nodePath, customGptIndexOperations);
        } else {
            handleRegularEvent(event, nodePath, customGptIndexOperations);
        }
    }

    /**
     * A live deletion moves the node to {@code /trash-<uuid>/}. Only the NODE_MOVED event of that move carries the
     * path the node had in its site ({@code srcAbsPath}), which is the key of its recorded CustomGPT page. A move
     * that stays inside the sites is already handled through its NODE_REMOVED and NODE_ADDED events.
     */
    private void handleMoveEvent(EventWrapper event, IndexOperations customGptIndexOperations) throws RepositoryException {
        final Map<?, ?> info = event.getInfo();
        final Object destination = info.get(DEST_ABS_PATH);
        final String destinationPath = destination != null ? destination.toString() : event.getPath();
        if (destinationPath == null || !destinationPath.startsWith(TRASH_PREFIX)) {
            return;
        }
        final Object source = info.get(SRC_ABS_PATH);
        handleTrashEvent(event.getIdentifier(), source != null ? source.toString() : null, customGptIndexOperations);
    }

    private static String computeNodePath(String path, int type) {
        final boolean isPropertyEvent = (type & PROPERTY_EVENTS) != 0;
        if (isPropertyEvent) {
            final int endIndex = path.lastIndexOf(CustomGptConstants.PATH_DELIMITER);
            return path.substring(0, endIndex);
        }
        return path;
    }

    private static boolean isSkipIndexMixinChange(EventWrapper event) throws RepositoryException {
        return event.getPath().endsWith(Constants.JCR_MIXINTYPES)
                && event.getType() == Event.PROPERTY_CHANGED
                && event.getNodeTypes().contains(CustomGptConstants.MIX_SKIP_INDEX);
    }

    private void handleSkipIndexMixinEvent(EventWrapper event, String nodePath, IndexOperations customGptIndexOperations) throws RepositoryException {
        final String identifier = event.getIdentifier();
        try {
            JCRTemplate.getInstance().doExecuteWithSystemSessionAsUser(null, Constants.LIVE_WORKSPACE, null, session -> {
                try {
                    final JCRNodeWrapper nodeWrapper = session.getNodeByIdentifier(identifier);
                    if (isMainResourceType(nodeWrapper)) {
                        tryQueueMappingRemoval(nodeWrapper, identifier, customGptIndexOperations);
                    } else if (isSubNodeType(nodeWrapper)) {
                        processEvent(new CustomEvent(Event.NODE_REMOVED, identifier, nodePath), nodePath, customGptIndexOperations);
                    }
                } catch (RepositoryException | NotConfiguredException e) {
                    LOGGER.warn("Error processing JCR event for skip-index mixin on node {}", identifier, e);
                }
                return null;
            });
        } catch (RepositoryException e) {
            LOGGER.warn("Error executing session for skip-index mixin on node {}", identifier, e);
        }
    }

    /**
     * Queues the removal of every CustomGPT page recorded in the live workspace for the deleted node and its
     * subtree. Each page is queued with the path its node had in the site, which the removal checks the page's host
     * against.
     */
    private void handleTrashEvent(String identifier, String originalPath, IndexOperations customGptIndexOperations) {
        if (originalPath == null) {
            LOGGER.warn("Cannot determine original path for deleted node {}, skipping CustomGPT cleanup", identifier);
            return;
        }
        try {
            JCRTemplate.getInstance().doExecuteWithSystemSessionAsUser(null, Constants.LIVE_WORKSPACE, null, session -> {
                try {
                    final JCRNodeWrapper nodeWrapper = session.getNodeByIdentifier(identifier);
                    final int queued = queueRecordedPages(nodeWrapper, originalPath, customGptIndexOperations);
                    if (isMainResourceType(nodeWrapper)) {
                        if (queued == 0 && !findAndQueueMappingRemoval(originalPath, customGptIndexOperations)) {
                            deletionLogger.info("No CustomGPT page is recorded in the live workspace for the deleted"
                                    + " node {}. A page indexed before the module recorded page ids in live stays in"
                                    + " the project: remove it with the orphaned pages sweep.", originalPath);
                        }
                    } else if (isSubNodeType(nodeWrapper)) {
                        processEvent(new CustomEvent(Event.NODE_REMOVED, identifier, originalPath), originalPath, customGptIndexOperations);
                    }
                } catch (RepositoryException | NotConfiguredException e) {
                    LOGGER.warn("Error processing trash JCR event for node {}", identifier, e);
                }
                return null;
            });
        } catch (RepositoryException e) {
            LOGGER.warn("Error executing session for trash event on node {}", identifier, e);
        }
    }

    /**
     * Walks a trashed node and its subtree, queues the removal of each page recorded on it, and returns how many
     * were queued. {@code ownerPath} is the path {@code node} had before the deletion.
     */
    private int queueRecordedPages(JCRNodeWrapper node, String ownerPath, IndexOperations customGptIndexOperations)
            throws RepositoryException {
        int queued = 0;
        if (node.hasNode(CustomGptConstants.CUSTOMGPT_INDEX_NODE_NAME)) {
            final JCRNodeWrapper mappingNode = node.getNode(CustomGptConstants.CUSTOMGPT_INDEX_NODE_NAME);
            if (mappingNode.hasProperty(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID)) {
                final String pageId = mappingNode.getProperty(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID).getString();
                processEvent(new CustomEvent(Event.NODE_REMOVED, null, ownerPath, pageId), null, customGptIndexOperations);
                queued++;
            }
        }
        for (JCRNodeWrapper child : node.getNodes()) {
            if (!child.isNodeType(CustomGptConstants.NT_CUSTOM_GPT_INDEX_ENTRY)) {
                queued += queueRecordedPages(child, ownerPath + CustomGptConstants.PATH_DELIMITER + child.getName(),
                        customGptIndexOperations);
            }
        }
        return queued;
    }

    private void handleRegularEvent(EventWrapper event, String nodePath, IndexOperations customGptIndexOperations) throws RepositoryException {
        try {
            JCRTemplate.getInstance().doExecuteWithSystemSessionAsUser(null, Constants.LIVE_WORKSPACE, null, session -> {
                try {
                    final JCRNodeWrapper nodeWrapper;
                    try {
                        nodeWrapper = session.getNodeByIdentifier(event.getIdentifier());
                    } catch (ItemNotFoundException e) {
                        handleVanishedNode(event, nodePath, customGptIndexOperations);
                        return null;
                    }
                    final Set<String> mainResourceTypes = customGptConfig.getContentIndexedMainResources();
                    if (isNodeOfAnyType(nodeWrapper, mainResourceTypes)) {
                        processEvent(event, nodePath, customGptIndexOperations);
                    } else if (isSubNodeType(nodeWrapper)) {
                        queueIndexationForSubNodeParents(event, nodeWrapper, mainResourceTypes, customGptIndexOperations);
                    }
                } catch (RepositoryException | NotConfiguredException e) {
                    LOGGER.error("Error processing events in the customGpt listener", e);
                }
                return null;
            });
        } catch (RepositoryException e) {
            LOGGER.error("Error executing session in customGpt listener", e);
        }
    }

    /**
     * A node removed from live without going through the trash can no longer be read: its recorded CustomGPT page
     * is looked up from the path it was removed from. The mapping is removed once queued, so a later event of the
     * same deletion queues nothing more.
     */
    private void handleVanishedNode(EventWrapper event, String nodePath, IndexOperations customGptIndexOperations)
            throws RepositoryException {
        if (event.getType() == Event.NODE_REMOVED) {
            findAndQueueMappingRemoval(nodePath, customGptIndexOperations);
        } else {
            LOGGER.debug("Node {} is no longer in live, ignoring event on {}", event.getIdentifier(), nodePath);
        }
    }

    private void queueIndexationForSubNodeParents(EventWrapper event, JCRNodeWrapper nodeWrapper,
            Set<String> mainResourceTypes, IndexOperations customGptIndexOperations)
            throws RepositoryException {
        for (String mainResourceType : mainResourceTypes) {
            final JCRNodeWrapper parentMainResource = JCRContentUtils.getParentOfType(nodeWrapper, mainResourceType);
            if (parentMainResource != null) {
                processEvent(event, parentMainResource.getPath(), customGptIndexOperations);
            }
        }
    }

    private boolean isMainResourceType(JCRNodeWrapper nodeWrapper) throws RepositoryException, NotConfiguredException {
        return isNodeOfAnyType(nodeWrapper, customGptConfig.getContentIndexedMainResources());
    }

    private boolean isSubNodeType(JCRNodeWrapper nodeWrapper) throws RepositoryException, NotConfiguredException {
        return isNodeOfAnyType(nodeWrapper, customGptConfig.getContentIndexedSubNodes());
    }

    private static boolean isNodeOfAnyType(JCRNodeWrapper nodeWrapper, Set<String> nodeTypes) throws RepositoryException {
        for (String type : nodeTypes) {
            if (nodeWrapper.isNodeType(type)) {
                return true;
            }
        }
        return false;
    }

    private void processEvent(Event event, String nodePath, IndexOperations customGptIndexOperations)
            throws RepositoryException {
        switch (event.getType()) {
            case Event.NODE_REMOVED:
                final Map<?, ?> info = event.getInfo();
                final IndexOperations.CustomGptIndexOperation operation = new IndexOperations.CustomGptIndexOperation(IndexOperations.CustomGptOperationType.NODE_REMOVE, nodePath, event.getPath(), event.getIdentifier());
                if (info.containsKey(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID)) {
                    operation.setCustomGptPageId(info.get(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID).toString());

                }
                customGptIndexOperations.addOperation(operation);
                break;
            case Event.PROPERTY_ADDED:
            case Event.PROPERTY_CHANGED:
                if (event.getPath().endsWith("/j:lastPublished")) {
                    addIndexOperation(nodePath, customGptIndexOperations);
                }
                break;
            default:
                break;
        }
    }

    private void addIndexOperation(String nodePath, IndexOperations indexOperations) {
        indexOperations.addOperation(new IndexOperations.CustomGptIndexOperation(IndexOperations.CustomGptOperationType.NODE_INDEX, nodePath));
    }

    /**
     * Queues the removal of the page recorded in the edit workspace for {@code nodePath}, removes that mapping and
     * its live copy, and returns whether a page was queued.
     */
    private boolean findAndQueueMappingRemoval(String nodePath, IndexOperations operations) {
        boolean queued = false;
        try {
            queued = Boolean.TRUE.equals(JCRTemplate.getInstance().doExecuteWithSystemSessionAsUser(null, Constants.EDIT_WORKSPACE, null, editSession -> {
                final String mappingPath = CustomGptConstants.buildMappingPath(nodePath);
                boolean found = false;
                if (editSession.nodeExists(mappingPath)) {
                    final JCRNodeWrapper mappingNode = editSession.getNode(mappingPath);
                    if (mappingNode.hasProperty(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID)) {
                        final String pageId = mappingNode.getProperty(CustomGptConstants.PROP_CUSTOM_GPT_PAGE_ID).getString();
                        processEvent(new CustomEvent(Event.NODE_REMOVED, null, nodePath, pageId), null, operations);
                        found = true;
                    }
                    mappingNode.remove();
                    editSession.save();
                }
                return found;
            }));
        } catch (RepositoryException e) {
            LOGGER.warn("Error accessing CustomGPT mapping node for node path {}", nodePath, e);
        }
        removeLiveMapping(nodePath);
        return queued;
    }

    /** Removes the live copy of a mapping whose page has been queued for removal, if the node is still in live. */
    private static void removeLiveMapping(String nodePath) {
        try {
            JCRTemplate.getInstance().doExecuteWithSystemSessionAsUser(null, Constants.LIVE_WORKSPACE, null, liveSession -> {
                final String mappingPath = CustomGptConstants.buildMappingPath(nodePath);
                if (liveSession.nodeExists(mappingPath)) {
                    liveSession.getNode(mappingPath).remove();
                    liveSession.save();
                }
                return null;
            });
        } catch (RepositoryException e) {
            LOGGER.warn("Error removing the live CustomGPT mapping node for node path {}", nodePath, e);
        }
    }

    private void tryQueueMappingRemoval(JCRNodeWrapper node, String identifier, IndexOperations ops) {
        try {
            findAndQueueMappingRemoval(node.getPath(), ops);
        } catch (RuntimeException e) {
            LOGGER.warn("Cannot resolve path for node {}, skipping CustomGPT cleanup", identifier, e);
        }
    }

    @Override
    public String toString() {
        return IndexerJCRListener.class.getName() + "[workspace: " + getWorkspace() + "]";
    }
}
