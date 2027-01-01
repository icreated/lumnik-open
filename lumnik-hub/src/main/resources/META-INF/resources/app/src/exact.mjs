// Numbers past what JavaScript holds exactly (#2702): two pallet codes of 18 digits read as one, and neither opened its
// record. The hub sends them as JSON numbers; here such a literal is read as its text, which the lists show, the links and
// the filters send back, and the figures format. A view's decimals are all kept the same way (#2885); everywhere else a
// number computed with, as a metric's average, is read as before.
//
// JSON.parse's own source text (`context.source`) would do it, but not in every browser the app installs on: the literals
// are put between quotes before the parse, one way for all.

// One JSON token at a time: a string, whole, so that no digit inside one is taken for a number; or a number.
const TOKENS = /"[^"\\]*(?:\\.[^"\\]*)*"|-?\d+(?:\.\d+)?(?:[eE][-+]?\d+)?/g;

/** Past this, an integer may not be the one written, nor a decimal its whole part. A float the hub writes 1.0E30 is one. */
function lost(literal) {
  return literal.length > 15 && !/[eE]/.test(literal) && Math.abs(Number(literal)) > Number.MAX_SAFE_INTEGER;
}

/** A decimal: a point and no exponent, or an exponent under zero. Java writes 1.2E7 for a whole double: that one is no decimal. */
const isDecimal = (literal) => /^[^eE]*\.[^eE]*$|[eE]-/.test(literal);

/**
 * JSON.parse, each number JavaScript cannot hold kept as the text the hub wrote. With `decimals`, for a body whose figures
 * are shown and not computed with, every decimal is its text, 1E-7 as the hub wrote it: a key goes back so.
 */
export function parseJson(text, { decimals = false } = {}) {
  const kept = decimals ? (t) => lost(t) || isDecimal(t) : lost;
  return JSON.parse(text.replace(TOKENS, (t) => (t[0] !== '"' && kept(t) ? `"${t}"` : t)));
}

/** 0.0000001 for 1E-7, every digit kept: how a figure is shown; as it is past two digits of exponent, or without one. */
export function plain(literal) {
  const m = /^(-?)(\d+)(?:\.(\d+))?[eE]-0?([1-9]\d?)$/.exec(literal);
  if (!m) return literal;
  const [, sign, whole, decimals = '', exponent] = m;
  const places = decimals.length + Number(exponent);
  const all = (whole + decimals).padStart(places + 1, '0');
  return `${sign}${all.slice(0, -places)}.${all.slice(-places)}`;
}

/** Whether `v` is a plain number written as text, as an entity's figure or one parseJson kept. */
export function isNumberText(v) {
  return typeof v === 'string' && /^-?\d+(?:\.\d+)?$/.test(v);
}

/** Whether `v` is such a number's text: what a figure formats without going through a JavaScript number. */
export function isExact(v) {
  return isNumberText(v) && lost(v);
}

/** The digits of `text`, a plain number, grouped and pointed as `format` writes one; `least` decimals at least. */
export function exactFigure(text, format, least = 0) {
  const [whole, decimals = ''] = text.split('.');
  const shown = decimals.padEnd(least, '0');
  const point = format.formatToParts(0.5).find((p) => p.type === 'decimal');
  const n = BigInt(whole);
  return format.format(n === 0n && whole[0] === '-' ? -0 : n)   // a BigInt holds no -0: -0.05 would lose its sign
    + (shown === '' ? '' : (point ? point.value : '.') + shown.replace(/\d/g, (d) => format.format(Number(d))));
}
