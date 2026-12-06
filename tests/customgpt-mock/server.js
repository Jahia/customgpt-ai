'use strict';

/**
 * A stand-in for the part of the CustomGPT REST API that the module and the Cypress specs call.
 *
 * Node built-ins only. Two listeners serve the same routes:
 *   - HTTPS (MOCK_HTTPS_PORT, default 8443) for the module, whose API base URL must be https://;
 *   - HTTP (MOCK_HTTP_PORT, default 8080) for the specs and the /__admin endpoints.
 *
 * State lives in memory, keyed by project id. Page ids are positive integers from one counter that a reset
 * does not rewind, so an id recorded in Jahia before a reset never names a page created after it.
 */

const fs = require('fs');
const http = require('http');
const https = require('https');

const HTTP_PORT = Number(process.env.MOCK_HTTP_PORT || 8080);
const HTTPS_PORT = Number(process.env.MOCK_HTTPS_PORT || 8443);
const API_PREFIX = process.env.MOCK_API_PREFIX || '/api/v1';
const KEYSTORE = process.env.MOCK_KEYSTORE || '/customgpt-certs/customgpt-mock.p12';
const KEYSTORE_PASSWORD = process.env.MOCK_KEYSTORE_PASSWORD || 'changeit';
const MAX_BODY_BYTES = 32 * 1024 * 1024;
const PAGE_SIZE = 100;

const projects = new Map();
let lastPageId = 0;
let lastSeq = 0;

const projectState = projectId => {
    if (!projects.has(projectId)) {
        projects.set(projectId, {pages: new Map(), requests: []});
    }

    return projects.get(projectId);
};

const sendJson = (res, status, body, headers = {}) => {
    const text = JSON.stringify(body);
    res.writeHead(status, {'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(text), ...headers});
    res.end(text);
};

const notFound = res => sendJson(res, 404, {status: 'error', data: {code: 404, message: 'Not found'}});

const readBody = req =>
    new Promise((resolve, reject) => {
        const chunks = [];
        let size = 0;
        req.on('data', chunk => {
            size += chunk.length;
            if (size > MAX_BODY_BYTES) {
                reject(new Error('Body too large'));
                req.destroy();
                return;
            }

            chunks.push(chunk);
        });
        req.on('end', () => resolve(Buffer.concat(chunks)));
        req.on('error', reject);
    });

/** Title and URL of a metadata write: a form body (what the module sends) or a JSON body. */
const parseFields = (contentType, body) => {
    const text = body.toString('utf8');
    if ((contentType || '').includes('application/json')) {
        try {
            return JSON.parse(text) || {};
        } catch (e) {
            return {};
        }
    }

    return Object.fromEntries(new URLSearchParams(text));
};

/** The file name of the uploaded part of a multipart body, enough to tell pages apart in the state. */
const uploadedFileName = body => {
    const match = /name="file";\s*filename="([^"]*)"/.exec(body.toString('latin1'));
    return match ? Buffer.from(match[1], 'latin1').toString('utf8') : null;
};

const pageView = page => ({
    id: page.id,
    filename: page.filename,
    url: page.url,
    title: page.title,
    // eslint-disable-next-line camelcase
    is_file: true,
    filesize: page.filesize,
    // eslint-disable-next-line camelcase
    created_at: page.createdAt
});

const metadataView = page => ({id: page.id, title: page.title, url: page.url, description: null, image: null});

const record = (state, req, path, pageId) => {
    lastSeq += 1;
    state.requests.push({
        seq: lastSeq,
        method: req.method,
        path,
        pageId: pageId === undefined ? null : pageId,
        userAgent: req.headers['user-agent'] || null,
        at: new Date().toISOString()
    });
};

const isPageId = value => /^[1-9]\d{0,15}$/.test(value);

/** Routes under /projects/{projectId}. */
const handleProject = async (req, res, projectId, rest, query) => {
    const state = projectState(projectId);
    const path = `/projects/${projectId}${rest}`;

    if (rest === '' && req.method === 'GET') {
        record(state, req, path);
        // eslint-disable-next-line camelcase
        return sendJson(res, 200, {status: 'success', data: {id: Number(projectId) || projectId, project_name: `Project ${projectId}`, shareable_slug: `project-${projectId}`}});
    }

    if (rest === '/sources' && req.method === 'POST') {
        const body = await readBody(req);
        lastPageId += 1;
        const page = {
            id: lastPageId,
            filename: uploadedFileName(body),
            filesize: body.length,
            url: null,
            title: null,
            createdAt: new Date().toISOString()
        };
        state.pages.set(String(page.id), page);
        record(state, req, path, String(page.id));
        return sendJson(res, 201, {status: 'success', data: {id: page.id, pages: [pageView(page)]}});
    }

    if (rest === '/pages' && req.method === 'GET') {
        record(state, req, path);
        const all = [...state.pages.values()].sort((a, b) => a.id - b.id);
        const current = Math.max(1, Number(query.get('page')) || 1);
        const items = all.slice((current - 1) * PAGE_SIZE, current * PAGE_SIZE).map(pageView);
        const lastPage = Math.max(1, Math.ceil(all.length / PAGE_SIZE));
        // eslint-disable-next-line camelcase
        return sendJson(res, 200, {status: 'success', data: {pages: {current_page: current, data: items, last_page: lastPage, per_page: PAGE_SIZE, total: all.length}}});
    }

    const pageMatch = /^\/pages\/([^/]+)(\/metadata)?$/.exec(rest);
    if (!pageMatch) {
        return notFound(res);
    }

    const pageId = decodeURIComponent(pageMatch[1]);
    const isMetadata = Boolean(pageMatch[2]);
    record(state, req, path, pageId);
    const page = isPageId(pageId) ? state.pages.get(pageId) : undefined;

    if (!isMetadata && req.method === 'GET') {
        return page ? sendJson(res, 200, {status: 'success', data: pageView(page)}) : notFound(res);
    }

    if (!isMetadata && req.method === 'DELETE') {
        if (!page) {
            // The status the hosted API answers for a page id it does not hold.
            return sendJson(res, 403, {message: 'This action is unauthorized.'});
        }

        state.pages.delete(pageId);
        return sendJson(res, 200, {status: 'success', data: {deleted: true}});
    }

    if (isMetadata && req.method === 'GET') {
        return page ? sendJson(res, 200, {status: 'success', data: metadataView(page)}) : notFound(res);
    }

    if (isMetadata && req.method === 'PUT') {
        const fields = parseFields(req.headers['content-type'], await readBody(req));
        if (!page) {
            return notFound(res);
        }

        page.title = fields.title === undefined ? page.title : fields.title;
        page.url = fields.url === undefined ? page.url : fields.url;
        return sendJson(res, 200, {status: 'success', data: metadataView(page)});
    }

    return sendJson(res, 405, {status: 'error', data: {code: 405, message: 'Method not allowed'}});
};

/** Routes under /__admin, for the specs to read and reset what the module sent. */
const handleAdmin = (req, res, rest, query) => {
    if (rest === '/health' && req.method === 'GET') {
        return sendJson(res, 200, {status: 'ok'});
    }

    const projectMatch = /^\/projects\/([^/]+)$/.exec(rest);
    if (projectMatch && req.method === 'GET') {
        const state = projectState(decodeURIComponent(projectMatch[1]));
        const since = Number(query.get('since')) || 0;
        return sendJson(res, 200, {
            pages: [...state.pages.values()].sort((a, b) => a.id - b.id).map(pageView),
            requests: state.requests.filter(r => r.seq > since),
            lastSeq
        });
    }

    if (rest === '/reset' && req.method === 'POST') {
        const projectId = query.get('projectId');
        if (projectId) {
            projects.delete(projectId);
        } else {
            projects.clear();
        }

        return sendJson(res, 200, {status: 'ok', lastSeq});
    }

    return notFound(res);
};

const hasBearer = req => /^Bearer\s+\S+/.test(req.headers.authorization || '');

const handle = async (req, res) => {
    const url = new URL(req.url, 'http://mock');
    const path = url.pathname.replace(/\/+$/, '');

    if (path.startsWith('/__admin')) {
        return handleAdmin(req, res, path.slice('/__admin'.length), url.searchParams);
    }

    if (!path.startsWith(API_PREFIX)) {
        return notFound(res);
    }

    if (!hasBearer(req)) {
        // The module's client adds the token when challenged, so answer the way the hosted API does.
        return sendJson(res, 401, {message: 'Unauthenticated.'}, {'WWW-Authenticate': 'Bearer'});
    }

    const rest = path.slice(API_PREFIX.length);
    if (rest === '/limits/usage' && req.method === 'GET') {
        // eslint-disable-next-line camelcase
        return sendJson(res, 200, {status: 'success', data: {max_queries: 1000, current_queries: 0}});
    }

    const projectMatch = /^\/projects\/([^/]+)(.*)$/.exec(rest);
    if (!projectMatch) {
        return notFound(res);
    }

    return handleProject(req, res, decodeURIComponent(projectMatch[1]), projectMatch[2], url.searchParams);
};

const listener = (req, res) => {
    // One line per request on stdout, for `docker logs customgpt-mock`. Health checks are left out.
    res.on('finish', () => {
        if (!req.url.startsWith('/__admin/health')) {
            console.log('%s %s %s %d', new Date().toISOString(), req.method, req.url, res.statusCode);
        }
    });
    handle(req, res).catch(error => {
        console.error('%s %s failed: %s', req.method, req.url, error.message);
        if (!res.headersSent) {
            sendJson(res, 500, {status: 'error', data: {code: 500, message: 'Mock error'}});
        }
    });
};

http.createServer(listener).listen(HTTP_PORT, () => console.log(`CustomGPT mock: http on ${HTTP_PORT}`));

if (fs.existsSync(KEYSTORE)) {
    const options = {pfx: fs.readFileSync(KEYSTORE), passphrase: KEYSTORE_PASSWORD};
    https.createServer(options, listener).listen(HTTPS_PORT, () => console.log(`CustomGPT mock: https on ${HTTPS_PORT}`));
} else {
    console.error(`CustomGPT mock: no keystore at ${KEYSTORE}, serving http only`);
}
