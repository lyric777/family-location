import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';

const appSource = await readFile(new URL('../app/index.tsx', import.meta.url), 'utf8');
const mapSource = await readFile(new URL('../app/components/FamilyLocationMap.tsx', import.meta.url), 'utf8');

test('family screen separates local sharing status from family location receiving', () => {
  assert.match(appSource, /This phone sharing:/);
  assert.match(appSource, /Family locations are received while this screen is open/);
  assert.match(appSource, /Family location receive:/);
  assert.doesNotMatch(appSource, /Sync family key/);
  assert.doesNotMatch(appSource, /Manual location test/);
  assert.doesNotMatch(appSource, /Publish my location \(test\)/);
  assert.doesNotMatch(appSource, /Read family locations \(test\)/);
  assert.doesNotMatch(appSource, /publishCurrentLocation|readFamilyLocations/);
});

test('family screen receives peer locations independently from local upload status', () => {
  assert.match(appSource, /FamilyLocation\.receiveFamilyLocations\(\)/);
  assert.match(appSource, /const now = Date\.now\(\);[\s\S]*?locations: \(current\.peerLocations \?\? \[\]\)/);
  assert.doesNotMatch(appSource, /if \(current\.locationSyncStatus === 'SYNCED' \|\| current\.locationSyncStatus === 'SYNCED_WITH_SKIPS'\)/);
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

test('family screen displays received family locations on an OpenStreetMap-based map', () => {
  assert.match(appSource, /<FamilyLocationMap locations=\{peerLocations\.locations\} \/>/);
  assert.match(mapSource, /@maplibre\/maplibre-react-native/);
  assert.match(mapSource, /androidView="texture"/);
  assert.match(mapSource, /tiles\.openfreemap\.org\/styles\/liberty/);
  assert.match(mapSource, /© OpenStreetMap contributors/);
  assert.match(mapSource, /FamilyLocation\/0\.1/);
  assert.match(mapSource, /onDidFailLoadingMap/);
});

test('family screen explains when the active family has no fresh peer locations', () => {
  assert.match(
    appSource,
    /family\.familyId && peerLocations\.familyId === family\.familyId && peerLocations\.locations\.length === 0[\s\S]*?No fresh family locations are available right now\./,
  );
});
