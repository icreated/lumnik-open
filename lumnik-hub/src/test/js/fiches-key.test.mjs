import { test } from 'node:test';
import assert from 'node:assert/strict';
import { parseJson } from '../../main/resources/META-INF/resources/app/src/exact.mjs';
import { Cards } from '../../main/resources/META-INF/resources/app/src/components/cards.mjs';
import { Table } from '../../main/resources/META-INF/resources/app/src/components/table.mjs';

/** Every onClick of a tree htm drew, components not run. */
function clicks(node, out = []) {
  if (Array.isArray(node)) node.forEach((n) => clicks(n, out));
  else if (node && node.props) {
    if (node.props.onClick) out.push(node.props.onClick);
    clicks(node.props.children, out);
  }
  return out;
}

// #2867: the key a tap sends, from the number as the hub's JSON writes it. ViewDetailReaderIT opens a record with each of
// these keys: change one here, change it there.
const KEYS = [
  ['1E-7', '1E-7'], ['0.0000001', '0.0000001'], ['-1.500E-7', '-1.500E-7'], ['1E-40', '1E-40'], ['1.0E300', '1e+300'], ['1.0E21', '1e+21'],
  ['1500.00', '1500.00'], ['0.1', '0.1'], ['123456789012345678', '123456789012345678'], ['"2026-07-01T00:00:00Z"', '2026-07-01T00:00:00Z'],
];

for (const [name, List] of [['cards', Cards], ['table', Table]]) {
  test(`${name}: the key a tap sends for a number the hub wrote`, () => {
    for (const [literal, key] of KEYS) {
      const opened = [];
      const { rows } = parseJson(`{"rows":[{"k":${literal}}]}`, { decimals: true });
      clicks(List({ columns: [{ name: 'k', label: 'K' }], rows, links: [], onFollow() {}, onOpen: (k) => opened.push(k) }))[0]({});
      assert.deepEqual(opened, [key], literal);
    }
  });
}
