import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createDatabase } from '../server.mjs';
import { evaluatePolicySearch } from '../src/retrieval/policy-search.mjs';

const projectRoot = fileURLToPath(new URL('..', import.meta.url));
const cases = JSON.parse(readFileSync(join(projectRoot, 'data', 'policy-eval.json'), 'utf8'));
const db = createDatabase(':memory:');

try {
  const report = evaluatePolicySearch(db, cases, { k: 3, asOf: '2026-08-28' });
  console.log(JSON.stringify(report, null, 2));
  if (report.top1Accuracy < 0.8 || report.recallAtK < 0.8 || report.noAnswerRecall < 1) process.exitCode = 1;
} finally {
  db.close();
}
