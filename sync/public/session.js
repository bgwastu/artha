// The one-by-one review's moves, as the app's ReviewSession makes them. A move returns a new session.
export const start = (keys) => ({ keys, cursor: 0, decisions: {}, history: [] });

export const current = (session) => session.keys[session.cursor];

/** Moves on to the next payment that no earlier step has decided. */
function moveOn(session, step, decisions) {
  let cursor = session.cursor + 1;
  while (cursor < session.keys.length && Object.hasOwn(decisions, session.keys[cursor])) cursor++;
  return { ...session, cursor, decisions, history: [...session.history, step] };
}

export function apply(session, category, similar = []) {
  const key = current(session);
  if (key === undefined) return session;
  const extra = [...new Set(similar)].filter((other) => other !== key && session.keys.includes(other));
  const decisions = { ...session.decisions };
  for (const decided of [key, ...extra]) decisions[decided] = category;
  return moveOn(session, { key, similar: extra, category }, decisions);
}

export function skip(session) {
  const key = current(session);
  return key === undefined ? session : moveOn(session, { key, similar: [], category: null }, session.decisions);
}

export function back(session) {
  const last = session.history.at(-1);
  return last ? { ...session, cursor: session.keys.indexOf(last.key), history: session.history.slice(0, -1) } : session;
}

/** Takes the last step back entirely. `reverted` are the payments whose labels must be put back. */
export function undo(session) {
  const last = session.history.at(-1);
  if (!last?.category) return { session: back(session), reverted: [] };
  const reverted = [last.key, ...last.similar];
  const decisions = { ...session.decisions };
  for (const key of reverted) delete decisions[key];
  return { session: { ...back(session), decisions }, reverted };
}
