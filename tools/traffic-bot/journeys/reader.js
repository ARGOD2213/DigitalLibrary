// journeys/reader.js — the most common journey: browse, favorite, subscribe,
// buy, review. Every step is independent; a failure logs to stats (via
// apiClient, which already records it) and the journey moves on rather than
// aborting, since the goal is sustained traffic, not an all-or-nothing
// transaction.

import { faker } from '@faker-js/faker';

async function safeStep(fn) {
  try {
    await fn();
  } catch {
    // Already recorded in Stats by ApiClient; nothing else to do here.
  }
}

/**
 * @param {import('../apiClient.js').ApiClient} client authenticated as a reader
 * @param {import('../stats.js').Stats} stats
 * @param {number[]} planIds at least one subscription plan id to subscribe to
 * @param {() => Promise<void>} stepDelay paced pause between steps, so a
 *   journey's calls don't fire back-to-back and burst past the backend's
 *   rate limiter — see index.js for how this is constructed.
 */
export async function runReaderJourney(client, stats, planIds, stepDelay) {
  let books = [];
  await safeStep(async () => {
    const resp = await client.request('GET', '/api/books?page=0&size=10', 'GET /api/books');
    books = resp.data?.content ?? [];
  });

  if (books.length > 0) {
    const book = books[Math.floor(Math.random() * books.length)];

    await stepDelay();
    await safeStep(() =>
      client.request('POST', `/api/books/${book.id}/favorite`, 'POST /api/books/{id}/favorite')
    );

    await stepDelay();
    await safeStep(async () => {
      await client.request(
        'POST',
        `/api/payments/checkout`,
        'POST /api/payments/checkout',
        { bookIds: [book.id], paymentGateway: 'MOCK' }
      );
      stats.recordEntity('orders');
      stats.recordEntity('payments');
    });

    await stepDelay();
    await safeStep(async () => {
      await client.request(
        'POST',
        `/api/books/${book.id}/reviews`,
        'POST /api/books/{id}/reviews',
        { rating: faker.number.int({ min: 3, max: 5 }), comment: faker.lorem.sentence() }
      );
      stats.recordEntity('reviews');
    });
  }

  if (planIds.length > 0) {
    await stepDelay();
    const planId = planIds[Math.floor(Math.random() * planIds.length)];
    await safeStep(() =>
      client.request('POST', `/api/subscriptions/subscribe/${planId}`, 'POST /api/subscriptions/subscribe/{planId}')
    );
  }
}
