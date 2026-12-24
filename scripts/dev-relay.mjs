import http from 'node:http';
import { randomInt, randomUUID, createHash, createPublicKey, verify } from 'node:crypto';
import { pruneExpiredChallenges } from './challenge-store.mjs';
import { pruneUsedOrExpiredInvites } from './invite-store.mjs';
import { LOCATION_FRESHNESS_MS, pruneStaleLocations } from './location-store.mjs';

const port = Number(process.env.PORT || 8787);
const families = new Map();
const invites = new Map();
const challenges = new Map();
const revokedMemberships = new Map();
const dissolvedFamilies = new Map();
const challengeCleanupTimer = setInterval(() => pruneExpiredChallenges(challenges), 60_000);
challengeCleanupTimer.unref();
const inviteCleanupTimer = setInterval(() => pruneUsedOrExpiredInvites(invites), 60_000);
inviteCleanupTimer.unref();
const locationCleanupTimer = setInterval(() => {
  for (const family of families.values()) pruneStaleLocations(family.latest);
}, 60_000);
locationCleanupTimer.unref();
const alphabet = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
const code = () => Array.from({ length: 6 }, () => alphabet[randomInt(alphabet.length)]).join('');
const newInvite = (familyId) => {
  for (const [token, record] of invites) {
    if (record.familyId === familyId) invites.delete(token);
  }
  let inviteCode = code();
  while (invites.has(inviteCode)) inviteCode = code();
  const expiresAt = Date.now() + 10 * 60_000;
  invites.set(inviteCode, { familyId, expiresAt, uses: 0 });
  return { inviteCode, expiresAt };
};
const json = (res, status, body) => { res.writeHead(status, { 'content-type': 'application/json' }); res.end(JSON.stringify(body)); };
const read = async (req) => { const chunks = []; for await (const chunk of req) chunks.push(chunk); if (Buffer.concat(chunks).length > 32768) throw Error('Request too large'); return JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}'); };
const deviceIdFor = (key) => 'dev_' + createHash('sha256').update(Buffer.from(key, 'base64')).digest('hex');
const validKey = (key) => { try { const parsed = createPublicKey({ key: Buffer.from(key, 'base64'), format: 'der', type: 'spki' }); return parsed.asymmetricKeyType === 'ec' && parsed.asymmetricKeyDetails?.namedCurve === 'prime256v1'; } catch { return false; } };
const member = (family, deviceId) => family?.members.get(deviceId);
const publicMembers = (family) => [...family.members].map(([deviceId, data]) => ({ deviceId, publicKey: data.publicKey }));
const requestDigest = (body) => createHash('sha256').update(body).digest('hex');
const authenticate = (req, family, action, bodyText) => {
  const deviceId = req.headers['x-device-id'];
  const nonce = req.headers['x-auth-nonce'];
  const signature = req.headers['x-auth-signature'];
  const entry = member(family, deviceId);
  const challenge = challenges.get(nonce);
  const challengeExpired = challenge?.expiresAt <= Date.now();
  if (challengeExpired) challenges.delete(nonce);
  if (!entry) return 'unknown_device';
  if (!challenge) return 'challenge_missing';
  if (challengeExpired) return 'challenge_expired';
  if (challenge.deviceId !== deviceId) return 'challenge_device_mismatch';
  if (challenge.familyId !== family.familyId) return 'challenge_family_mismatch';
  if (challenge.action !== action) return 'challenge_action_mismatch';
  if (challenge.expiresAt <= Date.now()) return 'challenge_expired';
  challenges.delete(nonce);
  try {
    const authFields = [
      ['action', action],
      ['family-id', family.familyId],
      ['nonce', nonce],
      ['method', req.method],
      ['path', req.url],
      ['body-digest', requestDigest(bodyText)],
    ];
    const signedMessage = JSON.stringify(authFields.map(([, value]) => value));
    const valid = verify('sha256', Buffer.from(signedMessage), createPublicKey({ key: Buffer.from(entry.publicKey, 'base64'), format: 'der', type: 'spki' }), Buffer.from(signature, 'base64'));
    if (!valid) {
      const safePath = req.url.replace(/\/v1\/families\/[^/]+/, '/v1/families/:familyId');
      const inputSha256 = createHash('sha256').update(signedMessage).digest('hex');
      const nonceSha256 = createHash('sha256').update(nonce).digest('hex');
      const clientInputSha256 = req.headers['x-client-auth-input-sha256'];
      const clientNonceSha256 = req.headers['x-client-auth-nonce-sha256'];
      const fieldComparisons = Object.fromEntries(authFields.map(([name, value]) => {
        const clientHash = req.headers[`x-client-auth-${name}-sha256`];
        const serverHash = createHash('sha256').update(value).digest('hex');
        return [name, {
          clientHash: typeof clientHash === 'string' ? clientHash : null,
          serverHash,
          matches: typeof clientHash === 'string' && clientHash === serverHash,
        }];
      }));
      const mismatchedFields = Object.entries(fieldComparisons)
        .filter(([, comparison]) => !comparison.matches)
        .map(([name]) => name);
      console.warn('[Relay] Signature mismatch', req.method, safePath, `action=${action}`,
        `deviceId=${deviceId}`, `nonceSha256=${nonceSha256}`, `inputSha256=${inputSha256}`,
        `clientNonceSha256=${clientNonceSha256 || 'missing'}`, `clientInputSha256=${clientInputSha256 || 'missing'}`,
        `fieldMismatch=${mismatchedFields.length ? mismatchedFields.join(',') : 'none-or-unreported'}`);
      return {
        reason: 'invalid_signature',
        diagnostics: {
          serverInputSha256: inputSha256,
          serverNonceSha256: nonceSha256,
          clientInputSha256: typeof clientInputSha256 === 'string' ? clientInputSha256 : null,
          clientNonceSha256: typeof clientNonceSha256 === 'string' ? clientNonceSha256 : null,
          fieldComparisons,
          mismatchedFields,
        },
      };
    }
    return null;
  } catch { return 'invalid_signature'; }
};

http.createServer(async (req, res) => {
  try {
    if (req.method === 'GET' && req.url === '/health') return json(res, 200, { ok: true });
    if (req.method === 'POST' && req.url === '/v1/families') {
      const b = await read(req);
      if (!validKey(b.ownerPublicKey) || deviceIdFor(b.ownerPublicKey) !== b.ownerDeviceId) return json(res, 400, { error: 'Invalid device identity' });
      const familyId = 'fam_' + randomUUID();
      const { inviteCode, expiresAt } = newInvite(familyId);
      const family = { familyId, ownerDeviceId: b.ownerDeviceId, keyEpoch: 1, members: new Map([[b.ownerDeviceId, { publicKey: b.ownerPublicKey }]]), latest: new Map(), keyPackages: new Map(), ready: new Map() };
      families.set(familyId, family);
      return json(res, 201, { familyId, inviteCode, expiresAt, members: publicMembers(family) });
    }
    if (req.method === 'POST' && req.url === '/v1/families/join') {
      const b = await read(req);
      pruneUsedOrExpiredInvites(invites);
      const invite = invites.get(String(b.inviteCode || '').toUpperCase());
      if (!invite || invite.expiresAt <= Date.now() || invite.uses >= 1) return json(res, 404, { error: 'Invite invalid or expired' });
      if (!validKey(b.devicePublicKey) || deviceIdFor(b.devicePublicKey) !== b.deviceId) return json(res, 400, { error: 'Invalid device identity' });
      const family = families.get(invite.familyId);
      if (family.members.has(b.deviceId)) return json(res, 409, { error: 'Device already joined' });
      family.members.set(b.deviceId, { publicKey: b.devicePublicKey });
      revokedMemberships.delete(family.familyId + ':' + b.deviceId);
      family.ready.clear();
      invite.uses++;
      return json(res, 200, { familyId: family.familyId, members: publicMembers(family) });
    }
    if (req.method === 'POST' && req.url === '/v1/auth/challenge') {
      const b = await read(req);
      const family = families.get(b.familyId);
      const dissolution = dissolvedFamilies.get(String(b.familyId));
      if (!family && dissolution) return json(res, 410, {
        code: 'FAMILY_DISSOLVED', error: 'Family dissolved by owner',
        dissolution,
      });
      const revocation = revokedMemberships.get(String(b.familyId) + ':' + String(b.deviceId));
      if (revocation) {
        return json(res, 403, {
          code: 'MEMBERSHIP_REVOKED', error: 'Membership revoked',
          ...(revocation.statement && revocation.signature
            ? { revocation: { statement: revocation.statement, signature: revocation.signature } }
            : {}),
        });
      }
      if (!family) return json(res, 404, { code: 'FAMILY_NOT_FOUND', error: 'Family not found on relay' });
      if (!member(family, b.deviceId) || !['members', 'publish', 'snapshot', 'key-register', 'key-read', 'key-send', 'revoke', 'leave', 'dissolve', 'rotation-complete', 'key-ready', 'key-status', 'invite-create'].includes(b.action)) return json(res, 403, { error: 'Not a family member' });
      pruneExpiredChallenges(challenges);
      const nonce = randomUUID();
      challenges.set(nonce, { deviceId: b.deviceId, familyId: b.familyId, action: b.action, expiresAt: Date.now() + 60_000 });
      return json(res, 200, { nonce });
    }
    const match = req.url?.match(/^\/v1\/families\/([^/]+)\/(members|locations|snapshot|key-register|key-read|key-send|revoke|leave|dissolve|rotation-complete|key-ready|key-status|invite-create)$/);
    if (!match) return json(res, 404, { error: 'Not found' });
    const family = families.get(decodeURIComponent(match[1]));
    if (!family) return json(res, 404, { error: 'Not found' });
    const action = match[2] === 'locations' ? 'publish' : match[2];
    const bodyText = req.method === 'POST' ? await (async () => {
      const chunks = [];
      for await (const chunk of req) {
        chunks.push(chunk);
        if (chunks.reduce((sum, value) => sum + value.length, 0) > 32768) throw Error('Request too large');
      }
      return Buffer.concat(chunks).toString('utf8');
    })() : '';
    const authenticationFailure = authenticate(req, family, action, bodyText);
    if (authenticationFailure) {
      const safePath = req.url.replace(/\/v1\/families\/[^/]+/, '/v1/families/:familyId');
      console.warn('[Relay] Authentication failed', req.method, safePath,
        `deviceId=${req.headers['x-device-id'] || 'missing'}`,
        typeof authenticationFailure === 'string' ? authenticationFailure : authenticationFailure.reason);
      return json(res, 403, {
        error: 'Authentication failed',
        ...(typeof authenticationFailure === 'string' ? {} : { diagnostics: authenticationFailure.diagnostics }),
      });
    }
    if (req.method === 'POST' && action === 'invite-create') {
      if (req.headers['x-device-id'] !== family.ownerDeviceId) {
        return json(res, 403, { error: 'Only owner can create invitations' });
      }
      return json(res, 200, newInvite(family.familyId));
    }
    if (req.method === 'POST' && action === 'key-ready') {
      const b = JSON.parse(bodyText);
      if (b.epoch !== family.keyEpoch || typeof b.confirmation !== 'string' ||
          !/^[A-Za-z0-9+/]{43}=$/.test(b.confirmation)) {
        return json(res, 400, { error: 'Invalid key confirmation' });
      }
      const deviceId = req.headers['x-device-id'];
      family.ready.set(deviceId, { epoch: b.epoch, confirmation: b.confirmation });
      return json(res, 200, { ok: true });
    }
    if (req.method === 'GET' && action === 'key-status') {
      const active = [...family.members.keys()];
      const confirmations = active.map(id => family.ready.get(id))
        .filter(entry => entry?.epoch === family.keyEpoch);
      const complete = confirmations.length === active.length &&
        confirmations.every(entry => entry.confirmation === confirmations[0].confirmation);
      return json(res, 200, {
        epoch: family.keyEpoch,
        readyDeviceIds: active.filter(id => family.ready.get(id)?.epoch === family.keyEpoch),
        allReady: complete && !family.rotationRequired,
      });
    }
    if (req.method === 'POST' && action === 'key-register') {
      const b = JSON.parse(bodyText);
      if (!validKey(b.exchangePublicKey) || typeof b.bindingSignature !== 'string') return json(res, 400, { error: 'Invalid exchange key' });
      const sender = req.headers['x-device-id'];
      const entry = family.members.get(sender);
      const message = JSON.stringify(['exchange-key-v1', family.familyId, sender, b.exchangePublicKey]);
      const verified = verify('sha256', Buffer.from(message), createPublicKey({ key: Buffer.from(entry.publicKey, 'base64'), format: 'der', type: 'spki' }), Buffer.from(b.bindingSignature, 'base64'));
      if (!verified) return json(res, 403, { error: 'Exchange key binding failed' });
      entry.exchangePublicKey = b.exchangePublicKey;
      entry.bindingSignature = b.bindingSignature;
      return json(res, 200, { ok: true });
    }
    if (req.method === 'GET' && action === 'key-read') return json(res, 200, {
      keyEpoch: family.keyEpoch,
      ownerDeviceId: family.ownerDeviceId,
      rotationRequired: !!family.rotationRequired,
      members: [...family.members].filter(([, m]) => m.exchangePublicKey).map(([deviceId, m]) => ({
        deviceId, identityPublicKey: m.publicKey, exchangePublicKey: m.exchangePublicKey, bindingSignature: m.bindingSignature,
      })),
      packages: [...family.keyPackages.values()].filter(p => p.recipientDeviceId === req.headers['x-device-id']),
    });
    if (req.method === 'POST' && action === 'key-send') {
      const b = JSON.parse(bodyText);
      if (req.headers['x-device-id'] !== family.ownerDeviceId) return json(res, 403, { error: 'Only owner may distribute keys' });
      if (b.epoch !== family.keyEpoch || !family.members.has(b.recipientDeviceId) || b.recipientDeviceId === family.ownerDeviceId || typeof b.nonce !== 'string' || typeof b.ciphertext !== 'string') return json(res, 400, { error: 'Invalid key package' });
      const senderDeviceId = req.headers['x-device-id'];
      family.keyPackages.set(b.recipientDeviceId, { recipientDeviceId: b.recipientDeviceId, nonce: b.nonce, ciphertext: b.ciphertext, senderDeviceId, epoch: family.keyEpoch });
      return json(res, 200, { ok: true });
    }
    if (req.method === 'POST' && action === 'rotation-complete') {
      if (req.headers['x-device-id'] !== family.ownerDeviceId) return json(res, 403, { error: 'Owner required' });
      const b = JSON.parse(bodyText);
      if (!family.rotationRequired || b.epoch !== family.keyEpoch) return json(res, 409, { error: 'Invalid rotation epoch' });
      for (const deviceId of family.members.keys()) {
        if (deviceId !== family.ownerDeviceId && family.keyPackages.get(deviceId)?.epoch !== family.keyEpoch)
          return json(res, 409, { error: 'Missing key package for member' });
      }
      family.rotationRequired = false;
      return json(res, 200, { keyEpoch: family.keyEpoch, rotationRequired: false });
    }
    if (req.method === 'POST' && action === 'dissolve') {
      if (req.headers['x-device-id'] !== family.ownerDeviceId) return json(res, 403, { error: 'Owner required' });
      const b = JSON.parse(bodyText);
      const statement = b.statement;
      if (!statement || statement.version !== 1 || statement.action !== 'dissolve' ||
          statement.familyId !== family.familyId ||
          statement.ownerDeviceId !== family.ownerDeviceId ||
          statement.keyEpoch !== family.keyEpoch ||
          typeof b.signature !== 'string') return json(res, 400, { error: 'Invalid dissolution statement' });
      const message = JSON.stringify(['family-dissolution-v1', statement.familyId,
        statement.ownerDeviceId, statement.keyEpoch]);
      let verified = false;
      try {
        verified = verify('sha256', Buffer.from(message),
          createPublicKey({ key: Buffer.from(family.members.get(family.ownerDeviceId).publicKey, 'base64'),
            format: 'der', type: 'spki' }), Buffer.from(b.signature, 'base64'));
      } catch {}
      if (!verified) return json(res, 403, { error: 'Invalid owner dissolution signature' });
      dissolvedFamilies.set(family.familyId, { statement, signature: b.signature });
      families.delete(family.familyId);
      for (const [inviteCode, invite] of invites) {
        if (invite.familyId === family.familyId) invites.delete(inviteCode);
      }
      for (const [nonce, challenge] of challenges) {
        if (challenge.familyId === family.familyId) challenges.delete(nonce);
      }
      return json(res, 200, { ok: true });
    }
    if (req.method === 'POST' && action === 'leave') {
      const departing = req.headers['x-device-id'];
      if (departing === family.ownerDeviceId) return json(res, 403, { error: 'Owner must dissolve family' });
      if (!family.members.delete(departing)) return json(res, 403, { error: 'Not a member' });
      revokedMemberships.set(family.familyId + ':' + departing, true);
      family.keyPackages.clear();
      family.latest.clear();
      family.keyEpoch++;
      family.ready.clear();
      family.rotationRequired = true;
      return json(res, 200, { ok: true, keyEpoch: family.keyEpoch, rotationRequired: true });
    }
    if (req.method === 'POST' && action === 'revoke') {
      if (req.headers['x-device-id'] !== family.ownerDeviceId) return json(res, 403, { error: 'Owner required' });
      const b = JSON.parse(bodyText);
      if (!family.members.has(b.deviceId) || b.deviceId === family.ownerDeviceId) return json(res, 400, { error: 'Invalid member' });
      const statement = b.statement;
      if (!statement || statement.version !== 1 || statement.action !== 'revoke' ||
          statement.familyId !== family.familyId ||
          statement.ownerDeviceId !== family.ownerDeviceId ||
          statement.memberDeviceId !== b.deviceId ||
          statement.keyEpoch !== family.keyEpoch + 1 ||
          typeof b.signature !== 'string') {
        return json(res, 400, { error: 'Invalid revocation statement' });
      }
      const statementMessage = JSON.stringify([
        'family-revocation-v1', statement.familyId, statement.ownerDeviceId,
        statement.memberDeviceId, statement.keyEpoch,
      ]);
      let validStatement = false;
      try {
        validStatement = verify('sha256', Buffer.from(statementMessage),
          createPublicKey({ key: Buffer.from(family.members.get(family.ownerDeviceId).publicKey, 'base64'),
            format: 'der', type: 'spki' }), Buffer.from(b.signature, 'base64'));
      } catch {}
      if (!validStatement) return json(res, 403, { error: 'Invalid owner revocation signature' });
      family.members.delete(b.deviceId);
      revokedMemberships.set(family.familyId + ':' + b.deviceId, { statement, signature: b.signature });
      family.keyPackages.clear();
      family.latest.clear();
      family.keyEpoch++;
      family.ready.clear();
      family.rotationRequired = true;
      return json(res, 200, { keyEpoch: family.keyEpoch, rotationRequired: true });
    }
    if (req.method === 'GET' && action === 'members') return json(res, 200, { familyId: family.familyId, members: publicMembers(family) });
    if (req.method === 'GET' && action === 'snapshot') {
      pruneStaleLocations(family.latest);
      return json(res, 200, { familyId: family.familyId, devices: [...family.latest.values()] });
    }
    if (req.method === 'POST' && action === 'publish') {
      if (family.rotationRequired) return json(res, 409, { error: 'Key rotation required' });
      const b = JSON.parse(bodyText);
      const e = b.envelope;
      const now = Date.now();
      if (!e || e.version !== 1 || e.kind !== 'location' || e.familyId !== family.familyId || e.senderDeviceId !== req.headers['x-device-id'] || typeof e.messageId !== 'string' || e.messageId.length < 1 || e.messageId.length > 128 || typeof e.ciphertext !== 'string' || !/^[A-Za-z0-9+/]+={0,2}$/.test(e.ciphertext) || e.ciphertext.length < 24 || e.ciphertext.length > 8192 || typeof e.nonce !== 'string' || !/^[A-Za-z0-9+/]{16}$/.test(e.nonce) || !Number.isSafeInteger(e.sentAtMs) || e.sentAtMs > now + 60_000 || now - e.sentAtMs > LOCATION_FRESHNESS_MS) return json(res, 400, { error: 'Invalid envelope' });
      pruneStaleLocations(family.latest, now);
      const previous = family.latest.get(e.senderDeviceId);
      if (previous && e.sentAtMs <= previous.envelope.sentAtMs) return json(res, 409, { error: 'Stale location' });
      family.latest.set(e.senderDeviceId, { deviceId: e.senderDeviceId, envelope: e, receivedAtMs: Date.now() });
      return json(res, 200, { ok: true });
    }
    return json(res, 405, { error: 'Method not allowed' });
  } catch { return json(res, 400, { error: 'Invalid request' }); }
}).listen(port, '0.0.0.0', () => console.log('Family relay listening on port ' + port));
