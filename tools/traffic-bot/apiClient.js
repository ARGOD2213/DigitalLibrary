// apiClient.js — every HTTP call the bot makes goes through here, so every
// call is timed and recorded into Stats uniformly. Journeys never call
// axios directly.

import axios from 'axios';

export class ApiClient {
  /**
   * @param {object} opts
   * @param {string} opts.baseURL
   * @param {import('./stats.js').Stats} opts.stats
   * @param {string} [opts.token] bearer token, if this client is authenticated
   */
  constructor({ baseURL, stats, token }) {
    this.stats = stats;
    this.token = token;
    this.http = axios.create({
      baseURL,
      timeout: 10000,
      validateStatus: () => true, // we record 4xx/5xx as data, not exceptions
      headers: token ? { Authorization: `Bearer ${token}` } : {},
    });
  }

  /** Returns a new ApiClient sharing the same baseURL/stats but with a token. */
  withToken(token) {
    return new ApiClient({ baseURL: this.http.defaults.baseURL, stats: this.stats, token });
  }

  /**
   * @param {'GET'|'POST'|'PUT'|'DELETE'} method
   * @param {string} path e.g. '/api/books'
   * @param {string} statsLabel e.g. 'GET /api/books' (use {id} placeholders, not real IDs)
   * @param {object} [body]
   */
  async request(method, path, statsLabel, body) {
    const start = Date.now();
    let response;
    try {
      response = await this.http.request({ method, url: path, data: body });
    } catch (err) {
      // Network-level failure (connection refused, timeout) — not an HTTP status.
      this.stats.record({ endpoint: statsLabel, durationMs: Date.now() - start, ok: false });
      throw err;
    }
    const durationMs = Date.now() - start;
    const ok = response.status >= 200 && response.status < 300;
    this.stats.record({ endpoint: statsLabel, durationMs, ok });
    if (!ok) {
      const err = new Error(`${statsLabel} -> HTTP ${response.status}`);
      err.status = response.status;
      err.body = response.data;
      throw err;
    }
    return response.data;
  }

  async register({ username, fullName, email, password }) {
    return this.request('POST', '/api/auth/register', 'POST /api/auth/register', {
      username, fullName, email, password,
    });
  }

  async login({ email, password }) {
    return this.request('POST', '/api/auth/login', 'POST /api/auth/login', { email, password });
  }
}
