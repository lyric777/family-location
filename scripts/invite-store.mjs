export function pruneUsedOrExpiredInvites(invites, now = Date.now()) {
  let removed = 0;
  for (const [inviteCode, invite] of invites) {
    if (invite.uses >= 1 || invite.expiresAt <= now) {
      invites.delete(inviteCode);
      removed++;
    }
  }
  return removed;
}
