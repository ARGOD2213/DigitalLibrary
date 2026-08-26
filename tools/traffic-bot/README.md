# Digital Library Traffic Bot

A local-only dev tool. It drives the running Digital Library app through
realistic reader/vendor/admin journeys — registering, browsing, subscribing,
paying, reviewing, publishing, approving — until you stop it, so you can see
the app behave under real traffic: data accumulating, requests flowing,
latency and errors visible live.

**It refuses to run against anything but `localhost`/`127.0.0.1`.** See
`safety.js` if you ever need to understand or override that (`--force`,
not recommended).

## Prerequisites

The full local stack from the main repo README must already be running:
Postgres + Redis (`docker compose up -d postgres redis`), the backend
(`mvn spring-boot:run -Dspring-boot.run.profiles=local`), on the default
`http://localhost:8000`.

## Run it

```powershell
cd tools/traffic-bot
npm install   # first time only
npm start
```

Press `Ctrl+C` to stop — it finishes in-flight requests and prints a final
report before exiting.

## Configuration (environment variables)

| Variable | Default | Meaning |
|---|---|---|
| `TRAFFIC_BOT_TARGET_URL` | `http://localhost:8000` | Backend base URL. Must be localhost/127.0.0.1 unless `--force` is passed. |
| `TRAFFIC_BOT_CONCURRENCY` | `3` | Number of concurrent workers. One is dedicated to the admin sweep when this is >= 2. **At `1`, no admin worker ever runs, so vendor applications never get approved and the vendor journey's book-publishing step will fail (silently, as a rising error count on `POST /api/books`) forever.** Use `2` or higher if you want vendor publishing to actually work. The default of `3` was chosen (see below) to stay roughly within the backend's shared rate limit — raise it if you specifically want to see that limit kick in. |
| `TRAFFIC_BOT_POOL_CAP` | `20` | Max number of virtual reader users. Growth stops here; traffic keeps going via returning-user logins. Kept modest by default so the pool reaches "mostly reuse" quickly rather than spending most of its time on registration. |
| `TRAFFIC_BOT_MIN_DELAY_MS` / `TRAFFIC_BOT_MAX_DELAY_MS` | `1000` / `3000` | Random pause range between a worker's journey steps (applied between *each* API call within a journey, not just once per loop). |
| `TRAFFIC_BOT_ADMIN_SWEEP_MS` | `20000` | How often the admin worker checks for pending vendor applications. |
| `TRAFFIC_BOT_STATS_INTERVAL_MS` | `10000` | How often a live stats snapshot prints to the console. |
| `TRAFFIC_BOT_ADMIN_EMAIL` / `TRAFFIC_BOT_ADMIN_PASSWORD` | `admin@library.com` / `admin123` | Must match a seeded admin account (`DataInitializer`). |

## A note on the backend's rate limit

The Digital Library backend's `RateLimitFilter` allows 60 requests/minute,
shared across the *entire* API, per IP — so all of this bot's traffic
(from every worker combined) competes for the same small budget. The
defaults above are tuned to mostly stay within it, but you should still
expect to see some `429`s in the stats output, especially early on before
the user pool fills — that's the app's real rate limiter doing its job, not
a bug in the bot. Cranking `TRAFFIC_BOT_CONCURRENCY` up or the delay env
vars down is a good way to deliberately push past it and watch it engage.

## What it does *not* do

- Doesn't run against production or any non-local target (by design).
- Isn't a correctness test suite — it doesn't assert expected outcomes.
- Isn't a raw stress-test tool — pacing is deliberately realistic, not "as fast as possible."
