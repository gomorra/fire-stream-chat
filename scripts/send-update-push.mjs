#!/usr/bin/env node
/**
 * Sends a data-only FCM HTTP v1 topic message (`app_updates_<flavor>`) after a
 * GitHub Release publishes so FireStream installs wake up and check
 * `latest-<flavor>.json` right away instead of waiting for the 24h periodic tick.
 *
 * Security model: the push carries only a lightweight poke (`type=app_update`,
 * `versionCode`, `versionName`) — never an APK URL or SHA-256. Devices still
 * fetch and verify the manifest from their compiled-in GitHub Releases URL.
 *
 * Credentials: reads a Google Cloud service account JSON (with minimal
 * `Firebase Cloud Messaging API Admin` / `cloudmessaging.messages.create`
 * permission) from `--service-account <path>` or `FCM_SERVICE_ACCOUNT_JSON`
 * (raw JSON or base64-encoded JSON).
 *
 * Usage:
 *   node scripts/send-update-push.mjs --flavor firebase --version-code 1234 --version-name 2.3.0
 */

import { createSign } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

export const ALLOWED_FLAVORS = new Set(['firebase', 'pocketbase']);
export const DEFAULT_TOKEN_URI = 'https://oauth2.googleapis.com/token';
export const FCM_SCOPE = 'https://www.googleapis.com/auth/firebase.messaging';
export const DEFAULT_TTL = '604800s'; // 7 days

export function topicForFlavor(flavor) {
  if (!ALLOWED_FLAVORS.has(flavor)) {
    throw new Error(`Unsupported flavor '${flavor}'. Expected one of: ${[...ALLOWED_FLAVORS].join(', ')}`);
  }
  return `app_updates_${flavor}`;
}

export function buildFcmMessage({ flavor, versionCode, versionName }) {
  const code = Number(versionCode);
  if (!Number.isInteger(code) || code <= 0) {
    throw new Error(`Invalid versionCode '${versionCode}': expected a positive integer`);
  }
  if (typeof versionName !== 'string' || versionName.trim().length === 0) {
    throw new Error('versionName must be a non-empty string');
  }
  return {
    message: {
      topic: topicForFlavor(flavor),
      data: {
        type: 'app_update',
        versionCode: String(code),
        versionName: versionName.trim(),
      },
      android: {
        priority: 'normal',
        ttl: DEFAULT_TTL,
      },
    },
  };
}

export function parseServiceAccount(rawInput) {
  if (typeof rawInput !== 'string' || rawInput.trim().length === 0) {
    throw new Error('Service account JSON is empty');
  }
  const trimmed = rawInput.trim();
  let jsonText = trimmed;
  if (!trimmed.startsWith('{')) {
    jsonText = Buffer.from(trimmed, 'base64').toString('utf8').trim();
  }
  let parsed;
  try {
    parsed = JSON.parse(jsonText);
  } catch (err) {
    throw new Error(`Invalid service account JSON: ${err.message}`);
  }
  for (const field of ['project_id', 'client_email', 'private_key']) {
    if (typeof parsed[field] !== 'string' || parsed[field].trim().length === 0) {
      throw new Error(`Service account JSON is missing required string field '${field}'`);
    }
  }
  return {
    projectId: parsed.project_id.trim(),
    clientEmail: parsed.client_email.trim(),
    privateKey: parsed.private_key,
    tokenUri:
      typeof parsed.token_uri === 'string' && parsed.token_uri.trim().length > 0
        ? parsed.token_uri.trim()
        : DEFAULT_TOKEN_URI,
  };
}

function base64UrlEncode(input) {
  const buf = typeof input === 'string' ? Buffer.from(input, 'utf8') : input;
  return buf.toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/g, '');
}

export function buildServiceAccountJwt(
  serviceAccount,
  nowEpochSeconds = Math.floor(Date.now() / 1000),
) {
  const header = base64UrlEncode(JSON.stringify({ alg: 'RS256', typ: 'JWT' }));
  const payload = base64UrlEncode(
    JSON.stringify({
      iss: serviceAccount.clientEmail,
      scope: FCM_SCOPE,
      aud: serviceAccount.tokenUri,
      iat: nowEpochSeconds,
      exp: nowEpochSeconds + 3600,
    }),
  );
  const signingInput = `${header}.${payload}`;
  const signer = createSign('RSA-SHA256');
  signer.update(signingInput);
  signer.end();
  const signature = base64UrlEncode(signer.sign(serviceAccount.privateKey));
  return `${signingInput}.${signature}`;
}

export async function fetchAccessToken(serviceAccount, { fetchImpl = fetch, nowEpochSeconds } = {}) {
  const assertion = buildServiceAccountJwt(serviceAccount, nowEpochSeconds);
  const body = new URLSearchParams({
    grant_type: 'urn:ietf:params:oauth:grant-type:jwt-bearer',
    assertion,
  });
  const response = await fetchImpl(serviceAccount.tokenUri, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: body.toString(),
  });
  const json = await response.json().catch(() => null);
  if (!response.ok || !json || typeof json.access_token !== 'string' || !json.access_token) {
    throw new Error(`OAuth token request failed with HTTP ${response.status}`);
  }
  return json.access_token;
}

export async function sendUpdatePush({
  serviceAccount,
  flavor,
  versionCode,
  versionName,
  dryRun = false,
  fetchImpl = fetch,
  nowEpochSeconds,
}) {
  const payload = buildFcmMessage({ flavor, versionCode, versionName });
  const endpoint = `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(
    serviceAccount.projectId,
  )}/messages:send`;

  if (dryRun) {
    return { dryRun: true, endpoint, payload };
  }

  const accessToken = await fetchAccessToken(serviceAccount, { fetchImpl, nowEpochSeconds });
  const response = await fetchImpl(endpoint, {
    method: 'POST',
    headers: {
      Authorization: `Bearer ${accessToken}`,
      'Content-Type': 'application/json',
    },
    body: JSON.stringify(payload),
  });
  const responseBody = await response.json().catch(() => null);
  if (!response.ok) {
    const detail = responseBody?.error?.message || `HTTP ${response.status}`;
    throw new Error(`FCM send failed (${response.status}): ${detail}`);
  }
  return { dryRun: false, endpoint, payload, messageName: responseBody?.name ?? null };
}

export function parseArgs(argv) {
  const args = {
    flavor: '',
    versionCode: '',
    versionName: '',
    serviceAccountPath: '',
    dryRun: false,
  };
  for (let i = 0; i < argv.length; i++) {
    const flag = argv[i];
    switch (flag) {
      case '--flavor':
        args.flavor = argv[++i] ?? '';
        break;
      case '--version-code':
        args.versionCode = argv[++i] ?? '';
        break;
      case '--version-name':
        args.versionName = argv[++i] ?? '';
        break;
      case '--service-account':
        args.serviceAccountPath = argv[++i] ?? '';
        break;
      case '--dry-run':
        args.dryRun = true;
        break;
      default:
        throw new Error(`Unknown argument '${flag}'`);
    }
  }
  return args;
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  const rawCredentials = args.serviceAccountPath
    ? readFileSync(args.serviceAccountPath, 'utf8')
    : process.env.FCM_SERVICE_ACCOUNT_JSON ?? '';
  const serviceAccount = parseServiceAccount(rawCredentials);
  const result = await sendUpdatePush({
    serviceAccount,
    flavor: args.flavor,
    versionCode: args.versionCode,
    versionName: args.versionName,
    dryRun: args.dryRun,
  });
  if (result.dryRun) {
    console.log(`Dry run OK -> ${result.endpoint}`);
    console.log(JSON.stringify(result.payload, null, 2));
  } else {
    console.log(
      `Sent app_update push to topic '${result.payload.message.topic}' ` +
        `(v${result.payload.message.data.versionName}, code=${result.payload.message.data.versionCode}): ` +
        `${result.messageName ?? 'ok'}`,
    );
  }
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  main().catch((err) => {
    console.error(`send-update-push error: ${err.message}`);
    process.exit(1);
  });
}
