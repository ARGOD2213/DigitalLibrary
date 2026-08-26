#!/usr/bin/env node
// index.js — entry point. Parses config, verifies the target is safe,
// bootstraps a subscription plan, then runs N concurrent workers until
// SIGINT. Worker 0 (when concurrency >= 2) is the dedicated admin-sweep
// worker; the rest run reader/vendor journeys.

import axios from 'axios';
import { loadConfig } from './config.js';
import { assertSafeTarget } from './safety.js';
import { Stats } from './stats.js';
import { ApiClient } from './apiClient.js';
import { UserPool } from './userPool.js';
import { ensureSubscriptionPlan } from './bootstrap.js';
import { runReaderJourney } from './journeys/reader.js';
import { runVendorJourney } from './journeys/vendor.js';
import { runAdminSweep } from './journeys/admin.js';

const READER_WEIGHT = 0.85; // vs vendor journey, for non-admin workers

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

// Like sleep(), but wakes up early (in <=200ms) once `running.value` flips to
// false, so Ctrl+C doesn't have to wait out a long interval (e.g. the 20s
// default admin sweep) before the final report can print.
async function interruptibleSleep(ms, running) {
  const step = 200;
  let waited = 0;
  while (waited < ms && running.value) {
    const chunk = Math.min(step, ms - waited);
    await sleep(chunk);
    waited += chunk;
  }
}

function randomDelay(config) {
  const span = config.maxDelayMs - config.minDelayMs;
  return config.minDelayMs + Math.floor(Math.random() * span);
}

async function waitForBackend(baseUrl, { retries = 10, delayMs = 2000 } = {}) {
  for (let attempt = 1; attempt <= retries; attempt++) {
    try {
      const resp = await axios.get(`${baseUrl}/api/health`, { timeout: 3000 });
      if (resp.status === 200) return;
    } catch {
      // fall through to retry
    }
    console.log(`Backend not ready yet (attempt ${attempt}/${retries}), retrying in ${delayMs}ms...`);
    await sleep(delayMs);
  }
  throw new Error(`Backend at ${baseUrl} did not become ready — is it running?`);
}

async function runReaderOrVendorWorker(config, stats, pool, planIds, running) {
  // Passed into each journey so its individual HTTP calls are paced (per the
  // design spec: "small randomized pauses between steps"), not fired back-to-
  // back — a journey with 4-5 unpaced calls easily bursts past the backend's
  // blanket 60 req/min rate limit even at modest worker concurrency.
  const stepDelay = () => interruptibleSleep(randomDelay(config), running);

  while (running.value) {
    if (Math.random() < READER_WEIGHT) {
      const client = await pool.getReaderClient(stepDelay).catch(() => null);
      if (client) {
        // Paces the gap between acquiring the client (which may itself have
        // just made a register/login call) and the journey's first call.
        await stepDelay();
        await runReaderJourney(client, stats, planIds, stepDelay);
      }
    } else {
      const vendorRecord = await pool.getVendorClient(stepDelay).catch(() => null);
      if (vendorRecord) {
        await stepDelay();
        await runVendorJourney(vendorRecord, stats, stepDelay);
      }
    }
    await interruptibleSleep(randomDelay(config), running);
  }
}

async function runAdminWorker(config, adminClient, running) {
  // Same pacing discipline as the reader/vendor workers — see runAdminSweep.
  const stepDelay = () => interruptibleSleep(randomDelay(config), running);
  while (running.value) {
    await runAdminSweep(adminClient, stepDelay);
    await interruptibleSleep(config.adminSweepIntervalMs, running);
  }
}

async function main() {
  const config = loadConfig();
  assertSafeTarget(config);

  console.log(`Traffic bot starting against ${config.targetUrl} (concurrency=${config.concurrency})`);
  await waitForBackend(config.targetUrl);

  const stats = new Stats();
  const makeClient = (baseUrl) => new ApiClient({ baseURL: baseUrl, stats });
  const pool = new UserPool({ makeClient, baseUrl: config.targetUrl, poolCap: config.userPoolCap, stats });

  const anon = makeClient(config.targetUrl);
  const adminLogin = await anon.login({ email: config.adminEmail, password: config.adminPassword });
  const adminClient = anon.withToken(adminLogin.data.accessToken);

  const plans = await ensureSubscriptionPlan(adminClient);
  const planIds = plans.map((p) => p.id);

  const running = { value: true };
  const workers = [];

  if (config.concurrency >= 2) {
    workers.push(runAdminWorker(config, adminClient, running));
    for (let i = 1; i < config.concurrency; i++) {
      workers.push(runReaderOrVendorWorker(config, stats, pool, planIds, running));
    }
  } else {
    workers.push(runReaderOrVendorWorker(config, stats, pool, planIds, running));
  }

  const statsTimer = setInterval(() => stats.printSnapshot('Traffic snapshot'), config.statsIntervalMs);

  const shutdown = () => {
    if (!running.value) return; // already shutting down
    console.log('\nStopping — letting in-flight requests finish...');
    running.value = false;
    clearInterval(statsTimer);
  };
  process.on('SIGINT', shutdown);

  await Promise.all(workers);
  stats.printSnapshot('Final report');
  process.exit(0);
}

main().catch((err) => {
  console.error('Traffic bot failed to start:', err.message);
  process.exit(1);
});
