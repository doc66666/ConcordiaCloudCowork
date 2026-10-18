// Deterministic, non-empty Yjs V1 edits; invoked outside the measured interval.
import * as Y from 'yjs';

const [writers, edits, chars] = process.argv.slice(2, 5).map(Number);
const label = process.argv[5] ?? '';
if (!/^[a-z0-9]{0,4}$/.test(label)) throw new Error('Optional document label must be 0..4 lowercase letters/digits');
if (!Number.isInteger(writers) || writers < 2 || writers > 8 ||
    !Number.isInteger(edits) || edits < 1 || edits > 200 ||
    !Number.isInteger(chars) || chars < 16 || chars > 1024) {
  throw new Error('Expected writers=2..8, edits=1..200, chars=16..1024');
}
const merged = new Y.Doc();
const updates = [];
for (let writer = 0; writer < writers; writer++) {
  const doc = new Y.Doc();
  doc.clientID = writer + 1;
  const row = [];
  doc.on('update', update => {
    row.push(Buffer.from(update).toString('base64'));
    Y.applyUpdate(merged, update);
  });
  for (let edit = 0; edit < edits; edit++) {
    const text = `${label ? label + ':' : ''}${writer}:${edit}:`.padEnd(chars, String.fromCharCode(97 + writer));
    doc.getText('content').insert(doc.getText('content').length, text);
  }
  updates.push(row);
  doc.destroy();
}
console.log(JSON.stringify({ updates, expectedText: merged.getText('content').toString() }));
merged.destroy();
