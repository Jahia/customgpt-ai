package org.jahia.community.modules.customgpt.indexer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jahia.community.modules.customgpt.settings.Config;
import org.jahia.services.content.JCRCallback;
import org.jahia.services.content.JCRSessionWrapper;
import org.jahia.services.content.JCRTemplate;
import org.jahia.services.content.decorator.JCRSiteNode;
import org.junit.Test;
import org.mockito.MockedStatic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * Which recorded CustomGPT page a node replaces or removes: a page id the API can have issued, stored under the
 * host the node's site is indexed under.
 */
public class CustomGptIndexerNodeHandlerPageIdTest {

    private static final String NODE = "/sites/acme/home/page";
    private static final String URL = "https://acme.example/home/page.html";
    private static final String API = "https://api.example";

    /** A client that answers each request with {@code answer} and records what was asked. */
    private static OkHttpClient recordingClient(List<Request> requests, Function<Request, Response> answer)
            throws IOException {
        final OkHttpClient client = mock(OkHttpClient.class);
        when(client.newCall(any())).thenAnswer(invocation -> {
            final Request request = invocation.getArgument(0);
            requests.add(request);
            final Call call = mock(Call.class);
            when(call.execute()).thenReturn(answer.apply(request));
            return call;
        });
        return client;
    }

    private static Response response(Request request, int code, String body) {
        return new Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("status " + code)
                .body(ResponseBody.create(body, null))
                .build();
    }

    /** Metadata reads answer with {@code storedUrl}; deletes succeed. */
    private static Function<Request, Response> projectStoring(String storedUrl) {
        return request -> "GET".equals(request.method())
                ? response(request, 200, "{\"status\":\"success\",\"data\":{\"id\":\"42\",\"url\":\"" + storedUrl + "\"}}")
                : response(request, 200, "{}");
    }

    private static Indexer indexer() {
        final Config config = mock(Config.class);
        when(config.getCustomGptProjectId()).thenReturn("1");
        when(config.getCustomGptApiBaseUrl()).thenReturn(API);
        when(config.getServerName("acme")).thenReturn("https://acme.example");
        final Indexer indexer = mock(Indexer.class);
        when(indexer.getCustomGptConfig()).thenReturn(config);
        return indexer;
    }

    /** Runs removeExistingPage with {@code recordedId} as the page id recorded on the node. */
    private static void removeWithRecordedId(OkHttpClient client, String recordedId) throws Exception {
        final JCRSessionWrapper session = mock(JCRSessionWrapper.class);
        final JCRTemplate template = mock(JCRTemplate.class);
        when(template.doExecuteWithSystemSessionAsUser(any(), any(), any(), any()))
                .thenAnswer(invocation -> {
                    final JCRCallback<?> callback = invocation.getArgument(3);
                    callback.doInJCR(session);
                    return recordedId;
                });
        try (MockedStatic<JCRTemplate> statics = mockStatic(JCRTemplate.class)) {
            statics.when(JCRTemplate::getInstance).thenReturn(template);
            CustomGptIndexerNodeHandler.removeExistingPage(client, indexer(), API, null, NODE, URL, "en");
        }
    }

    private static List<String> methods(List<Request> requests) {
        final List<String> methods = new ArrayList<>();
        for (Request request : requests) {
            methods.add(request.method() + " " + request.url().encodedPath());
        }
        return methods;
    }

    @Test
    public void pageIdsArePositiveIntegers() {
        assertThat(CustomGptIndexerNodeHandler.isValidPageId("42")).isTrue();
        assertThat(CustomGptIndexerNodeHandler.isValidPageId("9876543210")).isTrue();
        assertThat(CustomGptIndexerNodeHandler.isValidPageId("0")).isFalse();
        assertThat(CustomGptIndexerNodeHandler.isValidPageId("-7")).isFalse();
        assertThat(CustomGptIndexerNodeHandler.isValidPageId(" 42")).isFalse();
        assertThat(CustomGptIndexerNodeHandler.isValidPageId("42/metadata")).isFalse();
        assertThat(CustomGptIndexerNodeHandler.isValidPageId("page-42")).isFalse();
        assertThat(CustomGptIndexerNodeHandler.isValidPageId("12345678901234567890")).isFalse();
        assertThat(CustomGptIndexerNodeHandler.isValidPageId("")).isFalse();
        assertThat(CustomGptIndexerNodeHandler.isValidPageId(null)).isFalse();
    }

    @Test
    public void removeExistingPage_replacesThePageStoredUnderTheSiteHost() throws Exception {
        final List<Request> requests = new ArrayList<>();
        final OkHttpClient client = recordingClient(requests, projectStoring("https://ACME.example/home/old-name.html"));

        removeWithRecordedId(client, "42");

        assertThat(methods(requests)).containsExactly("GET /projects/1/pages/42/metadata", "DELETE /projects/1/pages/42");
    }

    @Test
    public void removeExistingPage_keepsAPageStoredUnderAnotherHost() throws Exception {
        final List<Request> requests = new ArrayList<>();
        final OkHttpClient client = recordingClient(requests, projectStoring("https://other.example/news/item.html"));

        assertThatThrownBy(() -> removeWithRecordedId(client, "42"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("another host");
        assertThat(methods(requests)).containsExactly("GET /projects/1/pages/42/metadata");
    }

    @Test
    public void removeExistingPage_onlyUsesPageIdsTheApiCanIssue() throws Exception {
        final List<Request> requests = new ArrayList<>();
        final OkHttpClient client = recordingClient(requests, projectStoring(URL));

        assertThatCode(() -> removeWithRecordedId(client, "42/../../7")).doesNotThrowAnyException();
        assertThat(requests).isEmpty();
    }

    @Test
    public void removeExistingPage_hasNothingToDoWhenThePageIsAlreadyGone() throws Exception {
        final List<Request> requests = new ArrayList<>();
        final OkHttpClient client = recordingClient(requests, request -> response(request, 404, "{}"));

        assertThatCode(() -> removeWithRecordedId(client, "42")).doesNotThrowAnyException();
        assertThat(methods(requests)).containsExactly("GET /projects/1/pages/42/metadata");
    }

    /** Runs the queued removal of page 42, recorded on {@link #NODE}. */
    private static void removeQueuedPage(OkHttpClient client, String pageId) throws Exception {
        final Indexer indexer = indexer();
        final JCRSessionWrapper session = mock(JCRSessionWrapper.class);
        final JCRSiteNode site = mock(JCRSiteNode.class);
        when(site.getSiteKey()).thenReturn("acme");
        when(session.nodeExists("/sites/acme")).thenReturn(true);
        when(session.getNode("/sites/acme")).thenReturn(site);
        when(indexer.getSystemSession()).thenReturn(session);
        when(indexer.getNodePathsToAddOrReIndex()).thenReturn(Collections.emptySet());
        when(indexer.getNodePathsToRemove()).thenReturn(Collections.emptySortedSet());
        when(indexer.getCustomGptPageToRemove()).thenReturn(Collections.singleton(pageId));
        when(indexer.getCustomGptPageOwner(pageId)).thenReturn(NODE);

        CustomGptIndexerNodeHandler.handleNodeToReindex(client, mock(OkHttpClient.class), indexer);
    }

    @Test
    public void queuedRemoval_deletesThePageStoredUnderTheSiteHost() throws Exception {
        final List<Request> requests = new ArrayList<>();
        removeQueuedPage(recordingClient(requests, projectStoring(URL)), "42");

        assertThat(methods(requests)).containsExactly("GET /projects/1/pages/42/metadata", "DELETE /projects/1/pages/42");
    }

    @Test
    public void queuedRemoval_keepsAPageStoredUnderAnotherHost() throws Exception {
        final List<Request> requests = new ArrayList<>();
        removeQueuedPage(recordingClient(requests, projectStoring("https://other.example/news/item.html")), "42");

        assertThat(methods(requests)).containsExactly("GET /projects/1/pages/42/metadata");
    }

    @Test
    public void queuedRemoval_onlyUsesPageIdsTheApiCanIssue() throws Exception {
        final List<Request> requests = new ArrayList<>();
        removeQueuedPage(recordingClient(requests, projectStoring(URL)), "../other/pages/7");

        assertThat(requests).isEmpty();
    }
}
