/** URL helpers. Every console route is profile-scoped: /p/:profile/... under the /console basename. */

export function profileRoot(profile: string): string {
  return `/p/${encodeURIComponent(profile)}`;
}

export function profileUrl(profile: string, sub = ''): string {
  const clean = sub.replace(/^\/+/, '');
  return clean ? `${profileRoot(profile)}/${clean}` : profileRoot(profile);
}

/** Path below the profile segment, e.g. "memories/abc" for /p/pieria/memories/abc. */
export function subPath(pathname: string): string {
  const match = /^\/p\/[^/]+\/?(.*)$/.exec(pathname);
  return match ? match[1] : '';
}

/**
 * Keeps the user on the same kind of screen when switching profiles; drops item ids that only
 * make sense inside the old profile (a memory, a wiki page, an audit event).
 */
export function switchedPath(pathname: string, profile: string): string {
  const section = subPath(pathname).split('/')[0] ?? '';
  const keep = ['now', 'overview', 'memories', 'recall', 'activity', 'tasks', 'sources', 'documents', 'wiki', 'graph', 'config', 'models', 'settings'];
  return profileUrl(profile, keep.includes(section) ? section : '');
}
