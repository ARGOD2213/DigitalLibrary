// journeys/vendor.js — apply once, then (once an admin has approved) publish
// books and check commissions. `vendorRecord` is the same object UserPool
// hands back each time this vendor is picked, so `applied` persists across
// loop iterations for that identity.

import { faker } from '@faker-js/faker';

async function safeStep(fn) {
  try {
    await fn();
  } catch {
    // Already recorded in Stats by ApiClient.
  }
}

/**
 * @param {{client: import('../apiClient.js').ApiClient, applied: boolean}} vendorRecord
 * @param {import('../stats.js').Stats} stats
 * @param {() => Promise<void>} stepDelay paced pause between steps, so a
 *   journey's calls don't fire back-to-back and burst past the backend's
 *   rate limiter — see index.js for how this is constructed.
 */
export async function runVendorJourney(vendorRecord, stats, stepDelay) {
  const { client } = vendorRecord;

  if (!vendorRecord.applied) {
    await safeStep(async () => {
      await client.request('POST', '/api/vendors/apply', 'POST /api/vendors/apply', {
        storeName: faker.company.name(),
        bio: faker.company.catchPhrase(),
      });
      vendorRecord.applied = true;
    });
    return; // nothing else to do this loop — wait for admin approval
  }

  // Publishing a book only succeeds once this identity holds ROLE_VENDOR
  // (granted by PUT /api/vendors/{id}/approve). Until then this 403s, gets
  // recorded as an error by ApiClient, and safeStep swallows it — the
  // journey simply retries on its next scheduled loop.
  await safeStep(async () => {
    await client.request('POST', '/api/books', 'POST /api/books', {
      title: faker.commerce.productName(),
      author: faker.person.fullName(),
      category: faker.helpers.arrayElement(['Programming', 'Cloud', 'Business', 'Fiction']),
      isbn: faker.string.alphanumeric(10).toUpperCase(),
      availableCopies: faker.number.int({ min: 1, max: 20 }),
      price: faker.number.float({ min: 99, max: 999, fractionDigits: 2 }),
      free: false,
    });
    stats.recordEntity('books');
  });

  await stepDelay();
  await safeStep(() =>
    client.request('GET', '/api/vendors/me/commissions', 'GET /api/vendors/me/commissions')
  );
}
