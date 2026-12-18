import { test, afterEach } from 'node:test';
import assert from 'node:assert/strict';
import { locale, setLocale, numberFormat, dateFormat } from '../../main/resources/META-INF/resources/app/src/locale.mjs';

// #2524: the tenant's locale, read once from /me (#2522's display), writes every number and date the app shows.

afterEach(() => setLocale(null));

test('locale: fr-FR without a display, as before', () => {
  assert.equal(locale(), 'fr-FR');
  assert.equal(numberFormat().format(1234.5), '1 234,5');
});

test('setLocale: the tenant\'s, as /me says it', () => {
  setLocale('en-US');
  assert.equal(locale(), 'en-US');
  assert.equal(numberFormat().format(1234.5), '1,234.5');
  setLocale('de-DE');
  assert.equal(numberFormat().format(1234.5), '1.234,5');
});

test('setLocale: nothing a browser can write numbers in keeps fr-FR', () => {
  for (const tag of [null, undefined, '', '   ', ' en-US ', 'not a locale', 'xx-XX', 42, {}]) {
    setLocale('en-US');
    setLocale(tag);
    assert.equal(locale(), 'fr-FR', JSON.stringify(tag));
  }
});

test('numberFormat and dateFormat: one per locale and options, made once', () => {
  const n = numberFormat({ maximumFractionDigits: 1 });
  assert.equal(numberFormat({ maximumFractionDigits: 1 }), n);
  const d = dateFormat({ dateStyle: 'short', timeZone: 'UTC' });
  assert.equal(dateFormat({ dateStyle: 'short', timeZone: 'UTC' }), d);
  setLocale('en-US');
  assert.notEqual(numberFormat({ maximumFractionDigits: 1 }), n);
  assert.equal(dateFormat({ dateStyle: 'short', timeZone: 'UTC' }).format(new Date('2026-11-23T12:00:00Z')), '11/23/26');
});
