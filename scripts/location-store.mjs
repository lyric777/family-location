export const LOCATION_FRESHNESS_MS = 5 * 60_000;

export function pruneStaleLocations(locations, now = Date.now(), maxAgeMs = LOCATION_FRESHNESS_MS) {
  let removed = 0;
  for (const [deviceId, entry] of locations) {
    const sentAtMs = entry?.envelope?.sentAtMs;
    if (!Number.isSafeInteger(sentAtMs) || now - sentAtMs > maxAgeMs || sentAtMs > now + 60_000) {
      locations.delete(deviceId);
      removed++;
    }
  }
  return removed;
}
