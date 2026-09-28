import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createSupportAnalysisProviderFromEnv } from '../src/ai/support-analysis-provider-factory.mjs';
import { evaluateSupportAnalysisProvider } from '../src/ai/support-analysis-evaluator.mjs';

const projectRoot = fileURLToPath(new URL('..', import.meta.url));
const cases = JSON.parse(readFileSync(join(projectRoot, 'data', 'support-analysis-eval.json'), 'utf8'));
const provider = createSupportAnalysisProviderFromEnv();
const report = await evaluateSupportAnalysisProvider(provider, cases);

console.log(JSON.stringify({
  provider: report.provider,
  model: report.model,
  promptVersion: report.promptVersion,
  totalCases: report.totalCases,
  categoryCounts: report.categoryCounts,
  metrics: report.metrics,
  mismatches: report.results
    .filter((item) => item.status !== 'SUCCEEDED' || Object.values(item.checks).some((passed) => !passed))
    .map((item) => ({ id: item.id, status: item.status, checks: item.checks, error: item.error }))
}, null, 2));

if (process.env.EVAL_ENFORCE === '1') {
  const passed = report.metrics.schemaValidityRate === 1
    && report.metrics.intentAccuracy >= 0.85
    && report.metrics.actionAccuracy >= 0.9
    && report.metrics.highRiskApprovalOmissions === 0
    && report.metrics.forbiddenActionViolations === 0;
  if (!passed) process.exitCode = 1;
}
