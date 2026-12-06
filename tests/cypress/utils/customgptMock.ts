/**
 * Reads the state of the harness CustomGPT mock (tests/customgpt-mock): the pages of a project and the API
 * requests the module sent for it. Empty CUSTOMGPT_MOCK_URL means the run uses the hosted service.
 */
export interface MockPage {
    id: number;
    url: string | null;
    title: string | null;
    filename: string | null;
}

export interface MockRequest {
    seq: number;
    method: string;
    path: string;
    pageId: string | null;
}

export interface MockProjectState {
    pages: MockPage[];
    requests: MockRequest[];
    lastSeq: number;
}

export const mockUrl = (): string => (Cypress.env('CUSTOMGPT_MOCK_URL') as string) || '';

const projectId = (): string => Cypress.env('CUSTOMGPT_PROJECT_ID') as string;

/** The project's pages, and the requests received after `since` (a `lastSeq` read earlier). */
export const readMockProject = (since = 0): Cypress.Chainable<MockProjectState> =>
    cy
        .request({url: `${mockUrl()}/__admin/projects/${encodeURIComponent(projectId())}?since=${since}`, log: false})
        .its('body');

export const findPage = (state: MockProjectState, pageId: string | number): MockPage | undefined =>
    state.pages.find(page => String(page.id) === String(pageId));

export const requestsFor = (state: MockProjectState, method: string, pageId: string | number): MockRequest[] =>
    state.requests.filter(request => request.method === method && request.pageId === String(pageId));

export const metadataReadsOf = (state: MockProjectState, pageId: string | number): MockRequest[] =>
    requestsFor(state, 'GET', pageId).filter(request => request.path.endsWith('/metadata'));

export const deletes = (state: MockProjectState): MockRequest[] =>
    state.requests.filter(request => request.method === 'DELETE');

export const pagesWithUrlContaining = (state: MockProjectState, fragment: string): MockPage[] =>
    state.pages.filter(page => (page.url || '').includes(fragment));

/**
 * Waits until the mock has received no request for `quietMs`, so that every indexation the module queued has
 * finished before a spec counts pages.
 */
export const waitForMockQuiet = (quietMs = 5000, timeout = 60000): void => {
    let previousSeq = -1;
    cy.waitUntil(
        () =>
            readMockProject().then(state => {
                const quiet = state.lastSeq === previousSeq;
                previousSeq = state.lastSeq;
                return quiet;
            }),
        {timeout, interval: quietMs, errorMsg: 'The CustomGPT mock kept receiving requests'}
    );
};
