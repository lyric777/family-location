export function pruneExpiredChallenges(challenges, now = Date.now()) {
  let removed = 0;
  for (const [nonce, challenge] of challenges) {
    if (challenge.expiresAt <= now) {
      challenges.delete(nonce);
      removed++;
    }
  }
  return removed;
}
