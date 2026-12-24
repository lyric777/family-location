import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash, generateKeyPairSync, randomBytes, sign, verify, createPublicKey } from 'node:crypto';
import net from 'node:net';

function identity() {
  const { privateKey, publicKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const der = publicKey.export({ format: 'der', type: 'spki' });
  return { privateKey, publicKey: der.toString('base64'), deviceId: 'dev_' + createHash('sha256').update(der).digest('hex') };
}
async function freePort() {
  const server = net.createServer();
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
  const port = server.address().port;
  await new Promise(resolve => server.close(resolve));
  return port;
}
async function request(base, path, method = 'GET', payload, headers = {}) {
  const body = payload === undefined ? '' : JSON.stringify(payload);
  const response = await fetch(base + path, { method, headers: { 'content-type': 'application/json', ...headers }, ...(method === 'POST' ? { body } : {}) });
  return { status: response.status, data: await response.json() };
}
async function authorized(base, device, familyId, action, path, method = 'GET', payload) {
  const challenge = await request(base, '/v1/auth/challenge', 'POST', { deviceId: device.deviceId, familyId, action });
  if (challenge.status !== 200) return challenge;
  const nonce = challenge.data.nonce;
  const body = payload === undefined ? '' : JSON.stringify(payload);
  const digest = createHash('sha256').update(body).digest('hex');
  const message = JSON.stringify([action, familyId, nonce, method, path, digest]);
  const signature = sign('sha256', Buffer.from(message), device.privateKey).toString('base64');
  return request(base, path, method, payload, {
    'x-device-id': device.deviceId,
    'x-auth-nonce': nonce,
    'x-auth-signature': signature,
  });
}

test('relay authentication, readiness, revocation and key epoch', async t => {
  const port = await freePort();
  const server = spawn(process.execPath, ['scripts/dev-relay.mjs'], { env: { ...process.env, PORT: String(port) }, stdio: 'ignore' });
  t.after(() => server.kill());
  const base = 'http://127.0.0.1:' + port;
  let healthy = false;
  for (let i = 0; i < 80; i++) {
    if (server.exitCode !== null) break;
    try { if ((await request(base, '/health')).status === 200) { healthy = true; break; } } catch {}
    await new Promise(resolve => setTimeout(resolve, 50));
  }
  assert.ok(healthy, 'relay failed to start');
  const owner = identity(), member = identity(), stranger = identity();
  const created = await request(base, '/v1/families', 'POST', { ownerDeviceId: owner.deviceId, ownerPublicKey: owner.publicKey });
  assert.equal(created.status, 201);
  const { familyId, inviteCode, expiresAt } = created.data;
  assert.match(inviteCode, /^[A-HJ-NP-Z2-9]{6}$/);
  assert.ok(Number.isFinite(expiresAt) && expiresAt > Date.now(), 'create family must immediately return a valid invitation');
  const path = suffix => '/v1/families/' + encodeURIComponent(familyId) + '/' + suffix;

  assert.equal((await authorized(base, stranger, familyId, 'members', path('members'))).status, 403);
  assert.equal((await authorized(base, owner, familyId, 'members', path('members'))).status, 200);
  const invitePath = path('invite-create');
  assert.equal((await authorized(base, stranger, familyId, 'invite-create', invitePath, 'POST', {})).status, 403);
  const rotated = await authorized(base, owner, familyId, 'invite-create', invitePath, 'POST', {});
  assert.equal(rotated.status, 200);
  assert.equal(rotated.data.inviteCode.length, 6);
  assert.ok(rotated.data.expiresAt > Date.now());
  assert.equal((await request(base, '/v1/families/join', 'POST',
    { inviteCode, deviceId: member.deviceId, devicePublicKey: member.publicKey })).status, 404);
  assert.equal((await authorized(base, owner, familyId, 'members', path('members'))).status, 200);
  assert.equal((await request(base, '/v1/families/join', 'POST',
    { inviteCode: rotated.data.inviteCode, deviceId: member.deviceId, devicePublicKey: member.publicKey })).status, 200);
  assert.equal((await request(base, '/v1/families/join', 'POST', { inviteCode, deviceId: stranger.deviceId, devicePublicKey: stranger.publicKey })).status, 404);

  // A signature is bound to method, path and exact request body.
  const challenge = await request(base, '/v1/auth/challenge', 'POST', {
    deviceId: owner.deviceId, familyId, action: 'key-ready',
  });
  assert.equal(challenge.status, 200);
  const original = JSON.stringify({ epoch: 1, confirmation: randomBytes(32).toString('base64') });
  const signedFields = [
    ['action', 'key-ready'],
    ['family-id', familyId],
    ['nonce', challenge.data.nonce],
    ['method', 'POST'],
    ['path', path('key-ready')],
    ['body-digest', createHash('sha256').update(original).digest('hex')],
  ];
  const signed = JSON.stringify(signedFields.map(([, value]) => value));
  const headers = {
    'x-device-id': owner.deviceId,
    'x-auth-nonce': challenge.data.nonce,
    'x-auth-signature': sign('sha256', Buffer.from(signed), owner.privateKey).toString('base64'),
    'x-client-auth-input-sha256': createHash('sha256').update(signed).digest('hex'),
    'x-client-auth-nonce-sha256': createHash('sha256').update(challenge.data.nonce).digest('hex'),
    ...Object.fromEntries(signedFields.map(([name, value]) => [
      `x-client-auth-${name}-sha256`,
      createHash('sha256').update(value).digest('hex'),
    ])),
  };
  const tampered = { epoch: 1, confirmation: randomBytes(32).toString('base64') };
  const tamperedResponse = await request(base, path('key-ready'), 'POST', tampered, headers);
  assert.equal(tamperedResponse.status, 403);
  assert.equal(tamperedResponse.data.diagnostics.clientInputSha256, headers['x-client-auth-input-sha256']);
  assert.notEqual(tamperedResponse.data.diagnostics.clientInputSha256, tamperedResponse.data.diagnostics.serverInputSha256);
  assert.equal(tamperedResponse.data.diagnostics.clientNonceSha256, tamperedResponse.data.diagnostics.serverNonceSha256);
  assert.deepEqual(tamperedResponse.data.diagnostics.mismatchedFields, ['body-digest']);
  assert.equal(tamperedResponse.data.diagnostics.fieldComparisons.path.matches, true);
  // The failed authentication consumes the challenge, preventing replay.
  assert.equal((await request(base, path('key-ready'), 'POST', JSON.parse(original), headers)).status, 403);
  assert.equal((await authorized(base, member, familyId, 'key-ready', path('key-ready'), 'POST',
    { epoch: 1, confirmation: 'invalid' })).status, 400);

  const confirm = randomBytes(32).toString('base64');
  assert.equal((await authorized(base, owner, familyId, 'key-ready', path('key-ready'), 'POST', { epoch: 1, confirmation: confirm })).status, 200);
  assert.equal((await authorized(base, owner, familyId, 'key-status', path('key-status'))).data.allReady, false);
  assert.equal((await authorized(base, member, familyId, 'key-ready', path('key-ready'), 'POST', { epoch: 1, confirmation: confirm })).status, 200);
  assert.equal((await authorized(base, member, familyId, 'key-status', path('key-status'))).data.allReady, true);
  const mismatch = randomBytes(32).toString('base64');
  assert.equal((await authorized(base, member, familyId, 'key-ready', path('key-ready'), 'POST',
    { epoch: 1, confirmation: mismatch })).status, 200);
  assert.equal((await authorized(base, owner, familyId, 'key-status', path('key-status'))).data.allReady, false);
  assert.equal((await authorized(base, member, familyId, 'key-ready', path('key-ready'), 'POST',
    { epoch: 1, confirmation: confirm })).status, 200);

  assert.equal((await authorized(base, member, familyId, 'revoke', path('revoke'), 'POST', { deviceId: owner.deviceId })).status, 403);
  const statement = { version: 1, action: 'revoke', familyId, ownerDeviceId: owner.deviceId, memberDeviceId: member.deviceId, keyEpoch: 2 };
  const signature = sign('sha256', Buffer.from(JSON.stringify([
    'family-revocation-v1', familyId, owner.deviceId, member.deviceId, 2,
  ])), owner.privateKey).toString('base64');
  const revoked = await authorized(base, owner, familyId, 'revoke', path('revoke'), 'POST',
    { deviceId: member.deviceId, statement, signature });
  assert.equal(revoked.status, 200);
  assert.equal(revoked.data.keyEpoch, 2);
  assert.equal((await authorized(base, member, familyId, 'members', path('members'))).status, 403);
  assert.equal((await authorized(base, owner, familyId, 'key-status', path('key-status'))).data.allReady, false);
  assert.equal((await authorized(base, owner, familyId, 'key-ready', path('key-ready'), 'POST', { epoch: 1, confirmation: confirm })).status, 400);
  assert.equal((await authorized(base, owner, familyId, 'rotation-complete', path('rotation-complete'), 'POST', { epoch: 2 })).status, 200);
  const dissolution = { version: 1, action: 'dissolve', familyId,
    ownerDeviceId: owner.deviceId, keyEpoch: 2 };
  const dissolutionMessage = JSON.stringify(['family-dissolution-v1', familyId, owner.deviceId, 2]);
  const badDissolve = await authorized(base, owner, familyId, 'dissolve', path('dissolve'), 'POST',
    { statement: dissolution, signature: sign('sha256', Buffer.from(dissolutionMessage), stranger.privateKey).toString('base64') });
  assert.equal(badDissolve.status, 403);
  const wrongDissolutionFamily = await authorized(base, owner, familyId, 'dissolve', path('dissolve'), 'POST',
    { statement: { ...dissolution, familyId: 'fam_wrong' },
      signature: sign('sha256', Buffer.from(dissolutionMessage), owner.privateKey).toString('base64') });
  assert.equal(wrongDissolutionFamily.status, 400);
  const wrongDissolutionEpoch = await authorized(base, owner, familyId, 'dissolve', path('dissolve'), 'POST',
    { statement: { ...dissolution, keyEpoch: 1 },
      signature: sign('sha256', Buffer.from(dissolutionMessage), owner.privateKey).toString('base64') });
  assert.equal(wrongDissolutionEpoch.status, 400);
  const wrongDissolutionOwner = await authorized(base, owner, familyId, 'dissolve', path('dissolve'), 'POST',
    { statement: { ...dissolution, ownerDeviceId: stranger.deviceId },
      signature: sign('sha256', Buffer.from(dissolutionMessage), owner.privateKey).toString('base64') });
  assert.equal(wrongDissolutionOwner.status, 400);
  assert.equal((await authorized(base, owner, familyId, 'members', path('members'))).status, 200);
  const dissolutionSignature = sign('sha256', Buffer.from(dissolutionMessage), owner.privateKey).toString('base64');
  assert.equal((await authorized(base, owner, familyId, 'dissolve', path('dissolve'), 'POST',
    { statement: dissolution, signature: dissolutionSignature })).status, 200);
  const dissolved = await authorized(base, owner, familyId, 'members', path('members'));
  assert.equal(dissolved.status, 410);
  assert.equal(dissolved.data.code, 'FAMILY_DISSOLVED');
  assert.deepEqual(dissolved.data.dissolution, { statement: dissolution, signature: dissolutionSignature });
  const proof = dissolved.data.dissolution;
  assert.equal(verify('sha256', Buffer.from(JSON.stringify(['family-dissolution-v1',
    proof.statement.familyId, proof.statement.ownerDeviceId, proof.statement.keyEpoch])),
    createPublicKey({ key: Buffer.from(owner.publicKey, 'base64'), format: 'der', type: 'spki' }),
    Buffer.from(proof.signature, 'base64')), true);
  assert.equal((await authorized(base, member, familyId, 'key-read', path('key-read'))).data.code, 'FAMILY_DISSOLVED');
});
