// bootstrap.js — DataInitializer seeds users and books but no subscription
// plan, so GET /api/subscriptions/plans is empty on a fresh database. This
// runs once at startup (as the seeded admin) so the reader journey's
// subscribe step always has something to subscribe to.

export async function ensureSubscriptionPlan(adminClient) {
  const existing = await adminClient.request('GET', '/api/subscriptions/plans', 'GET /api/subscriptions/plans');
  if (existing.data && existing.data.length > 0) {
    return existing.data;
  }
  const plan = await adminClient.request(
    'POST',
    '/api/subscriptions/plans',
    'POST /api/subscriptions/plans',
    {
      name: 'Traffic Bot Standard Plan',
      planType: 'MONTHLY',
      price: 199.0,
      durationDays: 30,
      maxDownloadsPerMonth: 50,
    }
  );
  return [plan.data];
}
