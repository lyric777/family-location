import test from 'node:test';
import assert from 'node:assert/strict';
import { LOCATION_FRESHNESS_MS, pruneStaleLocations } from '../scripts/location-store.mjs';

test('prunes stale and invalid relay location cache entries', () => {
  const now = 1_000_000;
  const locations = new Map([
    ['fresh', { envelope: { sentAtMs: now - 60_000 } }],
    ['boundary', { envelope: { sentAtMs: now - LOCATION_FRESHNESS_MS } }],
    ['stale', { envelope: { sentAtMs: now - LOCATION_FRESHNESS_MS - 1 } }],
    ['future', { envelope: { sentAtMs: now + 60_001 } }],
    ['invalid', { envelope: {} }],
  ]);

  assert.equal(pruneStaleLocations(locations, now), 3);
  assert.deepEqual([...locations.keys()], ['fresh', 'boundary']);
});
