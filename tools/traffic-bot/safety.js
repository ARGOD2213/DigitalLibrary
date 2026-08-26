// safety.js — this project's local .env was once found pointing at a
// production database with live AWS credentials. This module exists so the
// traffic bot can never be the thing that generates fake load against a
// real deployment: it refuses to start unless the target is localhost.

export function isLocalTarget(targetUrl) {
  let parsed;
  try {
    parsed = new URL(targetUrl);
  } catch {
    return false;
  }
  return parsed.hostname === 'localhost' || parsed.hostname === '127.0.0.1';
}

export function assertSafeTarget(config) {
  if (isLocalTarget(config.targetUrl)) return;
  if (config.forceUnsafeTarget) {
    console.warn(
      `⚠️  --force set: sending traffic to a NON-local target (${config.targetUrl}). ` +
      `This is almost certainly not what you want.`
    );
    return;
  }
  throw new Error(
    `Refusing to run: target "${config.targetUrl}" is not localhost/127.0.0.1. ` +
    `Pass --force if you are absolutely sure.`
  );
}
