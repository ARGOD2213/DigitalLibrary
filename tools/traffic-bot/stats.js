// stats.js — pure in-memory aggregation, no I/O. index.js decides when to
// print a snapshot; this module only knows how to accumulate and summarize.

function percentile(sortedDurations, p) {
  if (sortedDurations.length === 0) return null;
  // Nearest-rank method: for [1..100] this yields sorted[49]=50 at p50,
  // sorted[94]=95 at p95, sorted[98]=99 at p99 — matches the test below.
  const idx = Math.max(0, Math.ceil((p / 100) * sortedDurations.length) - 1);
  return sortedDurations[idx];
}

export class Stats {
  constructor() {
    this.reset();
  }

  reset() {
    /** @type {Map<string, {durations: number[], errors: number}>} */
    this.byEndpoint = new Map();
    this.entitiesCreated = { users: 0, books: 0, orders: 0, payments: 0, reviews: 0 };
  }

  record({ endpoint, durationMs, ok }) {
    if (!this.byEndpoint.has(endpoint)) {
      this.byEndpoint.set(endpoint, { durations: [], errors: 0 });
    }
    const entry = this.byEndpoint.get(endpoint);
    entry.durations.push(durationMs);
    if (!ok) entry.errors += 1;
  }

  recordEntity(kind) {
    if (kind in this.entitiesCreated) this.entitiesCreated[kind] += 1;
  }

  snapshot() {
    const byEndpoint = {};
    let allDurations = [];
    let totalErrors = 0;

    for (const [endpoint, entry] of this.byEndpoint.entries()) {
      const sorted = [...entry.durations].sort((a, b) => a - b);
      byEndpoint[endpoint] = {
        count: sorted.length,
        errors: entry.errors,
        p50: percentile(sorted, 50),
        p95: percentile(sorted, 95),
        p99: percentile(sorted, 99),
      };
      allDurations = allDurations.concat(sorted);
      totalErrors += entry.errors;
    }

    allDurations.sort((a, b) => a - b);

    return {
      overall: {
        count: allDurations.length,
        errors: totalErrors,
        p50: percentile(allDurations, 50),
        p95: percentile(allDurations, 95),
        p99: percentile(allDurations, 99),
      },
      byEndpoint,
      entitiesCreated: { ...this.entitiesCreated },
    };
  }

  printSnapshot(label = 'Traffic snapshot') {
    const snap = this.snapshot();
    const errRate = snap.overall.count === 0
      ? '0.0'
      : ((snap.overall.errors / snap.overall.count) * 100).toFixed(1);
    console.log(
      `\n[${label}] requests=${snap.overall.count} errors=${snap.overall.errors} (${errRate}%) ` +
      `p50=${snap.overall.p50}ms p95=${snap.overall.p95}ms p99=${snap.overall.p99}ms`
    );
    for (const [endpoint, ep] of Object.entries(snap.byEndpoint)) {
      console.log(
        `  ${endpoint}: count=${ep.count} errors=${ep.errors} ` +
        `p50=${ep.p50}ms p95=${ep.p95}ms p99=${ep.p99}ms`
      );
    }
    console.log(
      `  entities created: users=${snap.entitiesCreated.users} books=${snap.entitiesCreated.books} ` +
      `orders=${snap.entitiesCreated.orders} payments=${snap.entitiesCreated.payments} reviews=${snap.entitiesCreated.reviews}`
    );
  }
}
