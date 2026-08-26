// config.js — all tunables in one place, read once at startup.

function intFromEnv(name, fallback) {
  const raw = process.env[name];
  if (raw === undefined || raw === '') return fallback;
  const parsed = Number.parseInt(raw, 10);
  return Number.isNaN(parsed) ? fallback : parsed;
}

export function loadConfig(argv = process.argv.slice(2)) {
  return {
    targetUrl: process.env.TRAFFIC_BOT_TARGET_URL || 'http://localhost:8000',
    // Live end-to-end runs against the real backend showed the app's own
    // RateLimitFilter (a blanket 60 req/min shared across the whole API, per
    // IP — so it covers ALL local traffic, not per-endpoint) saturates well
    // before the originally-planned defaults (concurrency 8, 300-1500ms
    // delays) reach steady state — even 100% reuse-login traffic alone from
    // a handful of workers exceeds ~1 req/sec. These defaults (3 workers,
    // 1000-3000ms delays) keep default demand roughly within that budget so
    // the bot mostly succeeds out of the box. Raise TRAFFIC_BOT_CONCURRENCY
    // or lower the delay env vars if you specifically want to see the rate
    // limiter kick in — that's a real, useful thing to observe too, just not
    // what you get by default.
    concurrency: intFromEnv('TRAFFIC_BOT_CONCURRENCY', 3),
    // A large pool cap relative to the rate limit means the pool almost never
    // reaches "mostly reuse" mode — nearly every worker iteration keeps
    // attempting a fresh (rate-limited) registration instead of the cheaper
    // reuse-login path. A modest cap lets the pool saturate quickly even
    // under throttling.
    userPoolCap: intFromEnv('TRAFFIC_BOT_POOL_CAP', 20),
    minDelayMs: intFromEnv('TRAFFIC_BOT_MIN_DELAY_MS', 1000),
    maxDelayMs: intFromEnv('TRAFFIC_BOT_MAX_DELAY_MS', 3000),
    adminSweepIntervalMs: intFromEnv('TRAFFIC_BOT_ADMIN_SWEEP_MS', 20000),
    statsIntervalMs: intFromEnv('TRAFFIC_BOT_STATS_INTERVAL_MS', 10000),
    adminEmail: process.env.TRAFFIC_BOT_ADMIN_EMAIL || 'admin@library.com',
    adminPassword: process.env.TRAFFIC_BOT_ADMIN_PASSWORD || 'admin123',
    forceUnsafeTarget: argv.includes('--force'),
  };
}
