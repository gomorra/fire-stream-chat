import assert from 'node:assert/strict';
import { createVerify, generateKeyPairSync } from 'node:crypto';
import test from 'node:test';

import {
  FCM_SCOPE,
  buildFcmMessage,
  buildServiceAccountJwt,
  parseArgs,
  parseServiceAccount,
  sendUpdatePush,
  topicForFlavor,
} from './send-update-push.mjs';

const { privateKey, publicKey } = generateKeyPairSync('rsa', {
  modulusLength: 2048,
  publicKeyEncoding: { type: 'spki', format: 'pem' },
  privateKeyEncoding: { type: 'pkcs8', format: 'pem' },
});

const SAMPLE_SA_JSON = JSON.stringify({
  project_id: 'firestream-test',
  client_email: 'fcm-ci@firestream-test.iam.gserviceaccount.com',
  private_key: privateKey,
});

test('topicForFlavor validates flavor names', () => {
  assert.equal(topicForFlavor('firebase'), 'app_updates_firebase');
  assert.equal(topicForFlavor('pocketbase'), 'app_updates_pocketbase');
  assert.throws(() => topicForFlavor('staging'), /Unsupported flavor/);
});

test('buildFcmMessage builds normal-priority data-only topic payload', () => {
  const msg = buildFcmMessage({
    flavor: 'firebase',
    versionCode: '1234',
    versionName: '2.3.0',
  });
  assert.deepEqual(msg, {
    message: {
      topic: 'app_updates_firebase',
      data: {
        type: 'app_update',
        versionCode: '1234',
        versionName: '2.3.0',
      },
      android: {
        priority: 'normal',
        ttl: '604800s',
      },
    },
  });
  assert.throws(() => buildFcmMessage({ flavor: 'firebase', versionCode: 0, versionName: '2.3.0' }));
  assert.throws(() => buildFcmMessage({ flavor: 'firebase', versionCode: 10, versionName: '' }));
});

test('parseServiceAccount accepts raw JSON and base64-encoded JSON', () => {
  const fromRaw = parseServiceAccount(SAMPLE_SA_JSON);
  assert.equal(fromRaw.projectId, 'firestream-test');
  assert.equal(fromRaw.clientEmail, 'fcm-ci@firestream-test.iam.gserviceaccount.com');

  const b64 = Buffer.from(SAMPLE_SA_JSON, 'utf8').toString('base64');
  const fromB64 = parseServiceAccount(b64);
  assert.equal(fromB64.projectId, 'firestream-test');

  assert.throws(() => parseServiceAccount(''), /empty/);
  assert.throws(() => parseServiceAccount('{"project_id":"x"}'), /client_email/);
});

test('buildServiceAccountJwt signs a valid RS256 JWT with FCM scope', () => {
  const sa = parseServiceAccount(SAMPLE_SA_JSON);
  const jwt = buildServiceAccountJwt(sa, 1_700_000_000);
  const [headerB64, payloadB64, sigB64] = jwt.split('.');
  assert.ok(headerB64 && payloadB64 && sigB64);

  const payload = JSON.parse(Buffer.from(payloadB64, 'base64url').toString('utf8'));
  assert.equal(payload.iss, sa.clientEmail);
  assert.equal(payload.scope, FCM_SCOPE);
  assert.equal(payload.iat, 1_700_000_000);
  assert.equal(payload.exp, 1_700_003_600);

  const verifier = createVerify('RSA-SHA256');
  verifier.update(`${headerB64}.${payloadB64}`);
  verifier.end();
  assert.equal(verifier.verify(publicKey, Buffer.from(sigB64, 'base64url')), true);
});

test('sendUpdatePush exchanges token and posts FCM v1 topic message', async () => {
  const sa = parseServiceAccount(SAMPLE_SA_JSON);
  const calls = [];
  const fakeFetch = async (url, init) => {
    calls.push({ url, init });
    if (calls.length === 1) {
      return {
        ok: true,
        status: 200,
        json: async () => ({ access_token: 'tok-123' }),
      };
    }
    return {
      ok: true,
      status: 200,
      json: async () => ({ name: 'projects/firestream-test/messages/42' }),
    };
  };

  const result = await sendUpdatePush({
    serviceAccount: sa,
    flavor: 'firebase',
    versionCode: 1234,
    versionName: '2.3.0',
    fetchImpl: fakeFetch,
    nowEpochSeconds: 1_700_000_000,
  });

  assert.equal(result.dryRun, false);
  assert.equal(result.messageName, 'projects/firestream-test/messages/42');
  assert.equal(calls.length, 2);
  assert.equal(calls[0].url, 'https://oauth2.googleapis.com/token');
  assert.equal(calls[1].url, 'https://fcm.googleapis.com/v1/projects/firestream-test/messages:send');
  assert.equal(calls[1].init.headers.Authorization, 'Bearer tok-123');
  assert.deepEqual(JSON.parse(calls[1].init.body).message.topic, 'app_updates_firebase');
});

test('sendUpdatePush dryRun skips network calls', async () => {
  const sa = parseServiceAccount(SAMPLE_SA_JSON);
  let called = false;
  const result = await sendUpdatePush({
    serviceAccount: sa,
    flavor: 'pocketbase',
    versionCode: 55,
    versionName: '2.3.0',
    dryRun: true,
    fetchImpl: async () => {
      called = true;
      throw new Error('must not be called');
    },
  });
  assert.equal(called, false);
  assert.equal(result.dryRun, true);
  assert.equal(result.payload.message.topic, 'app_updates_pocketbase');
});

test('parseArgs parses CLI flags and rejects unknown flags', () => {
  const parsed = parseArgs([
    '--flavor',
    'firebase',
    '--version-code',
    '999',
    '--version-name',
    '2.3.0',
    '--dry-run',
  ]);
  assert.deepEqual(parsed, {
    flavor: 'firebase',
    versionCode: '999',
    versionName: '2.3.0',
    serviceAccountPath: '',
    dryRun: true,
  });
  assert.throws(() => parseArgs(['--bogus']), /Unknown argument/);
});
