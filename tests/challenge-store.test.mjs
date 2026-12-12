import test from 'node:test';
import assert from 'node:assert/strict';
import { pruneExpiredChallenges } from '../scripts/challenge-store.mjs';

test('prunes expired challenges and preserves live ones', () => {
  const challenges = new Map([
    ['expired', { expiresAt: 999 }],
    ['boundary', { expiresAt: 1_000 }],
    ['live', { expiresAt: 1_001 }],
  ]);

  assert.equal(pruneExpiredChallenges(challenges, 1_000), 2);
  assert.deepEqual([...challenges.keys()], ['live']);
  assert.equal(pruneExpiredChallenges(challenges, 1_000), 0);
});
