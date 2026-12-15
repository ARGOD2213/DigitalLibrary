import axios from 'axios';
import api from '../api/axios';

// These tests never touch the network. Each axios instance gets a fake "adapter":
// the function axios calls to actually send a request. The fake one records the
// request and answers with whatever the test decides.

const sentRequests = [];
let refreshCalls = 0;

function okResponse(config, data) {
  return Promise.resolve({ data, status: 200, statusText: 'OK', headers: {}, config });
}

function unauthorizedError(config) {
  const error = new Error('Request failed with status code 401');
  error.config = config;
  error.response = { status: 401, data: {}, headers: {}, config };
  return Promise.reject(error);
}

// Fake backend for the "api" instance: a request carrying the old (expired) token
// gets 401, a request carrying the new token succeeds.
function fakeApiAdapter(config) {
  sentRequests.push({ url: config.url, authorization: config.headers.Authorization });
  if (config.headers.Authorization === 'Bearer expired-token') {
    return unauthorizedError(config);
  }
  return okResponse(config, { ok: true });
}

// Fake backend for the plain axios.post('/auth/refresh') call made inside the interceptor.
function fakeRefreshAdapter(config) {
  refreshCalls += 1;
  return okResponse(config, { data: { accessToken: 'new-token', refreshToken: 'new-refresh' } });
}

beforeEach(() => {
  sentRequests.length = 0;
  refreshCalls = 0;
  localStorage.clear();
  delete api.defaults.headers.common.Authorization;
  api.defaults.adapter = fakeApiAdapter;
  axios.defaults.adapter = fakeRefreshAdapter;
});

test('attaches the stored access token as a Bearer header', async () => {
  localStorage.setItem('accessToken', 'abc123');

  await api.get('/books');

  expect(sentRequests).toHaveLength(1);
  expect(sentRequests[0].authorization).toBe('Bearer abc123');
});

test('sends no Authorization header when nobody is logged in', async () => {
  await api.get('/books');

  expect(sentRequests[0].authorization).toBeUndefined();
});

test('on 401 it refreshes once, saves the new tokens and retries the request', async () => {
  localStorage.setItem('accessToken', 'expired-token');
  localStorage.setItem('refreshToken', 'old-refresh');

  const response = await api.get('/users/me');

  expect(response.data).toEqual({ ok: true });
  expect(refreshCalls).toBe(1);
  expect(localStorage.getItem('accessToken')).toBe('new-token');
  expect(localStorage.getItem('refreshToken')).toBe('new-refresh');
  // First attempt with the expired token, then the retry with the new one.
  expect(sentRequests.map((request) => request.authorization)).toEqual([
    'Bearer expired-token',
    'Bearer new-token',
  ]);
});

test('two requests that fail with 401 at the same time share a single refresh call', async () => {
  localStorage.setItem('accessToken', 'expired-token');
  localStorage.setItem('refreshToken', 'old-refresh');

  const [first, second] = await Promise.all([api.get('/a'), api.get('/b')]);

  expect(first.status).toBe(200);
  expect(second.status).toBe(200);
  expect(refreshCalls).toBe(1);
});
