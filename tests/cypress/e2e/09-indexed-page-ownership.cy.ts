import {DocumentNode} from 'graphql';
import {createSite, createUser, deleteSite, deleteUser, grantRoles} from '@jahia/cypress';
import {awaitNoPendingSiteIndexation, configureIndexer, INDEXER_USER} from '../utils/indexer';
import {
    findPage,
    MockProjectState,
    metadataReadsOf,
    mockUrl,
    readMockProject,
    requestsFor
} from '../utils/customgptMock';

/**
 * Each node's recorded CustomGPT page id belongs to the site the node is in.
 *
 * Two sites are indexed under two host names. A node of one site that records the page id of the other
 * site's page leaves that page in place, when it is republished and when it is deleted. A recorded value that
 * is not a page id is not sent to CustomGPT. A node's own page is replaced as usual on republication.
 *
 * Reads what the module sent from the harness mock, so it runs only against the mock.
 */
describe('CustomGPT.ai — recorded page ids and the site they belong to', function () {
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const saveSettings: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/saveSettings.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const addSite: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/addSite.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const addSitemapMixin: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/addSitemapMixin.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const setNodeProperty: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/setNodeProperty.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const setNodePropertyValues: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/setNodePropertyValues.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const createPage: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/createPage.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const deletePage: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/deletePage.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const markForDeletion: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/markForDeletion.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const publishNode: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/publishNode.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const startNodeIndex: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/startNodeIndex.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const getNodeStatus: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/query/getNodeStatus.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const getLiveNodeStatus: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/query/getLiveNodeStatus.graphql');

    // Site A is the suite's site; site B is created here. Both host names resolve inside the Jahia container
    // (docker-compose extra_hosts), and each site is indexed under its own one.
    const siteA = () => Cypress.env('JAHIA_SITE_KEY') as string;
    const SITE_B = 'cgpt-second-site';
    const HOST_A = 'http://jahia.localhost:8080';
    const HOST_B = 'http://override.jahia.localhost:8080';

    const EDITOR = 'cgptSiteEditor';
    const EDITOR_PASSWORD = 'CgptEditor4Pwd';

    const A_PAGE = 'cypress-team-page';
    const A_SECOND_PAGE = 'cypress-contact-page';
    const B_PAGE = 'cypress-partner-page';
    const pathInA = (name: string) => `/sites/${siteA()}/home/${name}`;
    const pathInB = (name: string) => `/sites/${SITE_B}/home/${name}`;

    // A value an editor could type in the field: a page name rather than a number.
    const PLAIN_TEXT_VALUE = 'about-us';

    const recorded = {pageA: '', urlA: '', pageB: '', secondPageA: ''};

    const asRoot = () => cy.apolloClient();

    const pageIdOf = (path: string): Cypress.Chainable<string> =>
        cy
            .apollo({query: getNodeStatus, variables: {path: `${path}/customgptIndex`}})
            .then(result => (result.data?.jcr?.nodeByPath?.property?.value as string) || '');

    /** The page id the module recorded in live, which an editor cannot write and which a deletion reads. */
    const livePageIdOf = (path: string): Cypress.Chainable<string> =>
        cy
            .apollo({query: getLiveNodeStatus, variables: {path: `${path}/customgptIndex`}})
            .then(result => (result.data?.jcr?.nodeByPath?.property?.value as string) || '');

    const escapeForPattern = (text: string) => text.replace(/[.*+?^$()|[\]\\{}]/g, '\\$&');
    const urlPattern = (host: string, pageName: string) => new RegExp(`^${escapeForPattern(host)}/.*${pageName}`);

    const isStoredUnder = (state: MockProjectState, pageId: string, host: string) =>
        Boolean(findPage(state, pageId)?.url?.startsWith(`${host}/`));

    /**
     * Asks for the node to be indexed until its recorded page id passes `isAccepted`, then returns that id once
     * two reads a poll apart agree, so that no index run still in flight changes it afterwards.
     *
     * The request is sent only while the id is not accepted: one sent while a run is in flight is coalesced,
     * and one sent after the run would replace the page again.
     */
    const indexUntil = (
        path: string,
        isAccepted: (pageId: string, state: MockProjectState) => boolean,
        errorMsg: string
    ): Cypress.Chainable<string> => {
        const seen = {pageId: '', previous: ''};
        cy.waitUntil(
            () =>
                pageIdOf(path).then(pageId =>
                    readMockProject().then(state => {
                        if (!isAccepted(pageId, state)) {
                            seen.previous = '';
                            return cy.apollo({mutation: startNodeIndex, variables: {nodePaths: [path]}}).then(() => false);
                        }

                        const isSettled = pageId === seen.previous;
                        seen.previous = pageId;
                        seen.pageId = pageId;
                        return isSettled;
                    })
                ),
            {timeout: 120000, interval: 4000, errorMsg}
        );
        return cy.wrap(seen).its('pageId');
    };

    const indexUnderHost = (path: string, host: string): Cypress.Chainable<string> =>
        indexUntil(
            path,
            (pageId, state) => pageId !== '' && isStoredUnder(state, pageId, host),
            `${path} never got a CustomGPT page under ${host}`
        );

    /** Writes the recorded page id of a node the way an editor of its site can, through the GraphQL API. */
    const recordPageIdAsEditor = (path: string, value: string) => {
        cy.apolloClient({username: EDITOR, password: EDITOR_PASSWORD});
        cy.apollo({
            mutation: setNodeProperty,
            variables: {pathOrId: `${path}/customgptIndex`, propertyName: 'customGptPageId', propertyValue: value}
        }).then((result: {errors?: readonly unknown[]; graphQLErrors?: readonly unknown[]}) => {
            expect(result.errors ?? result.graphQLErrors ?? [], 'errors of the editor write').to.have.length(0);
        });
        asRoot();
        pageIdOf(path).should('eq', value);
    };

    const publish = (path: string) =>
        cy.apollo({
            mutation: publishNode,
            variables: {pathOrId: path, languages: ['en'], publishSubNodes: true, includeSubTree: true}
        });

    const indexSite = (siteKey: string, host: string) => {
        const sitePath = `/sites/${siteKey}`;
        cy.apollo({mutation: setNodePropertyValues, variables: {pathOrId: sitePath, propertyName: 'j:languages', propertyValues: ['en']}});
        cy.apollo({mutation: addSitemapMixin, variables: {pathOrId: sitePath, mixins: ['jseomix:sitemap']}});
        cy.apollo({mutation: setNodeProperty, variables: {pathOrId: sitePath, propertyName: 'sitemapIndexURL', propertyValue: host}});
        cy.apollo({mutation: addSite, variables: {siteKey}});
    };

    before(function () {
        if (!mockUrl()) {
            this.skip();
        }

        cy.login();
        asRoot();
        // In a dry run until no site indexation requested earlier is left: the tests below count the calls
        // made for each page, and a site-wide run would replace every page of site A between them.
        cy.apollo({mutation: saveSettings, variables: {dryRun: true, scheduleJobASAP: false}});
        awaitNoPendingSiteIndexation();

        deleteSite(SITE_B);
        createSite(SITE_B, {templateSet: 'dx-base-demo-templates', serverName: 'cgpt-second-site.localhost', locale: 'en', languages: 'en'});
        indexSite(siteA(), HOST_A);
        indexSite(SITE_B, HOST_B);

        configureIndexer(siteA(), saveSettings, {scheduleJobASAP: false});
        grantRoles(`/sites/${SITE_B}`, ['reader'], INDEXER_USER, 'USER');

        deleteUser(EDITOR);
        createUser(EDITOR, EDITOR_PASSWORD);
        grantRoles(`/sites/${SITE_B}`, ['editor'], EDITOR, 'USER');
        grantRoles(`/sites/${siteA()}`, ['editor'], EDITOR, 'USER');

        [A_PAGE, A_SECOND_PAGE].forEach(name => {
            cy.apollo({mutation: deletePage, variables: {path: pathInA(name)}});
            cy.apollo({mutation: createPage, variables: {parentPathOrId: `/sites/${siteA()}/home`, name}});
            publish(pathInA(name));
        });
        cy.apollo({mutation: createPage, variables: {parentPathOrId: `/sites/${SITE_B}/home`, name: B_PAGE}});
        publish(`/sites/${SITE_B}`);

        indexUnderHost(pathInA(A_PAGE), HOST_A).then(pageId => {
            recorded.pageA = pageId;
        });
        indexUnderHost(pathInA(A_SECOND_PAGE), HOST_A).then(pageId => {
            recorded.secondPageA = pageId;
        });
        indexUnderHost(pathInB(B_PAGE), HOST_B).then(pageId => {
            recorded.pageB = pageId;
        });
        readMockProject().then(state => {
            recorded.urlA = findPage(state, recorded.pageA)?.url ?? '';
        });
    });

    after(() => {
        if (!mockUrl()) {
            return;
        }

        asRoot();
        deleteUser(EDITOR);
        deleteSite(SITE_B);
        [A_PAGE, A_SECOND_PAGE].forEach(name => cy.apollo({mutation: deletePage, variables: {path: pathInA(name)}}));
        cy.apollo({mutation: saveSettings, variables: {dryRun: true, scheduleJobASAP: false}});
    });

    it('stores each page under the host name of its own site', () => {
        readMockProject().then(state => {
            expect(findPage(state, recorded.pageA)?.url).to.match(urlPattern(HOST_A, A_PAGE));
            expect(findPage(state, recorded.pageB)?.url).to.match(urlPattern(HOST_B, B_PAGE));
        });
    });

    it('leaves another site\'s indexed page in place when a page that records its id is republished', () => {
        recordPageIdAsEditor(pathInB(B_PAGE), recorded.pageA);

        readMockProject().its('lastSeq').then(since => {
            publish(pathInB(B_PAGE));
            // Two reads of the page's metadata mean the first index run of the node is over.
            cy.waitUntil(
                () => {
                    cy.apollo({mutation: startNodeIndex, variables: {nodePaths: [pathInB(B_PAGE)]}});
                    return readMockProject(since).then(
                        state =>
                            metadataReadsOf(state, recorded.pageA).length >= 2 ||
                            requestsFor(state, 'DELETE', recorded.pageA).length > 0
                    );
                },
                {timeout: 120000, interval: 3000, errorMsg: 'The node of site B was never indexed again'}
            );

            readMockProject(since).then(state => {
                expect(requestsFor(state, 'DELETE', recorded.pageA), 'deletes of the page of site A').to.have.length(0);
                expect(findPage(state, recorded.pageA)?.url, 'page of site A').to.eq(recorded.urlA);
            });
        });

        // No page was added for the node in place of the one it names.
        pageIdOf(pathInB(B_PAGE)).should('eq', recorded.pageA);
    });

    it('removes the node\'s own page and leaves another site\'s page in place when a page that records its id is deleted', () => {
        pageIdOf(pathInB(B_PAGE)).should('eq', recorded.pageA);
        // The editor changed the edit record only: live still records the page the module added for the node.
        livePageIdOf(pathInB(B_PAGE)).should('eq', recorded.pageB);

        readMockProject().its('lastSeq').then(since => {
            cy.apollo({mutation: markForDeletion, variables: {pathOrId: pathInB(B_PAGE)}});
            publish(pathInB(B_PAGE));

            cy.waitUntil(
                () => readMockProject(since).then(state => requestsFor(state, 'DELETE', recorded.pageB).length > 0),
                {timeout: 120000, interval: 2000, errorMsg: 'The page of the deleted node of site B was never removed'}
            );

            readMockProject(since).then(state => {
                expect(findPage(state, recorded.pageB), 'page of the deleted node').to.be.undefined;
                expect(requestsFor(state, 'DELETE', recorded.pageA), 'deletes of the page of site A').to.have.length(0);
                expect(findPage(state, recorded.pageA)?.url, 'page of site A').to.eq(recorded.urlA);
            });
        });
    });

    it('indexes a page whose recorded value is not a page id as a new page, and sends no delete for it', () => {
        const path = pathInA(A_SECOND_PAGE);
        recordPageIdAsEditor(path, PLAIN_TEXT_VALUE);

        readMockProject().its('lastSeq').then(since => {
            indexUntil(
                path,
                (pageId, state) => /^[1-9]\d*$/.test(pageId) && isStoredUnder(state, pageId, HOST_A),
                'The page was never indexed again'
            );

            readMockProject(since).then(state => {
                const touched = state.requests.filter(request => request.pageId === PLAIN_TEXT_VALUE);
                expect(touched, 'CustomGPT calls naming the recorded value').to.have.length(0);
                expect(requestsFor(state, 'DELETE', recorded.secondPageA), 'deletes of the page indexed before').to.have.length(0);
                expect(findPage(state, recorded.secondPageA), 'the page indexed before').to.exist;
            });
        });

        pageIdOf(path).should('not.eq', recorded.secondPageA).and('not.eq', PLAIN_TEXT_VALUE);
    });

    it('replaces the page of a node of the same site when it is republished', () => {
        const path = pathInA(A_PAGE);

        readMockProject().its('lastSeq').then(since => {
            publish(path);
            indexUntil(
                path,
                (pageId, state) => pageId !== '' && pageId !== recorded.pageA && isStoredUnder(state, pageId, HOST_A),
                'The page of site A was never replaced'
            );

            readMockProject(since).then(state => {
                expect(requestsFor(state, 'DELETE', recorded.pageA), 'deletes of the previous page').to.have.length(1);
                expect(findPage(state, recorded.pageA), 'previous page').to.be.undefined;
            });
        });

        pageIdOf(path).then(pageId => {
            readMockProject().then(state => {
                expect(findPage(state, pageId)?.url).to.match(urlPattern(HOST_A, A_PAGE));
            });
        });
    });
});
