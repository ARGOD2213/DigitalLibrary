// safety.test.js
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { isLocalTarget, assertSafeTarget } from './safety.js';

test('isLocalTarget accepts localhost and 127.0.0.1, any port', () => {
  assert.equal(isLocalTarget('http://localhost:8000'), true);
  assert.equal(isLocalTarget('http://127.0.0.1:8000'), true);
  assert.equal(isLocalTarget('https://localhost'), true);
});

test('isLocalTarget rejects everything else', () => {
  assert.equal(isLocalTarget('http://13.233.106.4:8000'), false);
  assert.equal(isLocalTarget('https://digital-library-db.c7aku04iuzxy.ap-south-1.rds.amazonaws.com'), false);
  assert.equal(isLocalTarget('not a url'), false);
});

test('assertSafeTarget throws for a remote URL without force', () => {
  assert.throws(() => assertSafeTarget({ targetUrl: 'http://example.com', forceUnsafeTarget: false }));
});

test('assertSafeTarget does not throw for a remote URL with force', () => {
  assert.doesNotThrow(() => assertSafeTarget({ targetUrl: 'http://example.com', forceUnsafeTarget: true }));
});

test('assertSafeTarget does not throw for localhost', () => {
  assert.doesNotThrow(() => assertSafeTarget({ targetUrl: 'http://localhost:8000', forceUnsafeTarget: false }));
});
