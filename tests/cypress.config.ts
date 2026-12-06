import {defineConfig} from 'cypress';
import fs from 'fs';

// The in-memory CustomGPT service of docker-compose.yml (tests/customgpt-mock). The module only accepts an
// https:// API base URL, so it calls the mock on 8443; the specs read pages and the /__admin state on 8080.
const MOCK_API_BASE_URL = 'https://customgpt-mock:8443/api/v1';
const MOCK_URL = 'http://customgpt-mock:8080';
const MOCK_PROJECT_ID = '41001';
const MOCK_TOKEN = 'harness-token';
const HOSTED_API_BASE_URL = 'https://app.customgpt.ai/api/v1';

// A project id and a token select the hosted service, with CUSTOMGPT_API_BASE_URL. Without them the suite
// runs against the mock, whatever CUSTOMGPT_API_BASE_URL says.
const usesHostedService = Boolean(process.env.CUSTOMGPT_PROJECT_ID && process.env.CUSTOMGPT_TOKEN);
const apiBaseUrl = usesHostedService ? process.env.CUSTOMGPT_API_BASE_URL || HOSTED_API_BASE_URL : MOCK_API_BASE_URL;
const mockUrl = usesHostedService ? '' : process.env.CUSTOMGPT_MOCK_URL || MOCK_URL;

export default defineConfig({
    defaultCommandTimeout: 10000,
    reporter: 'cypress-multi-reporters',
    reporterOptions: {
        configFile: 'reporter-config.json'
    },
    screenshotsFolder: './results/screenshots',
    video: true,
    videosFolder: './results/videos',
    viewportWidth: 1366,
    viewportHeight: 768,
    watchForFileChanges: false,
    e2e: {
        setupNodeEvents(on, config) {
            // Delete videos for tests that did not fail
            on(
                'after:spec',
                (spec: Cypress.Spec, results: CypressCommandLine.RunResult) => {
                    if (results && results.video) {
                        const failures = results.tests.some(test =>
                            test.attempts.some(attempt => attempt.state === 'failed')
                        );
                        if (!failures) {
                            fs.unlinkSync(results.video);
                        }
                    }
                }
            );
            // eslint-disable-next-line @typescript-eslint/no-var-requires
            return require('./cypress/plugins/index.js')(on, config);
        },
        excludeSpecPattern: '*.ignore.ts',
        baseUrl: 'http://localhost:8080'
    },
    env: {
        CUSTOMGPT_PROJECT_ID: usesHostedService ? process.env.CUSTOMGPT_PROJECT_ID : MOCK_PROJECT_ID,
        CUSTOMGPT_TOKEN: usesHostedService ? process.env.CUSTOMGPT_TOKEN : MOCK_TOKEN,
        // The API base URL saved in the module settings.
        CUSTOMGPT_API_BASE_URL: apiBaseUrl,
        // Where the specs read CustomGPT pages from: the same service, reachable from the Cypress container.
        CUSTOMGPT_API_URL: process.env.CUSTOMGPT_API_URL || (mockUrl ? `${mockUrl}/api/v1` : apiBaseUrl),
        // The mock's /__admin endpoints; empty against the hosted service.
        CUSTOMGPT_MOCK_URL: mockUrl,
        JAHIA_SITE_KEY: process.env.JAHIA_SITE_KEY || 'digitall'
    }
});
