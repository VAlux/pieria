import { describe, expect, it } from 'vitest';
import { profileUrl, subPath, switchedPath } from './routes';

describe('profile urls', () => {
  it('encodes the profile and joins sub paths', () => {
    expect(profileUrl('a b')).toBe('/p/a%20b');
    expect(profileUrl('pieria', '/memories')).toBe('/p/pieria/memories');
    expect(subPath('/p/pieria/memories/abc')).toBe('memories/abc');
    expect(subPath('/p/pieria')).toBe('');
  });

  it('keeps the section but drops item ids when switching profiles', () => {
    expect(switchedPath('/p/pieria/memories/abc', 'other')).toBe('/p/other/memories');
    expect(switchedPath('/p/pieria/wiki/topic-1', 'other')).toBe('/p/other/wiki');
    expect(switchedPath('/p/pieria', 'other')).toBe('/p/other');
    expect(switchedPath('/p/a/sources/s1', 'b')).toBe('/p/b/sources');
    expect(switchedPath('/p/a/models', 'b')).toBe('/p/b/models');
  });
});
