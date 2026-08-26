// journeys/admin.js — a periodic sweep, not a per-worker-loop journey like
// reader/vendor. Approves every pending vendor application so the vendor
// journey's second half (publishing books) is actually reachable, and spot-
// checks the audit log endpoint for traffic/coverage.

async function safeStep(fn) {
  try {
    await fn();
  } catch {
    // Already recorded in Stats by ApiClient.
  }
}

/**
 * @param {import('../apiClient.js').ApiClient} adminClient
 * @param {() => Promise<void>} stepDelay paced pause between steps — same
 *   pacing discipline as the reader/vendor journeys. A sweep with many
 *   pending applications queued up would otherwise fire one approve call
 *   per application back-to-back, bursting past the rate limiter exactly
 *   like the reader/vendor journeys originally did.
 */
export async function runAdminSweep(adminClient, stepDelay) {
  let pending = [];
  await safeStep(async () => {
    const resp = await adminClient.request('GET', '/api/vendors/pending', 'GET /api/vendors/pending');
    pending = resp.data?.content ?? resp.data ?? [];
  });

  for (const application of pending) {
    await stepDelay();
    await safeStep(() =>
      adminClient.request(
        'PUT',
        `/api/vendors/${application.id}/approve`,
        'PUT /api/vendors/{id}/approve',
        {}
      )
    );
  }

  await stepDelay();
  await safeStep(() =>
    adminClient.request('GET', '/api/admin/audit-logs', 'GET /api/admin/audit-logs')
  );
}
