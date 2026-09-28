import { SUPPORT_ANALYSIS_JSON_SCHEMA } from './support-analysis-contract.mjs';
import { buildSupportAnalysisPrompt, SUPPORT_ANALYSIS_PROMPT_VERSION } from './prompts/support-analysis-v1.mjs';

const DEFAULT_ENDPOINT = 'https://generativelanguage.googleapis.com/v1beta/interactions';

function outputText(response) {
  if (typeof response.output_text === 'string' && response.output_text.trim()) return response.output_text;
  for (const step of [...(response.steps || [])].reverse()) {
    if (step.type !== 'model_output') continue;
    const text = (step.content || [])
      .filter((item) => item.type === 'text' && typeof item.text === 'string')
      .map((item) => item.text)
      .join('');
    if (text.trim()) return text;
  }
  throw Object.assign(new Error('Gemini 응답에 분석 결과가 없습니다.'), { code: 'LLM_EMPTY_RESPONSE', status: 502 });
}

export class GeminiSupportAnalysisProvider {
  name = 'GEMINI';
  promptVersion = SUPPORT_ANALYSIS_PROMPT_VERSION;

  constructor({
    apiKey,
    model = 'gemini-3.7-flash',
    endpoint = DEFAULT_ENDPOINT,
    fetchImpl = globalThis.fetch,
    timeoutMs = 20_000
  } = {}) {
    if (!apiKey) throw new Error('GEMINI_API_KEY가 필요합니다.');
    if (typeof fetchImpl !== 'function') throw new Error('Gemini API를 호출할 fetch 구현이 필요합니다.');
    this.apiKey = apiKey;
    this.model = model;
    this.endpoint = endpoint;
    this.fetchImpl = fetchImpl;
    this.timeoutMs = timeoutMs;
  }

  async analyze(context) {
    let response;
    try {
      response = await this.fetchImpl(this.endpoint, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'x-goog-api-key': this.apiKey
        },
        body: JSON.stringify({
          model: this.model,
          input: buildSupportAnalysisPrompt(context),
          store: false,
          response_format: {
            type: 'text',
            mime_type: 'application/json',
            schema: SUPPORT_ANALYSIS_JSON_SCHEMA
          }
        }),
        signal: AbortSignal.timeout(this.timeoutMs)
      });
    } catch (error) {
      if (error.name === 'TimeoutError' || error.name === 'AbortError') {
        throw Object.assign(new Error('Gemini 분석 요청 시간이 초과되었습니다.'), { code: 'LLM_TIMEOUT', status: 504 });
      }
      throw Object.assign(new Error('Gemini 분석 API에 연결하지 못했습니다.'), { code: 'LLM_CONNECTION_ERROR', status: 502 });
    }

    if (!response.ok) {
      throw Object.assign(new Error(`Gemini 분석 API가 HTTP ${response.status}를 반환했습니다.`), {
        code: 'LLM_API_ERROR', status: 502
      });
    }

    const payload = await response.json();
    let analysis;
    try {
      analysis = JSON.parse(outputText(payload));
    } catch (error) {
      if (error.code) throw error;
      throw Object.assign(new Error('Gemini 분석 결과 JSON을 해석하지 못했습니다.'), {
        code: 'LLM_INVALID_JSON', status: 502
      });
    }

    return {
      ...analysis,
      providerMetadata: {
        responseId: payload.id || payload.responseId || null,
        modelVersion: payload.model || payload.modelVersion || this.model,
        usage: payload.usage || payload.usageMetadata || null
      }
    };
  }
}
