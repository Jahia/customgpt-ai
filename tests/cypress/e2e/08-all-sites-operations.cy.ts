import {DocumentNode} from 'graphql';
import {createUser, deleteUser, grantRoles} from '@jahia/cypress';

/**
 * Operations that act on every indexed site at once: a full re-index, a save that schedules an immediate
 * re-index, and a change of the CustomGPT API base URL.
 *
 * They follow the same rule as the same operations on one site: the caller administers every indexed site.
 * A user who holds only the module role still manages the ordinary settings, such as the token and the
 * project id, and saves the form with the API base URL it already shows.
 *
 * Every save here keeps dryRun on, so no re-index started by this spec sends anything to CustomGPT.
 */
describe('CustomGPT.ai — operations on every indexed site', () => {
    const ROLE_NAME = 'customgpt-ai-administrator';
    const MODULE_ADMIN = 'cgptSettingsManager';
    const PASSWORD = 'CgptScope7PwdTest';
    const ERR_OPERATION_FAILED = 'The CustomGPT operation could not be completed';
    const OTHER_API_BASE_URL = 'https://customgpt.example.com/api/v1';

    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const getSettings: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/query/getSettings.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const saveSettings: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/saveSettings.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const addSite: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/addSite.graphql');
    // eslint-disable-next-line @typescript-eslint/no-var-requires
    const startIndex: DocumentNode = require('graphql-tag/loader!../fixtures/graphql/mutation/startIndex.graphql');

    const siteKey = () => Cypress.env('JAHIA_SITE_KEY') as string;

    interface Settings {
        projectId: string;
        token: string;
        apiBaseUrl: string;
        dryRun: boolean;
    }

    interface Outcome<T> {
        data?: T;
        graphQLErrors?: Array<{message: string}>;
        errors?: Array<{message: string}>;
    }

    const errorsOf = (result: Outcome<unknown>) => result?.graphQLErrors ?? result?.errors ?? [];
    const messagesOf = (result: Outcome<unknown>) => errorsOf(result).map(e => e.message).join(' ');

    // Captured before the spec changes anything, and written back by after().
    let initial: Settings;

    const asModuleAdmin = () => cy.apolloClient({username: MODULE_ADMIN, password: PASSWORD});
    const asServerAdmin = () => cy.apolloClient();

    const readSettings = () => {
        asServerAdmin();
        return cy
            .apollo({query: getSettings})
            .then((result: Outcome<{admin: {customGpt: {settings: Settings}}}>) => result.data.admin.customGpt.settings);
    };

    const save = (variables: Record<string, unknown>) =>
        cy.apollo({mutation: saveSettings, variables: {dryRun: true, ...variables}});

    const expectSaved = (result: Outcome<{admin: {customGpt: {saveSettings: boolean}}}>) => {
        expect(errorsOf(result), messagesOf(result)).to.have.length(0);
        expect(result.data.admin.customGpt.saveSettings).to.eq(true);
    };

    const expectStandardError = (result: Outcome<{admin?: {customGpt?: {saveSettings?: boolean}}}>) => {
        expect(result?.data?.admin?.customGpt?.saveSettings, 'saveSettings result').to.not.eq(true);
        expect(messagesOf(result)).to.contain(ERR_OPERATION_FAILED);
    };

    before(() => {
        cy.login();
        asServerAdmin();
        // One indexed site at least, so "every indexed site" is never an empty list.
        cy.apollo({mutation: addSite, variables: {siteKey: siteKey()}});
        save({scheduleJobASAP: false});
        readSettings().then(settings => {
            initial = settings;
        });

        deleteUser(MODULE_ADMIN);
        createUser(MODULE_ADMIN, PASSWORD);
        grantRoles('/', [ROLE_NAME], MODULE_ADMIN, 'USER');
    });

    after(() => {
        asServerAdmin();
        cy.login();
        cy.then(() => {
            save({
                scheduleJobASAP: false,
                projectId: initial?.projectId ?? '',
                apiBaseUrl: initial?.apiBaseUrl ?? '',
                // The token is masked on read; restore the one the suite runs with.
                token: Cypress.env('CUSTOMGPT_TOKEN')
            });
        });
        deleteUser(MODULE_ADMIN);
    });

    describe('as a user with only the CustomGPT.ai administrator role', () => {
        it('gets an error when re-indexing every site at once', () => {
            asModuleAdmin();
            cy.apollo({mutation: startIndex, variables: {siteKeys: null, force: false}}).then(
                (result: Outcome<{admin?: {customGpt?: {startIndex?: unknown}}}>) => {
                    expect(result?.data?.admin?.customGpt?.startIndex, 'startIndex result').to.not.exist;
                    expect(errorsOf(result), 'errors').to.have.length.greaterThan(0);
                }
            );
        });

        it('gets the standard error, and nothing is saved, when the save asks for an immediate re-index', () => {
            asModuleAdmin();
            save({scheduleJobASAP: true, projectId: 'team-project-immediate'}).then(expectStandardError);
            readSettings().its('projectId').should('eq', initial.projectId);
        });

        it('gets the standard error, and the API base URL stays, when the save sets another API base URL', () => {
            asModuleAdmin();
            save({scheduleJobASAP: false, apiBaseUrl: OTHER_API_BASE_URL}).then(expectStandardError);
            readSettings().its('apiBaseUrl').should('eq', initial.apiBaseUrl);
        });

        it('saves the token and the project id', () => {
            asModuleAdmin();
            save({scheduleJobASAP: false, projectId: 'team-project-42', token: 'team-token-42'}).then(expectSaved);
            readSettings().should(settings => {
                expect(settings.projectId).to.eq('team-project-42');
                expect(settings.token).to.eq('********');
            });
        });

        it('saves the form when it carries the API base URL already shown', () => {
            asModuleAdmin();
            cy.then(() =>
                save({scheduleJobASAP: false, projectId: 'team-project-43', apiBaseUrl: initial.apiBaseUrl})
            ).then(expectSaved);
            readSettings().should(settings => {
                expect(settings.projectId).to.eq('team-project-43');
                expect(settings.apiBaseUrl).to.eq(initial.apiBaseUrl);
            });
        });
    });

    describe('as a server administrator', () => {
        it('re-indexes every site at once', () => {
            asServerAdmin();
            cy.apollo({mutation: startIndex, variables: {siteKeys: null, force: false}}).then(
                (result: Outcome<{admin: {customGpt: {startIndex: {jobs: unknown[]}}}}>) => {
                    expect(errorsOf(result), messagesOf(result)).to.have.length(0);
                    expect(result.data.admin.customGpt.startIndex.jobs).to.be.an('array');
                }
            );
        });

        it('saves settings that ask for an immediate re-index', () => {
            asServerAdmin();
            save({scheduleJobASAP: true, projectId: 'admin-project-immediate'}).then(expectSaved);
            readSettings().its('projectId').should('eq', 'admin-project-immediate');
        });

        it('saves another API base URL', () => {
            asServerAdmin();
            save({scheduleJobASAP: false, apiBaseUrl: OTHER_API_BASE_URL}).then(expectSaved);
            readSettings().its('apiBaseUrl').should('eq', OTHER_API_BASE_URL);
        });
    });
});
