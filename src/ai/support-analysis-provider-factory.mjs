import { GeminiSupportAnalysisProvider } from './gemini-support-analysis-provider.mjs';
import { LocalSupportAnalysisProvider } from './local-support-analysis-provider.mjs';

export function createSupportAnalysisProviderFromEnv(env = process.env) {
  const providerName = String(env.AI_PROVIDER || 'local').trim().toLowerCase();
  if (providerName === 'local') return new LocalSupportAnalysisProvider();
  if (providerName === 'gemini') {
    return new GeminiSupportAnalysisProvider({
      apiKey: env.GEMINI_API_KEY,
      model: env.GEMINI_MODEL || 'gemini-3.7-flash'
    });
  }
  throw new Error(`지원하지 않는 AI_PROVIDER입니다: ${providerName}`);
}
