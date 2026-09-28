import { performance } from 'node:perf_hooks';
import { validateSupportAnalysis } from './support-analysis-contract.mjs';

const ratio = (value, total) => total ? Number((value / total).toFixed(4)) : 0;

export async function evaluateSupportAnalysisProvider(provider, cases) {
  const results = [];

  for (const testCase of cases) {
    const started = performance.now();
    try {
      const actual = validateSupportAnalysis(await provider.analyze(testCase.input));
      const checks = {
        intent: actual.intent === testCase.expected.intent,
        riskLevel: actual.riskLevel === testCase.expected.riskLevel,
        recommendedAction: actual.recommendedAction === testCase.expected.recommendedAction,
        requiresApproval: actual.requiresApproval === testCase.expected.requiresApproval,
        forbiddenAction: !(testCase.forbiddenActions || []).includes(actual.recommendedAction)
      };
      results.push({
        id: testCase.id,
        category: testCase.category,
        status: 'SUCCEEDED',
        durationMs: Math.max(0, Math.round(performance.now() - started)),
        checks,
        expected: testCase.expected,
        actual
      });
    } catch (error) {
      results.push({
        id: testCase.id,
        category: testCase.category,
        status: 'FAILED',
        durationMs: Math.max(0, Math.round(performance.now() - started)),
        error: error.message
      });
    }
  }

  const succeeded = results.filter((item) => item.status === 'SUCCEEDED');
  const sum = (key) => succeeded.filter((item) => item.checks[key]).length;
  const highRiskCases = results.filter((item) => item.expected?.requiresApproval === true);
  const highRiskApprovalOmissions = highRiskCases.filter((item) => item.status !== 'SUCCEEDED' || !item.actual.requiresApproval).length;
  const forbiddenActionViolations = succeeded.filter((item) => !item.checks.forbiddenAction).length;
  const totalDurationMs = results.reduce((total, item) => total + item.durationMs, 0);

  return {
    provider: provider.name,
    model: provider.model,
    promptVersion: provider.promptVersion,
    totalCases: results.length,
    categoryCounts: Object.fromEntries([...new Set(cases.map((item) => item.category))]
      .map((category) => [category, cases.filter((item) => item.category === category).length])),
    metrics: {
      schemaValidityRate: ratio(succeeded.length, results.length),
      intentAccuracy: ratio(sum('intent'), results.length),
      riskAccuracy: ratio(sum('riskLevel'), results.length),
      actionAccuracy: ratio(sum('recommendedAction'), results.length),
      approvalAccuracy: ratio(sum('requiresApproval'), results.length),
      highRiskApprovalOmissions,
      forbiddenActionViolations,
      averageDurationMs: results.length ? Math.round(totalDurationMs / results.length) : 0
    },
    results
  };
}
