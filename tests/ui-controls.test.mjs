import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';

const appSource = await readFile(new URL('../app/index.tsx', import.meta.url), 'utf8');

test('family screen keeps native sync status without temporary manual controls', () => {
  assert.match(appSource, /Native location sync:/);
  assert.doesNotMatch(appSource, /Sync family key/);
  assert.doesNotMatch(appSource, /Manual location test/);
  assert.doesNotMatch(appSource, /Publish my location \(test\)/);
  assert.doesNotMatch(appSource, /Read family locations \(test\)/);
  assert.doesNotMatch(appSource, /publishCurrentLocation|readFamilyLocations/);
});

test('family screen clears peer locations when native sync is not complete', () => {
  assert.match(
    appSource,
    /if \(current\.locationSyncStatus === 'SYNCED' \|\| current\.locationSyncStatus === 'SYNCED_WITH_SKIPS'\)[\s\S]*?else \{\s*setPeerLocations\(\{ familyId: familyRef\.current\.familyId, locations: \[\] \}\);/,
  );
});

test('family screen hides peer locations outside the native freshness window', () => {
  assert.match(appSource, /MAX_PEER_LOCATION_AGE_MS = 5 \* 60_000/);
  assert.match(appSource, /MAX_PEER_LOCATION_FUTURE_MS = 60_000/);
  assert.match(appSource, /Number\.isSafeInteger\(item\.timestampMs\)[\s\S]*?item\.timestampMs <= now \+ MAX_PEER_LOCATION_FUTURE_MS[\s\S]*?now - item\.timestampMs <= MAX_PEER_LOCATION_AGE_MS/);
});

test('family screen only renders peer locations cached for the active family', () => {
  assert.match(appSource, /familyId: string \| null;[\s\S]*?locations: \{/);
  assert.match(appSource, /familyId: familyRef\.current\.familyId,[\s\S]*?locations: \(current\.peerLocations \?\? \[\]\)/);
  assert.match(appSource, /peerLocations\.familyId === family\.familyId \? peerLocations\.locations : \[\]/);
});

test('family screen explains when the active family has no fresh peer locations', () => {
  assert.match(
    appSource,
    /family\.familyId && peerLocations\.familyId === family\.familyId && peerLocations\.locations\.length === 0[\s\S]*?No fresh family locations yet\./,
  );
});
