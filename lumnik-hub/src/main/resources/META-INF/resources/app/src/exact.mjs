// Numbers past what JavaScript holds exactly (#2702): two pallet codes of 18 digits read as one, and neither opened its
// record. The hub sends them as JSON numbers; here such a literal is read as its text, which the lists show, the links and
// the filters send back, and the figures format. Any other number is read as before.
//
// JSON.parse's own source text (`context.source`) would do it, but not in every browser the app installs on: the literals
// are put between quotes before the parse, one way for all.

// One JSON token at a time: a string, whole, so that no digit inside one is taken for a number; or a number.
const TOKENS = /"[^"\\]*(?:\\.[^"\\]*)*"|-?\d+(?:\.\d+)?(?:[eE][-+]?\d+)?/g;

/** Past this, an integer may not be the one written, nor a decimal its whole part. A float the hub writes 1.0E30 is one. */
function lost(literal) {
  return literal.length > 15 && !/[eE]/.test(literal) && Math.abs(Number(literal)) > Number.MAX_SAFE_INTEGER;
}

/** JSON.parse, each number JavaScript cannot hold kept as the text the hub wrote. */
export function parseJson(text) {
  return JSON.parse(text.replace(TOKENS, (t) => (t[0] !== '"' && lost(t) ? `"${t}"` : t)));
}

/** Whether `v` is such a number's text: what a figure formats without going through a JavaScript number. */
export function isExact(v) {
  return typeof v === 'string' && /^-?\d+(?:\.\d+)?$/.test(v) && lost(v);
}

/** The digits of `text`, one isExact names, grouped and pointed as `format` writes a number; `least` decimals at least. */
export function exactFigure(text, format, least = 0) {
  const [whole, decimals = ''] = text.split('.');
  const shown = decimals.padEnd(least, '0');
  const point = format.formatToParts(0.5).find((p) => p.type === 'decimal');
  return format.format(BigInt(whole)) + (shown === '' ? '' : (point ? point.value : '.') + shown);
}
