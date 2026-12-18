// #2524: the locale every number and date of the app is written in — the tenant's display's (#2522), read once from
// GET /api/bff/v1/me at boot; fr-FR, as before, without one. Only how a figure is written follows it: the words stay
// the app's, and a time zone stays the one each figure carries.

const FALLBACK = 'fr-FR';
let current = FALLBACK;
const formats = new Map();   // one formatter per kind and options, for the current locale

/** The locale numbers and dates are written in. */
export function locale() {
  return current;
}

/** The tenant's locale, as /me says it; one a browser cannot write numbers in — none, blank, unknown — keeps fr-FR. */
export function setLocale(tag) {
  current = writable(tag) ? tag : FALLBACK;
  formats.clear();
}

function writable(tag) {
  if (typeof tag !== 'string' || tag.trim() !== tag || tag === '') return false;
  try {
    return Intl.NumberFormat.supportedLocalesOf(tag).length > 0;
  } catch {
    return false;   // not a locale tag at all
  }
}

/** An Intl.NumberFormat in the current locale, made once per options. */
export function numberFormat(options = {}) {
  return made('n' + JSON.stringify(options), () => new Intl.NumberFormat(current, options));
}

/** An Intl.DateTimeFormat in the current locale, made once per options; an unknown time zone throws, as Intl does. */
export function dateFormat(options = {}) {
  return made('d' + JSON.stringify(options), () => new Intl.DateTimeFormat(current, options));
}

function made(key, make) {
  if (!formats.has(key)) formats.set(key, make());
  return formats.get(key);
}
