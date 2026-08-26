// userPool.test.js
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { shouldCreateNewUser, UserPool } from './userPool.js';

function fakeStats() {
  const recorded = [];
  return { recorded, recordEntity: (kind) => recorded.push(kind) };
}

// Minimal stand-in for ApiClient — just enough surface for UserPool to drive.
function fakeAnonClient() {
  return {
    register: async () => ({}),
    login: async () => ({ data: { accessToken: 'fake-token' } }),
    withToken: () => fakeAnonClient(),
  };
}

const noopStepDelay = async () => {};

test('always creates a new user when the pool is empty', () => {
  assert.equal(shouldCreateNewUser({ poolSize: 0, poolCap: 200, random: () => 0.99 }), true);
});

test('never creates a new user once the pool is at cap', () => {
  assert.equal(shouldCreateNewUser({ poolSize: 200, poolCap: 200, random: () => 0.0 }), false);
});

test('reuse likelihood increases as the pool fills', () => {
  // Half-full pool: with a fixed random draw, more of the pool being full
  // should only ever make "reuse" (false) more likely, never less.
  const drawsCreatedAt10Pct = shouldCreateNewUser({ poolSize: 20, poolCap: 200, random: () => 0.5 });
  const drawsCreatedAt90Pct = shouldCreateNewUser({ poolSize: 180, poolCap: 200, random: () => 0.5 });
  assert.equal(drawsCreatedAt90Pct <= drawsCreatedAt10Pct, true);
});

test('getReaderClient records a users entity on a fresh registration', async () => {
  const stats = fakeStats();
  const pool = new UserPool({ makeClient: fakeAnonClient, baseUrl: 'http://x', poolCap: 200, stats });
  await pool.getReaderClient(noopStepDelay);
  assert.deepEqual(stats.recorded, ['users']);
});

test('getVendorClient records a users entity on a fresh registration too', async () => {
  // Same _registerAndLogin code path as getReaderClient, but covered
  // separately since it's a distinct entry point a future change could
  // diverge from without either test catching it alone.
  const stats = fakeStats();
  const pool = new UserPool({ makeClient: fakeAnonClient, baseUrl: 'http://x', poolCap: 200, stats });
  await pool.getVendorClient(noopStepDelay);
  assert.deepEqual(stats.recorded, ['users']);
  assert.equal(pool.vendors.length, 1);
  assert.equal(pool.vendors[0].applied, false);
});

test('users are recorded once per distinct pooled reader, never again on reuse', async () => {
  // shouldCreateNewUser's create/reuse mix is randomized, but regardless of
  // that mix, the invariant "one 'users' record per distinct pooled reader"
  // must hold — pool.readers only grows on create, never on reuse.
  const stats = fakeStats();
  const pool = new UserPool({ makeClient: fakeAnonClient, baseUrl: 'http://x', poolCap: 5, stats });
  for (let i = 0; i < 30; i++) {
    await pool.getReaderClient(noopStepDelay);
  }
  const usersRecorded = stats.recorded.filter((kind) => kind === 'users').length;
  assert.equal(usersRecorded, pool.readers.length);
  assert.ok(pool.readers.length > 0 && pool.readers.length <= 5, 'pool should have grown up to its cap');
});
