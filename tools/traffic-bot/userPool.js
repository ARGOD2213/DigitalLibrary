// userPool.js — manages virtual reader/vendor identities. Registration and
// login go through the ApiClient passed in; this module owns *which* user
// a worker should use next, not how HTTP calls are made.

import { faker } from '@faker-js/faker';

/**
 * Decide whether to register a brand-new user or reuse one from the pool.
 * Reuse probability rises linearly with how full the pool is, so early runs
 * grow the pool quickly and later runs are dominated by returning-user logins.
 * @param {{poolSize: number, poolCap: number, random?: () => number}} args
 */
export function shouldCreateNewUser({ poolSize, poolCap, random = Math.random }) {
  if (poolSize <= 0) return true;
  if (poolSize >= poolCap) return false;
  const fillRatio = poolSize / poolCap;
  // At fillRatio=0, always create (createChance=1). At fillRatio=1, never (createChance=0).
  const createChance = 1 - fillRatio;
  return random() < createChance;
}

export class UserPool {
  /**
   * @param {object} opts
   * @param {(baseUrl: string) => import('./apiClient.js').ApiClient} opts.makeClient
   * @param {string} opts.baseUrl
   * @param {number} opts.poolCap
   * @param {import('./stats.js').Stats} opts.stats used only to record newly
   *   created users via recordEntity('users') — reused/logged-in users don't
   *   count again.
   */
  constructor({ makeClient, baseUrl, poolCap, stats }) {
    this.makeClient = makeClient;
    this.baseUrl = baseUrl;
    this.poolCap = poolCap;
    this.stats = stats;
    /** @type {{email: string, password: string, client: import('./apiClient.js').ApiClient}[]} */
    this.readers = [];
    /** @type {{email: string, password: string, client: import('./apiClient.js').ApiClient, applied: boolean}[]} */
    this.vendors = [];
  }

  // Registration always creates ROLE_USER server-side (see AuthController.register) —
  // vendor status comes later from admin approval, not from anything sent at registration.
  // stepDelay paces register->login (two calls that would otherwise fire
  // back-to-back) the same way journeys pace their own steps.
  async _registerAndLogin(anonClient, stepDelay) {
    const password = 'TrafficBot123!';
    const email = faker.internet.email().toLowerCase();
    const username = faker.internet.username().toLowerCase().slice(0, 30);
    await anonClient.register({
      username,
      fullName: faker.person.fullName(),
      email,
      password,
    });
    await stepDelay();
    const loginResp = await anonClient.login({ email, password });
    const token = loginResp.data.accessToken;
    this.stats.recordEntity('users');
    return { email, password, client: anonClient.withToken(token) };
  }

  /**
   * Returns an authenticated client for a reader (existing or new).
   * @param {() => Promise<void>} stepDelay same pacing callback the caller
   *   passes into the journey that follows — reused here so a fresh
   *   registration's calls are paced too, not just the journey's own steps.
   */
  async getReaderClient(stepDelay) {
    const anon = this.makeClient(this.baseUrl);
    if (shouldCreateNewUser({ poolSize: this.readers.length, poolCap: this.poolCap })) {
      const user = await this._registerAndLogin(anon, stepDelay);
      this.readers.push(user);
      return user.client;
    }
    const existing = this.readers[Math.floor(Math.random() * this.readers.length)];
    const loginResp = await anon.login({ email: existing.email, password: existing.password });
    existing.client = anon.withToken(loginResp.data.accessToken);
    return existing.client;
  }

  /**
   * Returns an authenticated client + vendor record for a vendor (existing or new).
   * @param {() => Promise<void>} stepDelay see getReaderClient.
   */
  async getVendorClient(stepDelay) {
    const anon = this.makeClient(this.baseUrl);
    if (shouldCreateNewUser({ poolSize: this.vendors.length, poolCap: Math.max(1, Math.floor(this.poolCap / 10)) })) {
      const user = await this._registerAndLogin(anon, stepDelay);
      // No vendorId field: admin.js approves using the pending application's own
      // id from GET /api/vendors/pending, not anything tracked here.
      const record = { ...user, applied: false };
      this.vendors.push(record);
      return record;
    }
    const existing = this.vendors[Math.floor(Math.random() * this.vendors.length)];
    const loginResp = await anon.login({ email: existing.email, password: existing.password });
    existing.client = anon.withToken(loginResp.data.accessToken);
    return existing;
  }
}
