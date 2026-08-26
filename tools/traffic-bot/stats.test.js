// stats.test.js
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { Stats } from './stats.js';

test('percentile of an empty series is null', () => {
  const stats = new Stats();
  const snap = stats.snapshot();
  assert.equal(snap.overall.count, 0);
  assert.equal(snap.overall.p50, null);
});

test('records success and error counts per endpoint', () => {
  const stats = new Stats();
  stats.record({ endpoint: 'POST /api/books/{id}/favorite', durationMs: 50, ok: true });
  stats.record({ endpoint: 'POST /api/books/{id}/favorite', durationMs: 80, ok: true });
  stats.record({ endpoint: 'POST /api/books/{id}/favorite', durationMs: 999, ok: false });
  const snap = stats.snapshot();
  const ep = snap.byEndpoint['POST /api/books/{id}/favorite'];
  assert.equal(ep.count, 3);
  assert.equal(ep.errors, 1);
  assert.equal(snap.overall.count, 3);
  assert.equal(snap.overall.errors, 1);
});

test('percentiles are computed from sorted durations', () => {
  const stats = new Stats();
  // 1..100ms, so p50=50-ish, p95=95-ish, p99=99-ish on a uniform series
  for (let ms = 1; ms <= 100; ms++) {
    stats.record({ endpoint: 'GET /api/books', durationMs: ms, ok: true });
  }
  const snap = stats.snapshot();
  const ep = snap.byEndpoint['GET /api/books'];
  assert.equal(ep.p50, 50);
  assert.equal(ep.p95, 95);
  assert.equal(ep.p99, 99);
});

test('reset clears all recorded data', () => {
  const stats = new Stats();
  stats.record({ endpoint: 'GET /api/books', durationMs: 10, ok: true });
  stats.reset();
  assert.equal(stats.snapshot().overall.count, 0);
});
