import test from 'node:test';
import assert from 'node:assert/strict';
import { pruneUsedOrExpiredInvites } from '../scripts/invite-store.mjs';

test('prunes used and expired invites while retaining live invitations', () => {
  const invites = new Map([
    ['USED01', { familyId: 'fam_a', expiresAt: 2_000, uses: 1 }],
    ['EXPIRED', { familyId: 'fam_b', expiresAt: 1_000, uses: 0 }],
    ['BOUNDARY', { familyId: 'fam_c', expiresAt: 1_000, uses: 0 }],
    ['LIVE01', { familyId: 'fam_d', expiresAt: 1_001, uses: 0 }],
  ]);

  assert.equal(pruneUsedOrExpiredInvites(invites, 1_000), 3);
  assert.deepEqual([...invites.keys()], ['LIVE01']);
  assert.equal(pruneUsedOrExpiredInvites(invites, 1_000), 0);
});
